package __PACKAGE__

import android.content.Context
import android.content.res.AssetManager
import java.text.Normalizer

/** One shared native session. Acquire, render and release only on synthesis workers. */
internal object TinyMix {
    init { System.loadLibrary("phub_tinymix") }
    private external fun open(assets: AssetManager, path: String)
    private external fun render(text: ByteArray, voice: Int): FloatArray
    private external fun close()
    private var users = 0

    @Synchronized fun acquire(context: Context) {
        if (users == 0) {
            val model = tinyMixPack.directory(context).resolve("announcers.onnx")
            check(model.isFile)
            open(context.assets, model.absolutePath)
        }
        users++
    }

    @Synchronized fun release() {
        check(users > 0)
        if (--users == 0) close()
    }

    @Synchronized fun synthesize(text: String, speaker: Int): SpeechAudio {
        check(users > 0)
        val value = normalizeTinyMixPunctuation(text)
        if (value.none { it.isLetterOrDigit() }) return SpeechAudio(FloatArray(0), 24000)
        val chinese = value.any { it in '㐀'..'鿿' }
        val normalized = buildString {
            for (c in value) {
                if (c !in '0'..'9') append(c)
                else if (chinese) append("零一二三四五六七八九"[c - '0'])
                else append(" ${digits[c - '0']} ")
            }
        }
        return SpeechAudio(render(normalized.toByteArray(), speaker), 24000)
    }

    private val digits = "zero one two three four five six seven eight nine".split(' ')
}

private val displayQuotes = Regex("""["“”‘「」『』《》〈〉]|(?<![A-Za-z])'|'(?![A-Za-z])""")
private val pauseMarks = Regex("""\.{3,}|-{2,}|[—–―⋯、:;]""")
private val repeatedCommas = Regex(",{2,}")
private val emphasis = Regex("[!?]+")

internal fun normalizeTinyMixPunctuation(text: String): String {
    // NFKC expands … to three dots. Keep decimal points, contractions and hyphenated words.
    return Normalizer.normalize(text, Normalizer.Form.NFKC).replace('’', '\'')
        .replace(displayQuotes, "")
        .replace(pauseMarks, ",")
        .replace(repeatedCommas, ",")
        .replace(emphasis) { if ('?' in it.value) "?" else "!" }
}
