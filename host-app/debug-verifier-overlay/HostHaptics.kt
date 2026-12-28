package __PACKAGE__

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import org.json.JSONObject

/** One short pulse per request. No repeating patterns or delayed queue. */
internal class HostHaptics(context: Context, media:Boolean=false) {
    @Suppress("DEPRECATION")
    private val device = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    private val attributes=if(media) AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build() else null
    private var until = 0L

    @Synchronized fun stop() {
        if (SystemClock.elapsedRealtime() < until) runCatching { device?.cancel() }
        until = 0
    }

    @Synchronized fun perform(action: String, duration: Int, amplitude: Int): JSONObject {
        val available = device?.hasVibrator() == true
        val adjustable = available && Build.VERSION.SDK_INT >= 26 && device!!.hasAmplitudeControl()
        val result = JSONObject().put("available",available).put("amplitudeControl",adjustable)
        when (action) {
            "support" -> Unit
            "stop" -> stop()
            "pulse" -> {
                require(duration in 10..250 && amplitude in 1..255)
                check(available)
                val now = SystemClock.elapsedRealtime()
                if (now < until) return result.put("played",false)
                if (Build.VERSION.SDK_INT >= 26) {
                    val level = if (adjustable) amplitude else VibrationEffect.DEFAULT_AMPLITUDE
                    val effect=VibrationEffect.createOneShot(duration.toLong(),level)
                    @Suppress("DEPRECATION")
                    if(attributes!=null) device!!.vibrate(effect,attributes) else device!!.vibrate(effect)
                } else {
                    @Suppress("DEPRECATION")
                    device!!.vibrate(duration.toLong())
                }
                until = now + duration + 70
                result.put("played",true)
            }
            else -> throw IllegalArgumentException()
        }
        return result
    }
}
