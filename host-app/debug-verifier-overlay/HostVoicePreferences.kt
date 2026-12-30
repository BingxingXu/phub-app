package __PACKAGE__

import com.k2fsa.sherpa.onnx.*
import java.io.File

/** Enum names are persisted for both global and per-character choices. */
internal enum class VoiceStyle(
    private val labelId: Int,
    val tinySpeaker: Int = -1,
) {
    LTVOX(R.string.host_ltvox_soft),
    TINY_FEMALE(R.string.host_tiny_female, tinySpeaker = 1),
    TINY_MALE(R.string.host_tiny_male, tinySpeaker = 0),
    CLOUD(R.string.host_system_online_voice),
    MALE(R.string.host_male),
    NEUTTS(R.string.host_neutts_lin);

    val supportsSamples get() = this == NEUTTS
    val label get() = tr(labelId)
    val previewText get() = if (tinySpeaker >= 0) tr(R.string.host_tiny_preview) else if (this == MALE || HostLanguage.locale().language == "zh") SAMPLE
        else "It’s good to see you. Let’s take a walk by the sea."
    val pack get() = when (this) {
        CLOUD -> cloudPack
        MALE -> malePack
        LTVOX -> ltvoxPack
        TINY_FEMALE, TINY_MALE -> tinyMixPack
        NEUTTS -> neuTtsPack
    }
    val modelName get() = when (pack) {
        cloudPack -> tr(R.string.host_cloud_models)
        malePack -> "AISHELL-3"
        ltvoxPack -> "LtVox"
        tinyMixPack -> "Tiny Mix"
        else -> "NeuTTS Mini 1"
    }

    fun synthesize(tts: OfflineTts, text: String): SpeechAudio {
        val audio = tts.generate(normalize(text), 10, 1f)
        return SpeechAudio(audio.samples, audio.sampleRate)
    }

    fun open(root: File): OfflineTts {
        check(this == MALE)
        val model = OfflineTtsVitsModelConfig(
            model = "$root/vits-aishell3.int8.onnx", tokens = "$root/tokens.txt", lexicon = "$root/lexicon.txt",
        )
        return OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(vits = model, numThreads = 3)))
    }

    companion object {
        const val SAMPLE = "今天终于等到你了，我们一起去看海吧。"
        private val terms = Regex("(?i)(?<![a-z0-9])(?:wi-fi|wifi|bluetooth|python|json)(?![a-z0-9])")
        fun normalize(text: String) = terms.replace(text) { it.value.lowercase().replace("-", "") }
        fun from(name: String?) = when (name) {
            "SOFT", "BRIGHT", "STEADY", "ORIGINAL", "CHAT", "ZIP_FAST", "ZIP_QUALITY" -> NEUTTS
            else -> entries.firstOrNull { it.name == name }
        }
    }
}
