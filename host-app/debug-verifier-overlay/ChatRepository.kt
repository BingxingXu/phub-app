package __PACKAGE__

import android.content.Context
import android.content.SharedPreferences

internal fun localRoleIds(prefs: SharedPreferences, account: String?, previews: List<HostChatPreview>) =
    (prefs.getStringSet("roles-$account", emptySet()).orEmpty() + previews.map { it.characterId }) -
        prefs.getStringSet("removed-$account", emptySet()).orEmpty()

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

internal interface ChatRepository {
    fun thread(key: ThreadKey): ConversationState
    fun inbox(account: String): InboxState
    fun clear(key: ThreadKey)
}

/** Blocking operations. HomeQuery dispatches reads to IO and drops stale account results. */
internal class LocalChatRepository(private val store: HostChatStore) : ChatRepository {
    override fun thread(key: ThreadKey) = ConversationState(
        store.history(key.account, key.scope, key.character, 200),
        runCatching { store.voiceEnabled(key.account, HostChatLimits.SCOPE_HOME) }.getOrNull(),
    )

    override fun inbox(account: String): InboxState {
        val cached = runCatching { store.catalog(account)?.cards }.getOrNull().orEmpty()
        return InboxState(cached, store.conversations(account))
    }

    override fun clear(key: ThreadKey) {
        store.clearThread(key.account, key.scope, key.character)
    }
}
