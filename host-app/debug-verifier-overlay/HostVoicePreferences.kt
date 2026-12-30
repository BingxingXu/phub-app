package __PACKAGE__

/** Enum names are persisted for both global and per-character choices. */
internal enum class VoiceStyle(
    private val labelId: Int,
    val tinySpeaker: Int = -1,
) {
    LTVOX(R.string.host_ltvox_soft),
    TINY_FEMALE(R.string.host_tiny_female, tinySpeaker = 1),
    TINY_MALE(R.string.host_tiny_male, tinySpeaker = 0),
    CLOUD(R.string.host_system_online_voice),
    NEUTTS(R.string.host_neutts_lin);

    val supportsSamples get() = this == NEUTTS
    val label get() = tr(labelId)
    val previewText get() = if (tinySpeaker >= 0) tr(R.string.host_tiny_preview) else if (HostLanguage.locale().language == "zh") SAMPLE
        else "It’s good to see you. Let’s take a walk by the sea."
    val pack get() = when (this) {
        CLOUD -> cloudPack
        LTVOX -> ltvoxPack
        TINY_FEMALE, TINY_MALE -> tinyMixPack
        NEUTTS -> neuTtsPack
    }
    val modelName get() = when (pack) {
        cloudPack -> tr(R.string.host_cloud_models)
        ltvoxPack -> "LtVox"
        tinyMixPack -> "Tiny Mix"
        else -> "NeuTTS Mini 1"
    }

    companion object {
        const val SAMPLE = "今天终于等到你了，我们一起去看海吧。"
        fun from(name: String?) = when (name) {
            "SOFT", "BRIGHT", "STEADY", "ORIGINAL", "CHAT", "ZIP_FAST", "ZIP_QUALITY", "MALE" -> NEUTTS
            else -> entries.firstOrNull { it.name == name }
        }
    }
}
