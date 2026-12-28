package __PACKAGE__

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-GCM storage backed by an Android Keystore key. The key never leaves the Keystore;
 * each write uses a fresh IV. Any missing or unreadable payload is treated as a signed-out
 * state and the local copy is removed so a corrupted blob cannot wedge the host.
 */
internal class HostSecureStore(
    context: Context,
    prefsName: String,
    private val alias: String,
) {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    @Synchronized
    fun read(): String? = readKey(KEY_BLOB)

    /**
     * Reads one namespaced record. The key is the SHA-256 of [scope], so account and
     * installation identifiers never appear in the preferences file. Different scopes use
     * independent blobs and a corrupted one only clears itself.
     */
    @Synchronized
    fun readScoped(scope: String): String? = readKey(scopedKey(scope))

    @Synchronized
    fun writeScoped(scope: String, value: String): Boolean =
        writeKey(scopedKey(scope), value)

    @Synchronized
    fun clearScoped(scope: String) {
        prefs.edit().remove(scopedKey(scope)).commit()
    }

    /**
     * Removes orphaned installation grants only. The prefix is grant-specific so future
     * scoped secrets are never touched. Grants younger than [minAgeMs] are kept because an
     * in-flight install writes its grant before the row commits; another process's startup
     * prune must not delete it.
     */
    @Synchronized
    fun pruneGrants(
        validScopes: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
        minAgeMs: Long = HostGrantPruning.MIN_AGE_MS,
    ) {
        val keep = validScopes.mapTo(HashSet()) { scopedKey(it) }
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (!key.startsWith(GRANT_PREFIX) || key in keep) continue
            val raw = readKey(key) ?: continue
            val issuedAt = runCatching { JSONObject(raw).optLong("issuedAt", 0L) }.getOrDefault(0L)
            if (HostGrantPruning.shouldRemove(scopeValid = false, issuedAtEpochMs = issuedAt, nowMs = nowMs, minAgeMs = minAgeMs)) {
                editor.remove(key)
            }
        }
        editor.commit()
    }

    private fun readKey(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            val blob = Base64.decode(stored, Base64.NO_WRAP)
            require(blob.size > IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES),
            )
            String(cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES), Charsets.UTF_8)
        } catch (_: Exception) {
            reset(key)
            null
        }
    }

    @Synchronized
    fun write(value: String) {
        writeKey(KEY_BLOB, value)
    }

    private fun writeKey(key: String, value: String): Boolean {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val blob = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, blob, 0, iv.size)
            System.arraycopy(encrypted, 0, blob, iv.size, encrypted.size)
            prefs.edit().putString(key, Base64.encodeToString(blob, Base64.NO_WRAP)).commit()
        } catch (_: Exception) {
            reset(key)
            false
        }
    }

    @Synchronized
    fun clear() {
        prefs.edit().remove(KEY_BLOB).commit()
    }

    @Synchronized
    private fun reset(key: String = KEY_BLOB) {
        prefs.edit().remove(key).commit()
        if (key == KEY_BLOB) runCatching { keyStore.deleteEntry(alias) }
    }

    private fun scopedKey(scope: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8))
        val digits = "0123456789abcdef"
        val out = StringBuilder(GRANT_PREFIX)
        for (index in 0 until 20) {
            val value = digest[index].toInt() and 0xFF
            out.append(digits[value ushr 4]).append(digits[value and 0x0F])
        }
        return out.toString()
    }

    private fun secretKey(): SecretKey {
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BLOB = "payload"
        const val GRANT_PREFIX = "s.grant."
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
