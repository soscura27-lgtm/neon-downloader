package com.deniscerri.ytdl.ui.lyrics

import com.deniscerri.ytdl.util.extractors.LrcLibUtil
import java.net.URLEncoder

/**
 * Letras de NetEase Cloud Music (music.163.com): un catálogo enorme, también de música latina, casi siempre con
 * tiempos (formato LRC). Se usa su API pública de la web, la misma que usan otros reproductores libres.
 *
 * Todo bloquea: llamar desde un hilo de fondo.
 */
internal object NetEaseLyrics {

    private const val API = "https://music.163.com/api/"
    private val HEADERS = mapOf("Referer" to "https://music.163.com/")

    class Song(val id: Long, val title: String, val artists: List<String>, val album: String, val durationSec: Int)

    class Found(val lines: List<LyricsFinder.Line>, val text: String, val timed: Boolean)

    /**
     * Créditos que NetEase pone como primeras líneas ("作词 : ...", "作曲 : ...", "Lyrics by：..."): no son letra.
     */
    private val credit = Regex(
        """^\s*(作词|作曲|编曲|制作人|制作|混音|母带|录音|和声|和音|吉他|贝斯|鼓|弦乐|监制|出品|发行|统筹|策划|词|曲|""" +
                """lyrics by|lyricist|composed by|composer|written by|writer|producer|produced by|arranged by|""" +
                """arranger|mixed by|mastered by|op|sp)\s*[:：]""",
        RegexOption.IGNORE_CASE
    )

    /** Pista instrumental ("纯音乐，请欣赏" = música sin letra). */
    private const val INSTRUMENTAL = "纯音乐"

    fun search(query: String, limit: Int = 8): List<Song> {
        if (query.isBlank()) return emptyList()
        val q = URLEncoder.encode(query, "UTF-8")
        val json = LyricsHttp.getJson("${API}search/get?s=$q&type=1&limit=$limit", HEADERS) ?: return emptyList()
        val songs = json.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        val out = ArrayList<Song>()
        for (i in 0 until songs.length()) {
            val song = songs.optJSONObject(i) ?: continue
            val id = song.optLong("id", 0L)
            val title = song.optString("name").trim()
            if (id <= 0 || title.isBlank()) continue
            val artistArray = song.optJSONArray("artists") ?: song.optJSONArray("ar")
            val artists = ArrayList<String>()
            if (artistArray != null) {
                for (j in 0 until artistArray.length()) {
                    artistArray.optJSONObject(j)?.optString("name")?.trim()?.takeIf { it.isNotBlank() }?.let { artists.add(it) }
                }
            }
            val album = (song.optJSONObject("album") ?: song.optJSONObject("al"))?.optString("name").orEmpty().trim()
            val durationMs = song.optLong("duration", song.optLong("dt", 0L))
            out.add(Song(id, title, artists, album, (durationMs / 1000).toInt()))
        }
        return out
    }

    /** La letra de la canción [id]; null si no tiene (o es instrumental). */
    fun lyrics(id: Long): Found? {
        val json = LyricsHttp.getJson("${API}song/lyric?id=$id&lv=1&tv=-1", HEADERS) ?: return null
        if (json.optBoolean("nolyric") || json.optBoolean("uncollected")) return null
        val raw = json.optJSONObject("lrc")?.optString("lyric").orEmpty()
        if (raw.isBlank() || raw.contains(INSTRUMENTAL)) return null

        val parsed = LrcLibUtil.parseLrc(raw).filterNot { credit.containsMatchIn(it.text) }
        val timed = parsed.size >= 2 && parsed.any { it.timeMs != parsed.first().timeMs }
        val lines = if (timed) {
            parsed.map { LyricsFinder.Line(it.timeMs, it.text.trim()) }
        } else {
            // sin tiempos de verdad: el texto tal cual, sin las marcas de tiempo ni los créditos
            raw.lines()
                .map { it.replace(Regex("""\[[^\]]*]"""), "").trim() }
                .filterNot { credit.containsMatchIn(it) }
                .map { LyricsFinder.Line(-1, it) }
        }
        val text = lines.map { it.text }.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
        if (text.count { it.isLetter() } < MIN_LETTERS) return null
        return Found(lines, text, timed)
    }

    private const val MIN_LETTERS = 20
}
