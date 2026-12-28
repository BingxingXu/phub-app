package __PACKAGE__

import android.content.Context
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Enum names are persisted for both global and per-character choices. */
internal enum class VoiceStyle(
    private val labelId: Int,
    private val noise: Float = 0f,
    private val rhythm: Float = 0f,
    private val length: Float = 1f,
    val steps: Int = 0,
    val tinySpeaker: Int = -1,
) {
    LTVOX(R.string.host_ltvox_soft),
    TINY_FEMALE(R.string.host_tiny_female, tinySpeaker = 1),
    TINY_MALE(R.string.host_tiny_male, tinySpeaker = 0),
    CLOUD(R.string.host_system_online_voice),
    MALE(R.string.host_male),
    CHAT(R.string.host_female, .60f, 1f, 1f),
    ZIP_FAST(R.string.host_zipvoice_fast_4_steps, steps = 4),
    ZIP_QUALITY(R.string.host_zipvoice_standard_8_steps, steps = 8);

    val label get() = tr(labelId)
    val previewText get() = if (tinySpeaker >= 0) tr(R.string.host_tiny_preview) else if (this == MALE || HostLanguage.locale().language == "zh") SAMPLE
        else "It’s good to see you. Let’s take a walk by the sea."
    val pack get() = when (this) {
        CLOUD -> cloudPack
        MALE -> malePack
        LTVOX -> ltvoxPack
        TINY_FEMALE, TINY_MALE -> tinyMixPack
        ZIP_FAST, ZIP_QUALITY -> zipVoicePack
        else -> meloPack
    }
    val modelName get() = when (pack) {
        cloudPack -> tr(R.string.host_cloud_models)
        malePack -> "AISHELL-3"
        ltvoxPack -> "LtVox"
        tinyMixPack -> "Tiny Mix"
        zipVoicePack -> "ZipVoice"
        else -> "MeloTTS"
    }

    fun generationConfig(context: Context, sample: VoiceSample? = null, reference: RoleReference? = null): GenerationConfig? {
        if (steps == 0) return null
        val (transcript, pcm) = reference?.read(context) ?: if (sample != null) VoiceSamples.read(context, sample)
        else "今天有点累吧？早点休息，明天见。" to context.assets.open("tts/zipvoice-ref.pcm").use { it.readBytes() }
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return GenerationConfig(
            silenceScale = 1f, referenceAudio = FloatArray(samples.remaining()) { samples.get() / 32768f },
            referenceSampleRate = 24000, referenceText = transcript,
            numSteps = steps, extra = mapOf("min_words_in_sentence" to "10", "max_words_in_sentence" to "40"),
        )
    }

    fun synthesize(tts: OfflineTts, text: String, config: GenerationConfig?): SpeechAudio {
        val normalized = normalize(text)
        val audio = if (config == null) tts.generate(normalized, if (this == MALE) 10 else 0, 1f)
        // The ZipVoice English lexicon has wifi but no wi-fi or json.
        else tts.generateWithConfig(jsonWord.replace(normalized, "j s o n"), config)
        return SpeechAudio(audio.samples, audio.sampleRate)
    }

    fun open(root: File): OfflineTts {
        check(this != LTVOX && tinySpeaker < 0)
        if (steps > 0) {
            val zip = OfflineTtsZipVoiceModelConfig(
                tokens = "$root/tokens.txt", encoder = "$root/text_encoder.onnx",
                decoder = "$root/fm_decoder.onnx", vocoder = "$root/vocos_24khz.onnx",
                lexicon = "$root/lexicon.txt,$root/lexicon-en-us.txt", guidanceScale = 3f,
            )
            return OfflineTts(config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(zipvoice = zip, numThreads = 4),
            ))
        }
        if (this == MALE) {
            val model = OfflineTtsVitsModelConfig(
                model = "$root/vits-aishell3.int8.onnx", tokens = "$root/tokens.txt", lexicon = "$root/lexicon.txt",
            )
            return OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(vits = model, numThreads = 3)))
        }
        val vits = OfflineTtsVitsModelConfig(
            model = "$root/model.onnx", tokens = "$root/tokens.txt", lexicon = "$root/plus.txt",
            noiseScale = noise, noiseScaleW = rhythm, lengthScale = length,
        )
        return OfflineTts(config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(vits = vits, numThreads = 3),
            ruleFsts = listOf("phone", "date", "number", "new_heteronym").joinToString(",") { "$root/$it.fst" },
        ))
    }

    companion object {
        const val SAMPLE = "今天终于等到你了，我们一起去看海吧。"
        private val jsonWord = Regex("(?<![a-z0-9])json(?![a-z0-9])")
        private val terms = Regex("(?i)(?<![a-z0-9])(?:wi-fi|wifi|bluetooth|python|json)(?![a-z0-9])")
        fun normalize(text: String) = terms.replace(text) { it.value.lowercase().replace("-", "") }
        fun from(name: String?) = when (name) {
            "SOFT", "BRIGHT", "STEADY", "ORIGINAL" -> CHAT
            else -> entries.firstOrNull { it.name == name }
        }
    }
}
