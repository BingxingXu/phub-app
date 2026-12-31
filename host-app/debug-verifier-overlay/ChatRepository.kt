package __PACKAGE__

import android.content.Context

// A market preview, conversation or removed card is not a download.
internal fun companionCards(builtin: HostCharacter, ids: Set<String>, installed: List<HostCharacter>) =
    (listOf(installed.firstOrNull { it.id == builtin.id } ?: builtin) +
        installed.filter { it.id in ids && it.id != "user" && !it.id.startsWith("local:") }).distinctBy { it.id }

internal fun savedRoleCards(context: Context, account: String): List<HostCharacter> {
    val settings = context.getSharedPreferences("chat-settings", 0)
    val ids = settings.getStringSet("roles-$account", emptySet()).orEmpty() -
        settings.getStringSet("removed-$account", emptySet()).orEmpty()
    val library = RoleLibrary(context, account)
    val builtin = BuiltinRole.card(context)
    library.avatar(builtin.id)
    return companionCards(builtin, ids, library.cards())
}

// Device-created IDs have no corresponding character on the hosted chat service.
internal fun List<HostCharacter>.hostedRoles() = filterNot { it.id.startsWith("local:") }
