package __PACKAGE__

import java.util.concurrent.atomic.AtomicBoolean

/** Fresh site per document, including retry. Never share cookies, databases or workers. */
internal class MiniGameAssets(private val session: MiniGameSession) {
    val origin = "https://${session.sessionId}.invalid"
    val base = "$origin/"
    private val started = AtomicBoolean()

    data class Asset(val mime: String, val bytes: ByteArray)

    fun response(url: String, main: Boolean): Asset? {
        if (!url.startsWith(base)) return null
        if (!main) return open(url.removePrefix(base).substringBefore('?'))
        if (url != base || !started.compareAndSet(false, true)) return null
        if (session.spec.mode == "html") return open("index.html")
        return Asset("text/html", """<!doctype html><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
            <style>body{margin:0;overflow:hidden;touch-action:none}</style>
            <body><script src="game.js"></script></body>""".toByteArray())
    }

    fun open(path: String): Asset? {
        val mime = when (path.substringAfterLast('.').lowercase()) {
            "html" -> "text/html"
            "js", "mjs", "cjs" -> "text/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "txt" -> "text/plain"
            "svg" -> "image/svg+xml"
            "jpg", "jpeg" -> "image/jpeg"
            "ico" -> "image/x-icon"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus" -> "audio/ogg"
            "png", "webp", "gif", "avif" -> "image/" + path.substringAfterLast('.').lowercase()
            "wav", "ogg", "aac", "flac" -> "audio/" + path.substringAfterLast('.').lowercase()
            "woff", "woff2", "otf", "ttf" -> "font/" + path.substringAfterLast('.').lowercase()
            else -> "application/octet-stream"
        }
        return try { Asset(mime, session.read(path)) } catch (_: Exception) { null }
    }
}
