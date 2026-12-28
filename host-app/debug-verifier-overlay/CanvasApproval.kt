package __PACKAGE__

import okhttp3.HttpUrl
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** A discovery receipt permits one authenticated manifest lookup, never a launch.
 * The signed index is checked again against the actual package in both processes. */
internal object CanvasApproval {
    const val HEADER = "X-Phub-Canvas-Approval"
    private val keyFormat = Regex("3059301306072a8648ce3d020106082a8648ce3d03010703420004[a-f0-9]{128}")
    private val uuid = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
    private val digest = Regex("[a-f0-9]{64}")
    private val signature = Regex("(?:[a-f0-9]{2}){8,72}")
    val key: String by lazy {
        if (!PhaserNativeGate.reviewedHost) return@lazy ""
        CanvasApproval::class.java.getResourceAsStream("/canvas-review-key.txt")
            ?.bufferedReader()?.use { it.readText().trim() }?.takeIf(keyFormat::matches).orEmpty()
    }

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(2*it,2*it+2).toInt(16).toByte() }

    fun canonical(url: HttpUrl, origin: HttpUrl?): Boolean {
        val id = url.pathSegments.getOrNull(3) ?: return false
        return uuid.matches(id) && origin != null && origin.isHttps &&
            url == origin.newBuilder().addPathSegments("distribution/v1/apps/$id/manifest").build()
    }

    private fun verify(text: String?, publicKey: String, now: Long): List<String>? {
        if (text == null || text.length > 512 || !keyFormat.matches(publicKey)) return null
        val parts = text.split('|')
        if (parts.size != 8 || parts[0] != "phub-canvas-v1" || !(1..3).all { uuid.matches(parts[it]) } ||
            parts[2] == parts[3] || !digest.matches(parts[4]) || !signature.matches(parts[7])) return null
        val start = parts[5].toLongOrNull() ?: return null
        val end = parts[6].toLongOrNull() ?: return null
        if (start <= 0 || start > now || now >= end || end - start > 90*86400L ||
            start.toString() != parts[5] || end.toString() != parts[6]) return null
        return runCatching {
            val point = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes(publicKey)))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(point)
            verifier.update(text.substringBeforeLast('|').toByteArray())
            parts.takeIf { verifier.verify(bytes(parts[7])) }
        }.getOrNull()
    }

    fun discovers(url: HttpUrl, origin: HttpUrl?, text: String?, publicKey: String = key,
                  now: Long = System.currentTimeMillis()/1000): Boolean =
        canonical(url, origin) && verify(text, publicKey, now)?.get(1) == url.pathSegments[3]

    // Both receipts must pass verification separately. A renewed interval or
    // signature is allowed between discovery and login, a different build is not.
    fun sameRelease(first: String, second: String): Boolean =
        first.split('|').take(5) == second.split('|').take(5)

    fun approves(game: MiniGamePackage, index: String, publicKey: String): Boolean {
        val fields = verify(game.canvasApproval, publicKey, System.currentTimeMillis()/1000) ?: return false
        return fields[1] == game.appId && fields[2] == game.releaseId && fields[3] == game.buildId && fields[4] == index
    }
}
