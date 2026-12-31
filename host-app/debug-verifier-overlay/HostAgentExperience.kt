package __PACKAGE__

import androidx.activity.ComponentActivity
import android.widget.EditText
import org.json.JSONObject

internal data class Experience(val id: String, val text: String, val approved: Boolean)

internal fun checkExperienceOwner(expected: String, current: String?) {
    if (expected != current) throw HostChatCancelledException()
}

internal fun validExperience(value: String) = value.isNotBlank() && HostChatLimits.characterCount(value)<=120
internal fun experiencePayload(scope: String, values: List<String>) =
    if (scope == HostChatLimits.SCOPE_HOME) values.filter(::validExperience).take(3) else emptyList()

internal class ExperienceEditor(private val activity: ComponentActivity, private val owner: String,
    private val current: () -> String? = { HostSessionStore(activity).load()?.userId }) {
    private fun valid() = !activity.isFinishing && !activity.isDestroyed && current()==owner
    private val db = HostAgentStore(activity,owner,"","")
    private val theme get() = HostTheme(activity)

    private fun edit(role: String, game: String, initial: String, item: Experience? = null) {
        if (!valid()) return
        HostSheet(activity,theme,tr(R.string.host_character_history),tr(R.string.host_agentexperience_only_used_in_your_chats)).apply {
            val field = EditText(activity).apply { setText(initial); setTextColor(theme.onSurface); minLines=3 }
            body.addView(field)
            val error = note("",true)
            fun change(work: () -> Unit) {
                if (!valid()) { dismiss(); return }
                runCatching(work).onSuccess { dismiss() }.onFailure { error.text=tr(R.string.host_agentexperience_could_not_save_check_available) }
            }
            if (item!=null) {
                if (item.approved) row(tr(R.string.host_agentexperience_revoke_access),tr(R.string.host_agentexperience_keep_the_record_without_using)) {
                    change { db.modifyExperience(item.id,item.text,false) }
                }
                row(tr(R.string.host_agentexperience_delete_memory),tr(R.string.host_agentexperience_no_future_references_sent_messages)) { change { db.deleteExperience(item.id) } }
            }
            action(tr(R.string.host_cancel)) { dismiss() }
            action(tr(R.string.host_agentexperience_confirm_and_allow),primary=true) {
                val text=field.text.toString().trim()
                if (!validExperience(text)) error.text=tr(R.string.host_agentexperience_enter_1_to_120_characters)
                else change {
                    if (item==null) db.saveExperience(game,role,text)
                    else db.modifyExperience(item.id,text,true)
                }
            }
            show()
        }
    }

    fun manage(role: String) {
        if (!valid()) return
        HostSheet(activity,theme,tr(R.string.host_agentexperience_saved_memories)).apply {
            val items = db.experiences(role)
            note(if (items.isEmpty()) tr(R.string.host_agentexperience_no_memories_yet) else tr(R.string.host_agentexperience_chats_can_reference_up_to))
            items.forEach { item ->
                row(if (item.approved) tr(R.string.host_agentexperience_approved) else tr(R.string.host_agentexperience_revoked), item.text) {
                    dismiss()
                    edit(role,"",item.text,item)
                }
            }
            action(tr(R.string.host_done)) { dismiss() }
            show()
        }
    }

    fun offer(data: JSONObject) {
        val grant = data.getJSONObject("grant")
        val roles = grant.getJSONObject("roles")
        val steps = AgentLedger(data).publicSteps()
        if (steps.length()==0) return
        if (!valid()) return
        HostSheet(activity,theme,tr(R.string.host_agentexperience_save_a_memory_from_this),tr(R.string.host_agentexperience_nothing_is_saved_by_default)).apply {
            roles.keys().asSequence().sorted().forEach { seat ->
                val role = roles.getJSONObject(seat)
                row(seat+" · "+role.getString("name")) {
                    val line = (0 until steps.length()).flatMap { index ->
                        val events=steps.getJSONArray(index)
                        (0 until events.length()).mapNotNull { events.optJSONObject(it) }
                    }.lastOrNull { it.optString("seat")==seat && it.has("line") }?.optString("line")
                    val value = "在《"+grant.getString("title")+"》中，我扮演了 "+seat+" 席。"+(line ?: "")
                    val text = value.substring(0,value.offsetByCodePoints(0,minOf(120,value.codePointCount(0,value.length))))
                    dismiss()
                    edit(role.getString("id"),data.getString("game"),text)
                }
            }
            action(tr(R.string.host_agentexperience_skip)) { dismiss() }
            show()
        }
    }
}
