package __PACKAGE__

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ServicesState(
    val installed: List<ServiceInstalledRecord>,
    val names: Map<String, String>,
    val installFailed: Boolean,
)
internal data class ThreadKey(val account: String, val scope: String, val character: String)
internal data class ConversationState(val messages: List<HostChatMessage>, val voice: Boolean?)
internal data class InboxState(val cards: List<HostCharacter>, val previews: List<HostChatPreview>)

/** Each query has one owner. Replacing the owner cancels delivery even for blocking SQLite calls. */
internal class HomeQuery<K, T>(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    class State<K, T>(val key: K, val result: Result<T>? = null)

    private val mutableState = MutableStateFlow<State<K, T>?>(null)
    val state: StateFlow<State<K, T>?> = mutableState.asStateFlow()
    private var job: Job? = null

    fun clear() {
        job?.cancel()
        job = null
        mutableState.value = null
    }

    fun load(key: K, read: () -> T) {
        clear()
        mutableState.value = State(key)
        job = scope.launch {
            val result = try {
                Result.success(withContext(io) { read() })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            ensureActive()
            mutableState.value = State(key, result)
        }
    }

    fun observe(owner: LifecycleOwner, render: (K, Result<T>) -> Unit) {
        owner.lifecycleScope.launch {
            // Skip replay to the same View after pause. A new View consumes the current result.
            var rendered: State<K, T>? = null
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                state.collect { next ->
                    if (next !== rendered) {
                        rendered = next
                        next?.result?.let { render(next.key, it) }
                    }
                }
            }
        }
    }
}

internal class HostHomeViewModel : ViewModel() {
    val conversation = HomeQuery<ThreadKey, ConversationState>(viewModelScope)
    val inbox = HomeQuery<String, InboxState>(viewModelScope)
    val downloads = HomeQuery<String, List<HostDownloadedEntry>>(viewModelScope)
    val services = HomeQuery<String, ServicesState>(viewModelScope)
    val cache = HomeQuery<Boolean, HostMediaCache.Usage>(viewModelScope)

    fun openThread(key: ThreadKey, repository: ChatRepository) {
        conversation.load(key) { repository.thread(key) }
    }

    fun refreshInbox(account: String, repository: ChatRepository) {
        inbox.load(account) { repository.inbox(account) }
    }

    fun refreshDownloads(account: String, store: HostDownloadStore, legacy: List<HostMarketApp>) {
        downloads.load(account) {
            if (legacy.isNotEmpty()) store.adoptLegacy(account, legacy)
            store.load(account).map { HostDownloadedEntry(it, store.isPresent(it)) }
        }
    }

    fun refreshCache(section: HostMediaCache.Section?, store: HostMediaCache) {
        cache.load(section != null) {
            if (section != null) store.clear(section)
            store.usage()
        }
    }

    fun clearAccount() {
        conversation.clear()
        inbox.clear()
        services.clear()
        downloads.clear()
    }
}
