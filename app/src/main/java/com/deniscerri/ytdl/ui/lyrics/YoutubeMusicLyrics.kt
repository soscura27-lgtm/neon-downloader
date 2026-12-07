package com.deniscerri.ytdl.ui.lyrics

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Letras de YouTube Music: las mismas que enseña su app (vienen de Musixmatch o de LyricFind).
 *
 * Se usa la API interna de la web de YouTube Music (la misma que usan ytmusicapi y otros reproductores libres):
 *  - "next" con el vídeo: nombre real de la canción, artistas, álbum, duración, tipo de vídeo y el identificador
 *    de su pestaña "Letra".
 *  - "browse" con ese identificador: la letra. Con el cliente de Android llega con tiempos (línea a línea); con
 *    el de la web, solo el texto.
 *  - "search" solo de canciones: la pista oficial de una canción por su nombre. Así se encuentra la letra aunque lo
 *    que suena sea un vídeo con letra, un cover o una subida de otro canal, que en YouTube Music no tienen letra.
 *
 * Todo bloquea: llamar desde un hilo de fondo.
 */
internal object YoutubeMusicLyrics {

    private const val API = "https://music.youtube.com/youtubei/v1/"
    private const val ORIGIN = "https://music.youtube.com"
    private const val WEB_CLIENT = "WEB_REMIX"
    private const val ANDROID_CLIENT = "ANDROID_MUSIC"
    private const val ANDROID_VERSION = "7.21.50"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"

    private val JSON = "application/json".toMediaType()

    /** Filtro de búsqueda "Canciones" (el mismo que manda la web de YouTube Music). */
    private const val SONGS_FILTER = "EgWKAQIIAWoMEA4QChADEAQQCRAF"

    /** Identificador de visitante que devuelve YouTube; se reenvía en las siguientes peticiones. */
    @Volatile
    private var visitorData: String? = null

    private val client: OkHttpClient
        get() = LyricsHttp.client

    /** Lo que YouTube Music sabe del vídeo. */
    class Info(
        val title: String,
        val artists: List<String>,
        val album: String,
        val durationSec: Int,
        /** MUSIC_VIDEO_TYPE_ATV (la canción), _OMV (videoclip oficial), _UGC (subido por alguien)... */
        val videoType: String,
        /** Duración de la otra versión (canción ↔ videoclip), si YouTube Music la conoce. */
        val counterpartDurationSec: Int,
        val lyricsBrowseId: String?
    ) {
        /** Es una canción de verdad (la pista, su audio oficial o su videoclip), no un vídeo subido por alguien. */
        val isSong: Boolean
            get() = videoType in SONG_TYPES

        /**
         * Los tiempos de la letra son los de la canción: valen para este vídeo si es la canción misma (o su audio
         * oficial), o un videoclip que dura lo mismo que la canción.
         */
        val timingMatchesSong: Boolean
            get() = when (videoType) {
                "MUSIC_VIDEO_TYPE_ATV", "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC" -> true
                "MUSIC_VIDEO_TYPE_OMV" -> counterpartDurationSec > 0 && durationSec > 0 &&
                        abs(counterpartDurationSec - durationSec) <= 3
                else -> false
            }
    }

    /** Una canción encontrada al buscar por nombre. */
    class Song(
        val videoId: String,
        val title: String,
        val artists: List<String>,
        val album: String,
        val durationSec: Int,
        val videoType: String
    )

    /** La letra tal como llega: con tiempos ([lines] con timeMs >= 0) o solo el texto. */
    class Found(val lines: List<LyricsFinder.Line>, val text: String, val timed: Boolean, val sourceNote: String)

    // ------------------------------------------------------------------------------------------
    // Información del vídeo
    // ------------------------------------------------------------------------------------------

    /** null si YouTube Music no conoce el vídeo. IOException si no se pudo preguntar. */
    fun info(videoId: String, hl: String, gl: String): Info? {
        val body = JSONObject()
            .put("context", context(WEB_CLIENT, webVersion(), hl, gl))
            .put("videoId", videoId)
            .put("isAudioOnly", true)
        val json = post("next", body) ?: return null
        val watchNext = json.obj(
            "contents", "singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer", "watchNextTabbedResultsRenderer"
        ) ?: return null
        val tabs = watchNext.optJSONArray("tabs") ?: return null

        var lyricsId: String? = null
        var queue: JSONArray? = null
        for (i in 0 until tabs.length()) {
            val tab = tabs.optJSONObject(i)?.optJSONObject("tabRenderer") ?: continue
            tab.obj("content", "musicQueueRenderer", "content", "playlistPanelRenderer")
                ?.optJSONArray("contents")
                ?.let { if (queue == null) queue = it }
            val browse = tab.obj("endpoint", "browseEndpoint") ?: continue
            val pageType = browse.obj(
                "browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig"
            )?.optString("pageType").orEmpty()
            val id = browse.optString("browseId")
            // la pestaña "Letra" (la segunda); si no hay letra, viene sin enlace ("unselectable")
            if (id.isNotBlank() && (pageType == "MUSIC_PAGE_TYPE_TRACK_LYRICS" || (pageType.isBlank() && i == 1))) {
                lyricsId = id
            }
        }

        val current = queue?.let { currentTrack(it, videoId) }
        return Info(
            title = current?.title.orEmpty(),
            artists = current?.artists ?: emptyList(),
            album = current?.album.orEmpty(),
            durationSec = current?.durationSec ?: 0,
            videoType = current?.videoType.orEmpty(),
            counterpartDurationSec = current?.counterpartDurationSec ?: 0,
            lyricsBrowseId = lyricsId
        )
    }

    private class Track(
        val title: String,
        val artists: List<String>,
        val album: String,
        val durationSec: Int,
        val videoType: String,
        val counterpartDurationSec: Int
    )

    /** La pista que suena en la cola de "A continuación" (la primera, o la marcada como seleccionada). */
    private fun currentTrack(queue: JSONArray, videoId: String): Track? {
        var fallback: Track? = null
        for (i in 0 until queue.length()) {
            val item = queue.optJSONObject(i) ?: continue
            val wrapper = item.optJSONObject("playlistPanelVideoWrapperRenderer")
            val video = item.optJSONObject("playlistPanelVideoRenderer")
                ?: wrapper?.obj("primaryRenderer", "playlistPanelVideoRenderer")
                ?: continue
            val counterpart = wrapper?.optJSONArray("counterpart")
                ?.optJSONObject(0)
                ?.obj("counterpartRenderer", "playlistPanelVideoRenderer")
            val track = parseTrack(video, counterpart)
            if (video.optString("videoId") == videoId || video.optBoolean("selected")) return track
            if (fallback == null) fallback = track
        }
        return fallback
    }

    private fun parseTrack(video: JSONObject, counterpart: JSONObject?): Track {
        val artists = ArrayList<String>()
        var album = ""
        // "Artista & Artista • Álbum • 2024" (o "Canal • 1.2 M de vistas" en vídeos subidos por alguien)
        val runs = video.optJSONObject("longBylineText")?.optJSONArray("runs")
        var group = 0
        if (runs != null) {
            for (i in 0 until runs.length()) {
                val run = runs.optJSONObject(i) ?: continue
                val text = run.optString("text")
                if (text.trim() == "•") {
                    group++
                    continue
                }
                val browse = run.obj("navigationEndpoint", "browseEndpoint")
                val browseId = browse?.optString("browseId").orEmpty()
                when {
                    browseId.startsWith("MPRE") -> album = text.trim()
                    group == 0 && text.isNotBlank() && text.trim() !in SEPARATORS -> artists.add(text.trim())
                }
            }
        }
        return Track(
            title = video.runsText("title").trim(),
            artists = artists,
            album = album,
            durationSec = parseDuration(video.runsText("lengthText")),
            videoType = video.obj(
                "navigationEndpoint", "watchEndpoint", "watchEndpointMusicSupportedConfigs", "watchEndpointMusicConfig"
            )?.optString("musicVideoType").orEmpty(),
            counterpartDurationSec = counterpart?.let { parseDuration(it.runsText("lengthText")) } ?: 0
        )
    }

    // ------------------------------------------------------------------------------------------
    // Buscar canciones por nombre
    // ------------------------------------------------------------------------------------------

    /** Las canciones que YouTube Music encuentra con [query] ("artista canción"), en su orden. */
    fun searchSongs(query: String, hl: String, gl: String): List<Song> {
        if (query.isBlank()) return emptyList()
        val body = JSONObject()
            .put("context", context(WEB_CLIENT, webVersion(), hl, gl))
            .put("query", query)
            .put("params", SONGS_FILTER)
        val json = post("search", body) ?: return emptyList()
        val out = ArrayList<Song>()
        collect(json, "musicResponsiveListItemRenderer") { item ->
            parseSong(item)?.let { song -> if (out.none { it.videoId == song.videoId }) out.add(song) }
        }
        return out
    }

    /**
     * Una fila de resultados: flexColumns[0] es el nombre; flexColumns[1], "Artista y Artista • Álbum • 3:45" (los
     * artistas llevan a su canal, el álbum a su página "MPRE...").
     */
    private fun parseSong(item: JSONObject): Song? {
        val columns = item.optJSONArray("flexColumns") ?: return null
        fun column(index: Int): JSONArray? = columns.optJSONObject(index)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs")

        val titleRuns = column(0) ?: return null
        val title = (0 until titleRuns.length()).joinToString("") { titleRuns.optJSONObject(it)?.optString("text").orEmpty() }.trim()
        val watch = titleRuns.optJSONObject(0)?.obj("navigationEndpoint", "watchEndpoint")
        val videoId = item.obj("playlistItemData")?.optString("videoId")?.takeIf { it.isNotBlank() }
            ?: watch?.optString("videoId")?.takeIf { it.isNotBlank() }
            ?: return null
        if (title.isBlank()) return null

        val artists = ArrayList<String>()
        var album = ""
        var duration = 0
        var group = 0
        column(1)?.let { runs ->
            for (i in 0 until runs.length()) {
                val run = runs.optJSONObject(i) ?: continue
                val text = run.optString("text").trim()
                if (text == "•") {
                    group++
                    continue
                }
                val browseId = run.obj("navigationEndpoint", "browseEndpoint")?.optString("browseId").orEmpty()
                when {
                    browseId.startsWith("MPRE") -> album = text
                    TIME.matches(text) -> duration = parseDuration(text)
                    group == 0 && text.isNotBlank() && text !in SEPARATORS -> artists.add(text)
                }
            }
        }
        val type = watch?.obj("watchEndpointMusicSupportedConfigs", "watchEndpointMusicConfig")
            ?.optString("musicVideoType")
            ?: findString(item, "musicVideoType")
        return Song(videoId, title, artists, album, duration, type.orEmpty())
    }

    // ------------------------------------------------------------------------------------------
    // Letra
    // ------------------------------------------------------------------------------------------

    /**
     * La letra de la pestaña "Letra": con el cliente de Android llega con tiempos y con el de la web, como texto con
     * las estrofas separadas (que es lo que se copia). null si no hay letra.
     */
    fun lyrics(browseId: String, hl: String, gl: String): Found? {
        val android = runCatching {
            post(
                "browse",
                JSONObject()
                    .put("context", context(ANDROID_CLIENT, ANDROID_VERSION, hl, gl))
                    .put("browseId", browseId)
            )
        }.getOrNull()
        val timed = android?.let { parseTimed(it) }
        if (timed == null) android?.let { parsePlain(it) }?.let { return it }

        val request = JSONObject()
            .put("context", context(WEB_CLIENT, webVersion(), hl, gl))
            .put("browseId", browseId)
        // con la letra con tiempos ya en la mano, el texto de la web es un extra: si falla, no pasa nada
        val web = if (timed != null) runCatching { post("browse", request) }.getOrNull() else post("browse", request)
        val plain = web?.let { parsePlain(it) }
        if (timed == null) return plain
        if (plain == null) return timed
        return Found(
            lines = timed.lines,
            text = plain.text,
            timed = true,
            sourceNote = timed.sourceNote.ifBlank { plain.sourceNote }
        )
    }

    /**
     * contents.elementRenderer...timedLyricsModel.lyricsData.timedLyricsData:
     * [{"lyricLine": "...", "cueRange": {"startTimeMilliseconds": "6800", ...}}]. YouTube prueba variantes de este
     * formato (se vio una con otros nombres), así que el inicio de cada línea se busca también con nombres parecidos;
     * si no se reconoce ninguna línea, la letra se pide como texto.
     */
    private fun parseTimed(json: JSONObject): Found? {
        val data = json.obj(
            "contents", "elementRenderer", "newElement", "type", "componentType", "model",
            "timedLyricsModel", "lyricsData"
        ) ?: return null
        val timed = data.optJSONArray("timedLyricsData") ?: return null
        val lines = ArrayList<LyricsFinder.Line>()
        for (i in 0 until timed.length()) {
            val item = unwrap(timed.optJSONObject(i) ?: continue)
            val start = startOf(item) ?: continue
            lines.add(LyricsFinder.Line(start, textOf(item)))
        }
        if (lines.none { it.text.isNotBlank() }) return null
        lines.sortBy { it.timeMs }
        // la letra para copiar: sin las notas (♪) de las partes sin voz
        val text = lines.map { it.text }.filter { it.isNotBlank() && it != "♪" }.joinToString("\n").trim()
        return Found(
            lines = lines,
            text = text,
            timed = true,
            sourceNote = data.optString("sourceMessage").trim()
        )
    }

    /** {"timedLyricsLine": {"lyricLine": ..., "cueRange": ...}} -> lo de dentro. */
    private fun unwrap(item: JSONObject): JSONObject {
        if (item.has("cueRange") || item.has("lyricLine") || item.length() != 1) return item
        return item.optJSONObject(item.keys().next()) ?: item
    }

    /** Milisegundo en el que empieza la línea. */
    private fun startOf(item: JSONObject): Long? {
        val places = listOfNotNull(item.optJSONObject("cueRange"), item.optJSONObject("timeRange"), item)
        for (place in places) {
            for (key in START_KEYS) {
                place.opt(key)?.toString()?.toDoubleOrNull()?.let { return it.toLong() }
            }
            val names = place.keys().asSequence().toList()
            // otros nombres: "start...ms" / "start...millis" en milisegundos, "start...sec" en segundos
            names.firstOrNull { it.contains("start", true) && (it.contains("ms", true) || it.contains("milli", true)) }
                ?.let { key -> place.opt(key)?.toString()?.toDoubleOrNull()?.let { return it.toLong() } }
            names.firstOrNull { it.contains("start", true) && it.contains("sec", true) }
                ?.let { key -> place.opt(key)?.toString()?.toDoubleOrNull()?.let { return (it * 1000).toLong() } }
        }
        return null
    }

    private fun textOf(item: JSONObject): String {
        for (key in TEXT_KEYS) {
            val value = item.opt(key) ?: continue
            val text = when (value) {
                is JSONObject -> value.optJSONArray("runs")?.let { runs ->
                    (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
                } ?: value.optString("simpleText")
                else -> value.toString()
            }
            return text.trim()
        }
        return ""
    }

    /** contents.sectionListRenderer.contents[].musicDescriptionShelfRenderer { description, footer } */
    private fun parsePlain(json: JSONObject): Found? {
        val contents = json.obj("contents", "sectionListRenderer")?.optJSONArray("contents") ?: return null
        for (i in 0 until contents.length()) {
            val shelf = contents.optJSONObject(i)?.optJSONObject("musicDescriptionShelfRenderer") ?: continue
            val text = shelf.runsText("description").replace("\r\n", "\n").trim()
            if (text.isBlank()) continue
            return Found(
                lines = text.lines().map { LyricsFinder.Line(-1, it.trim()) },
                text = text,
                timed = false,
                sourceNote = shelf.runsText("footer").trim()
            )
        }
        return null
    }

    // ------------------------------------------------------------------------------------------
    // Peticiones
    // ------------------------------------------------------------------------------------------

    private fun context(clientName: String, clientVersion: String, hl: String, gl: String): JSONObject {
        val client = JSONObject()
            .put("clientName", clientName)
            .put("clientVersion", clientVersion)
            .put("hl", hl)
            .put("gl", gl)
        visitorData?.let { client.put("visitorData", it) }
        return JSONObject().put("client", client).put("user", JSONObject())
    }

    /** Versión de la web de YouTube Music: "1.AAAAMMDD.01.00" con la fecha de hoy, como hace ytmusicapi. */
    private fun webVersion(): String {
        val today = SimpleDateFormat("yyyyMMdd", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        return "1.$today.01.00"
    }

    /** null si YouTube responde que no existe (400/404). IOException si no se pudo preguntar. */
    private fun post(endpoint: String, body: JSONObject): JSONObject? {
        val builder = Request.Builder()
            .url("$API$endpoint?prettyPrint=false")
            .post(body.toString().toRequestBody(JSON))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("Origin", ORIGIN)
            .header("Referer", "$ORIGIN/")
        visitorData?.let { builder.header("X-Goog-Visitor-Id", it) }
        client.newCall(builder.build()).execute().use { response ->
            if (response.code == 400 || response.code == 404) return null
            if (!response.isSuccessful) throw IOException("YouTube Music: HTTP ${response.code}")
            val json = JSONObject(response.body.string())
            json.optJSONObject("responseContext")
                ?.optString("visitorData")
                ?.takeIf { it.isNotBlank() }
                ?.let { visitorData = it }
            return json
        }
    }

    // ------------------------------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------------------------------

    private val SEPARATORS = setOf("&", ",", "y", "and", "x", "·")
    private val TIME = Regex("""^\d{1,2}(:\d{2}){1,2}$""")
    private val SONG_TYPES = setOf(
        "MUSIC_VIDEO_TYPE_ATV", "MUSIC_VIDEO_TYPE_OMV", "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC"
    )

    /** Llama a [visit] con cada objeto llamado [name], esté donde esté. */
    private fun collect(node: Any?, name: String, depth: Int = 0, visit: (JSONObject) -> Unit) {
        if (depth > 60) return
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = node.opt(key)
                    if (key == name && value is JSONObject) visit(value) else collect(value, name, depth + 1, visit)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), name, depth + 1, visit)
        }
    }

    /** El primer texto llamado [name] dentro de [node]. */
    private fun findString(node: Any?, name: String, depth: Int = 0): String? {
        if (depth > 30) return null
        when (node) {
            is JSONObject -> {
                node.opt(name)?.let { if (it is String) return it }
                val keys = node.keys()
                while (keys.hasNext()) findString(node.opt(keys.next()), name, depth + 1)?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) findString(node.opt(i), name, depth + 1)?.let { return it }
        }
        return null
    }
    private val START_KEYS = listOf("startTimeMilliseconds", "startTimeMs", "startMs", "startTimeMillis")
    private val TEXT_KEYS = listOf("lyricLine", "text", "line", "lyric")

    private fun JSONObject.obj(vararg keys: String): JSONObject? {
        var current: JSONObject? = this
        for (key in keys) current = current?.optJSONObject(key) ?: return null
        return current
    }

    /** Texto de un campo con "runs" (la forma en que YouTube manda casi todos los textos). */
    private fun JSONObject.runsText(key: String): String {
        val field = optJSONObject(key) ?: return ""
        val runs = field.optJSONArray("runs") ?: return field.optString("simpleText")
        val text = StringBuilder()
        for (i in 0 until runs.length()) text.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        return text.toString()
    }

    /** "3:52" o "1:02:10" -> segundos. */
    private fun parseDuration(text: String): Int {
        val parts = text.trim().split(":").map { it.trim().toIntOrNull() ?: return 0 }
        if (parts.isEmpty() || parts.size > 3) return 0
        return parts.fold(0) { total, part -> total * 60 + part }
    }
}
