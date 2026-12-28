package __PACKAGE__

import android.content.Context
import org.json.JSONObject
import java.io.File

/** The APK supplies one versioned role, shared by all accounts and miniapp runtimes. */
internal object BuiltinRole {
    private data class Spec(val card: HostCharacter, val avatar: MarketAvatar)
    @Volatile private var loaded: Spec? = null

    private fun spec(context: Context): Spec = loaded ?: synchronized(this) {
        loaded ?: run {
            val data = context.assets.open("companion/card.json").bufferedReader().use { JSONObject(it.readText()) }
            val card = HostCharacter(data.getString("id"), data.getString("name"), data.getString("description"),
                data.getString("persona"), data.getString("greeting"), data.getString("voice"), true)
            Spec(card, MarketAvatar(data.getString("avatarSha256"), AvatarDefaults.parse(data.getJSONObject("defaults"))))
                .also { loaded = it }
        }
    }

    fun card(context: Context) = spec(context).card

    // Publish only a fully validated directory. A second miniapp process can win the rename.
    @Synchronized fun avatar(context: Context, library: RoleLibrary): RoleAvatar {
        val expected = spec(context).avatar
        val dir = File(context.noBackupFilesDir, "builtin-roles/" + expected.sha)
        fun installed() = dir.listFiles()?.singleOrNull { it.name.endsWith(".model3.json") }
        val manifest = installed() ?: run {
            val unpacked = context.assets.open("companion/avatar.zip").use { library.unpack(it, expected) }
            val staging = requireNotNull(unpacked.manifest?.parentFile)
            dir.parentFile!!.mkdirs()
            if (!staging.renameTo(dir)) library.discard(unpacked)
            checkNotNull(installed())
        }
        return RoleAvatar(manifest, expected.defaults)
    }
}
