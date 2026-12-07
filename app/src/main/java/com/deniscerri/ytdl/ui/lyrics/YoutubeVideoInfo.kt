package com.deniscerri.ytdl.ui.lyrics

import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Lo que la página de un vídeo de YouTube dice de él (la API interna de la web, "next", la misma que usa la página):
 *  - la sección "Música" de la descripción: la canción que YouTube reconoció en el vídeo por cómo suena (su sistema
 *    Content ID), con su nombre, artista, álbum y, a veces, su pista en YouTube Music. Así se sabe qué canción es
 *    aunque el vídeo sea un cover, un vídeo con letra, un directo o tenga un título cualquiera.
 *  - los artistas que YouTube asocia al vídeo (la sección de personas): ayudan a separar canción y artista en
 *    títulos como "DtMF - Bad Bunny | Lyrics".
 *  - la descripción completa, de donde se saca la letra si el autor la pegó ahí (sin arrancar yt-dlp).
 *
 * Todo bloquea: llamar desde un hilo de fondo.
 */
internal object YoutubeVideoInfo {

    private const val API = "https://www.youtube.com/youtubei/v1/next?prettyPrint=false"
    private const val ORIGIN = "https://www.youtube.com"

    /** Una canción que YouTube reconoció en el vídeo. */
    class Song(val title: String, val artist: String, val album: String, val musicVideoId: String?)

    class Info(val songs: List<Song>, val artists: List<String>, val description: String)

    private val cache = LruCache<String, Info>(30)

    /** null si YouTube no da la página del vídeo. IOException si no se pudo preguntar. */
    fun get(videoId: String, hl: String, gl: String): Info? {
        cache.get(videoId)?.let { return it }
        val version = webVersion()
        val body = JSONObject()
            .put(
                "context", JSONObject()
                    .put(
                        "client", JSONObject()
                            .put("clientName", "WEB")
                            .put("clientVersion", version)
                            .put("hl", hl)
                            .put("gl", gl)
                    )
                    .put("user", JSONObject())
            )
            .put("videoId", videoId)
        val json = LyricsHttp.postJson(
            API, body, mapOf(
                "Origin" to ORIGIN,
                "Referer" to "$ORIGIN/",
                "X-Youtube-Client-Name" to "1",
                "X-Youtube-Client-Version" to version
            )
        ) ?: return null
        val info = Info(songs(json), artists(json), description(json))
        cache.put(videoId, info)
        return info
    }

    // ------------------------------------------------------------------------------------------
    // "Música" de la descripción
    // ------------------------------------------------------------------------------------------

    /**
     * Las tarjetas de canción: videoAttributeViewModel dentro de horizontalCardListRenderer, con nombre ("title") y
     * artista ("subtitle"). Las de la sección de personas (videoAttributesSectionViewModel) solo traen un nombre y no
     * cuentan; de las demás solo valen las que llevan a la canción en YouTube Music o a sus créditos (no lugares ni
     * juegos).
     */
    private fun songs(json: JSONObject): List<Song> {
        val out = ArrayList<Song>()
        walk(json) { key, value ->
            if (key != "horizontalCardListRenderer" || value !is JSONObject) return@walk
            val cards = value.optJSONArray("cards") ?: return@walk
            for (i in 0 until cards.length()) {
                val card = cards.optJSONObject(i)?.optJSONObject("videoAttributeViewModel") ?: continue
                val title = text(card.opt("title")).trim()
                val artist = text(card.opt("subtitle")).trim()
                if (title.isBlank() || artist.isBlank()) continue
                val musicVideoId = card.obj("onTap", "innertubeCommand", "watchEndpoint")?.optString("videoId")
                    ?.takeIf { it.isNotBlank() }
                val credits = card.obj("overflowMenuOnTap", "innertubeCommand", "confirmDialogEndpoint") != null
                if (musicVideoId == null && !credits) continue
                val album = text(card.opt("secondarySubtitle")).trim()
                if (out.none { it.title == title && it.artist == artist }) out.add(Song(title, artist, album, musicVideoId))
            }
        }
        return out
    }

    /** Los artistas de la sección de personas: videoAttributeViewModel con nombre y sin más datos. */
    private fun artists(json: JSONObject): List<String> {
        val out = ArrayList<String>()
        walk(json) { key, value ->
            if (key != "videoAttributesSectionViewModel" || value !is JSONObject) return@walk
            val items = value.optJSONArray("videoAttributeViewModels") ?: return@walk
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i)?.optJSONObject("videoAttributeViewModel") ?: continue
                val name = text(item.opt("title")).trim()
                if (name.isNotBlank() && text(item.opt("subtitle")).isBlank() && name !in out) out.add(name)
            }
        }
        return out
    }

    // ------------------------------------------------------------------------------------------
    // Descripción
    // ------------------------------------------------------------------------------------------

    private fun description(json: JSONObject): String {
        var found: String? = null
        walk(json) { key, value ->
            if (found == null && key == "attributedDescriptionBodyText" && value is JSONObject) {
                found = value.optString("content").takeIf { it.isNotBlank() }
            }
        }
        if (found == null) {
            walk(json) { key, value ->
                if (found == null && key == "attributedDescription" && value is JSONObject) {
                    found = value.optString("content").takeIf { it.isNotBlank() }
                }
            }
        }
        return found.orEmpty()
    }

    // ------------------------------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------------------------------

    /** Versión de la web de YouTube: "2.AAAAMMDD.01.00" con la fecha de hace dos días (la de hoy puede no existir aún). */
    private fun webVersion(): String {
        val format = SimpleDateFormat("yyyyMMdd", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return "2." + format.format(Date(System.currentTimeMillis() - 2 * DAY_MS)) + ".01.00"
    }

    private const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val MAX_DEPTH = 60

    /** Recorre todo el JSON (YouTube cambia a menudo dónde pone cada cosa, así que se busca por nombre). */
    private fun walk(node: Any?, depth: Int = 0, visit: (String, Any?) -> Unit) {
        if (depth > MAX_DEPTH) return
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = node.opt(key)
                    visit(key, value)
                    if (value is JSONObject || value is JSONArray) walk(value, depth + 1, visit)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                val value = node.opt(i)
                if (value is JSONObject || value is JSONArray) walk(value, depth + 1, visit)
            }
        }
    }

    /** "texto", {"content": "..."}, {"simpleText": "..."} o {"runs": [{"text": "..."}]}. */
    private fun text(value: Any?): String = when (value) {
        is String -> value
        is JSONObject -> value.optString("content").ifEmpty {
            value.optString("simpleText").ifEmpty {
                value.optJSONArray("runs")?.let { runs ->
                    (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
                }.orEmpty()
            }
        }
        else -> ""
    }

    private fun JSONObject.obj(vararg keys: String): JSONObject? {
        var current: JSONObject? = this
        for (key in keys) current = current?.optJSONObject(key) ?: return null
        return current
    }
}
