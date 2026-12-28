package __PACKAGE__

import java.util.UUID

/** Opaque one-engine capability. A second login as the same person cannot reuse a previous handle. */
internal class HostAccountScope(private val account: String?) {
    val id = UUID.randomUUID().toString()
    @Volatile var active = true
        private set

    fun accepts(subject: String?, method: String, supplied: Any?): Boolean =
        active && subject == account && (method == "state" || supplied == id)

    fun close() { active = false }
}
