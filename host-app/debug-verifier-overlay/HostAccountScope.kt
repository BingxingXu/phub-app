package __PACKAGE__

import java.util.UUID

/** Opaque one-engine capability. A second login as the same person cannot reuse a previous handle. */
internal class HostAccountScope(private val account: String?, private val login: String? = null) {
    val id = UUID.randomUUID().toString()
    @Volatile var active = true
        private set

    fun matches(subject: String?, loginId: String?): Boolean =
        active && subject == account && loginId == login

    fun accepts(subject: String?, method: String, supplied: Any?, loginId: String? = null): Boolean =
        matches(subject, loginId) && (method == "state" || supplied == id)

    fun close() { active = false }
}
