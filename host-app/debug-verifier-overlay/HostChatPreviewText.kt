package __PACKAGE__

private val previewEmphasis = Regex("""\*\*([^*\n]+)\*\*""")

internal fun chatPreviewText(text: String): String =
    previewEmphasis.replace(text, "$1").replace('\n', ' ').trim()
