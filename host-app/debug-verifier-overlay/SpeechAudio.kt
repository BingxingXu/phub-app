package __PACKAGE__

/** Mono PCM. Offsets are samples in this utterance, not milliseconds or wall time. */
internal class SpeechAudio(val samples: FloatArray, val sampleRate: Int, phones: List<TimedPhone> = emptyList()) {
    val phones = phones.takeIf {
        var end = 0
        it.all { p ->
            val valid = p.start >= end && p.end > p.start && p.end <= samples.size &&
                p.pose.open in 0f..1f && p.pose.form in -1f..1f
            end = p.end
            valid
        }
    }.orEmpty()

    fun mouthAt(head: Int): MouthPose {
        if (head !in samples.indices) return MouthPose.rest
        val index = phones.binarySearch { when {
            head < it.start -> 1
            head >= it.end -> -1
            else -> 0
        } }
        if (index >= 0) return phones[index].pose
        val end = minOf(samples.size, head + sampleRate / 40)
        var power = 0f
        for (i in head until end) power += samples[i] * samples[i]
        val rms = kotlin.math.sqrt(power / maxOf(1,end-head))
        return MouthPose(((rms - .004f)*13f).coerceIn(0f,1f))
    }
}

internal data class TimedPhone(val start: Int, val end: Int, val symbol: String, val pose: MouthPose)
internal data class MouthPose(val open: Float, val form: Float = 0f) {
    companion object { val rest = MouthPose(0f) }
}

// LtVox exposes model-local phone IDs. Map them here, never in the renderer.
internal fun ltVoxPhones(frames: ByteArray, sampleCount: Int): List<TimedPhone> {
    if (frames.size*200 != sampleCount) return emptyList()
    return buildList {
        var i = 0
        while (i < frames.size) {
            val start = i
            val value = frames[i++]
            while (i < frames.size && frames[i] == value) i++
            val en = value < 0
            val id = value.toInt() and 127
            val pose = when {
                id < 4 -> MouthPose.rest
                en && (id == 4 || id == 14 || id == 17) -> MouthPose.rest
                !en && id in 4..6 -> MouthPose.rest
                id < (if (en) 28 else 25) -> MouthPose(.21f)
                !en && (id == 26 || id == 47 || id == 57) -> MouthPose(.48f,-.65f)
                (!en && (id == 37 || id == 62)) || (en && id == 38) -> MouthPose(.34f,.55f)
                !en && (id == 25 || id == 28 || id == 30) -> MouthPose(.95f)
                else -> MouthPose(.73f)
            }
            add(TimedPhone(start*200,i*200,(if (en) "en:" else "zh:")+id,pose))
        }
    }
}
