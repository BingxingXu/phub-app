package __PACKAGE__

import android.widget.Toast
import org.json.JSONArray

internal class HostAgentControls(private val activity: HostMiniappActivity, private val pause: () -> Unit) {
    private val choice = VoiceChoice.saved(activity)
    private var speaker: AgentSpeech? = null
    private var speed = 1f
    private var enabled = false
    private var panel: HostSheet? = null
    private var paused = false
    private var label = ""

    fun update(status: String, stopped: Boolean = false) {
        paused = stopped
        label = status
        activity.agentStatus(if (stopped) tr(R.string.host_game_paused) else status,::show)
    }

    private fun show() {
        val sheet = HostSheet(activity,HostTheme(activity),tr(R.string.host_game_controls),label)
        panel = sheet
        sheet.apply {
            val installed = choice.pack.installed(activity)
            toggle(tr(R.string.host_game_read),
                if (installed) tr(R.string.host_game_voice) + choice.label else tr(R.string.host_game_download_voice),
                enabled && installed, installed) { on ->
                enabled = on
                if (!on) speaker?.stop()
                else if (speaker == null) {
                    speaker = AgentSpeech(activity, choice).apply {
                        onError = {
                            enabled = false
                            Toast.makeText(activity, tr(R.string.host_game_speech_error), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            row(tr(R.string.host_speech_speed),tr(R.string.host_speed_now)+speed+tr(R.string.host_speed_multiplier)) {
                speed = when(speed) { 1f -> 1.5f; 1.5f -> 2f; else -> 1f }
                speaker?.speed = speed
                dismiss()
            }
            row(tr(R.string.host_skip_line)) { speaker?.skip(); dismiss() }
            action(tr(R.string.host_game_end),destructive=true) { dismiss(); activity.agentEvent("hostAgentControl","abort") }
            action(if (paused) tr(R.string.host_resume) else tr(R.string.host_pause),primary=true) {
                dismiss()
                if (!paused) pause()
                else activity.agentEvent("hostAgentControl","resume")
            }
            show()
        }
    }

    fun read(events: JSONArray) {
        if (!enabled || paused) return
        speaker?.speed = speed
        speaker?.read(events)
    }

    fun stop() { panel?.dismiss(); speaker?.stop(); update(label,true) }
    fun close() {
        panel?.dismiss()
        speaker?.close()
        speaker = null
        activity.agentStatus(null,null)
    }
}
