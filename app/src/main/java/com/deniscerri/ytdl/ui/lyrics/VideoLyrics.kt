package com.deniscerri.ytdl.ui.lyrics

import android.content.Context
import android.util.LruCache
import com.deniscerri.ytdl.database.DBManager
import com.deniscerri.ytdl.util.extractors.ytdlp.YTDLPUtil
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * La letra sacada del propio vídeo, para cuando YouTube Music y LRCLIB no la tienen (covers, canciones poco
 * conocidas, versiones en directo...):
 *  - los subtítulos que subió el autor (con tiempos: van exactos con el vídeo),
 *  - la letra pegada en la descripción (sin tiempos),
 *  - los subtítulos automáticos de YouTube, que son su reconocimiento de voz del vídeo (con tiempos; pueden tener
 *    errores).
 *
 * yt-dlp (el mismo de las descargas, con la cuenta y los ajustes de YouTube de la app) dice qué subtítulos hay y
 * trae la descripción; después cada subtítulo se lee de su dirección o, si YouTube no lo deja, lo baja yt-dlp.
 * Tarda unos segundos (yt-dlp arranca cada vez), por eso lo encontrado se guarda en memoria.
 */
internal object VideoLyrics {

    enum class Kind { CAPTIONS, DESCRIPTION, AUTO_CAPTIONS }

    /** Una letra que se pudo sacar del vídeo. */
    class Option(val kind: Kind, val lines: List<LyricsFinder.Line>, val text: String, val title: String) {
        val timed: Boolean
            get() = kind != Kind.DESCRIPTION
    }

    /** Más tiempo que esto entre dos líneas de subtítulos es un cambio de estrofa (al copiar, línea en blanco). */
    private const val STANZA_GAP_MS = 6000L

    /**
     * Subtítulos automáticos: el verso se corta al final de cada frase (el reconocimiento de voz pone los puntos), en
     * un silencio largo (al cantar, cada palabra dura bastante) o cuando ya es muy largo. Nunca queda un verso de una o
     * dos palabras sueltas por una nota larga.
     */
    private const val WORD_PAUSE_MS = 1800L
    private const val MIN_WORDS_FOR_PAUSE = 3
    private const val MAX_WORDS = 12
    private const val MIN_LINES = 4
    private const val MIN_LETTERS = 40

    private val cache = LruCache<String, List<Option>>(20)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    fun cached(videoId: String): List<Option>? = cache.get(videoId)

    /**
     * Todas las letras que se pueden sacar del vídeo, de la más fiable a la menos (lista vacía si no trae ninguna).
     * Lanza una excepción si no se pudo preguntar a YouTube.
     */
    suspend fun extract(context: Context, videoId: String): List<Option> {
        cache.get(videoId)?.let { return it }
        val app = context.applicationContext
        val url = "https://www.youtube.com/watch?v=$videoId"
        val ytdlp = YTDLPUtil(app, DBManager.getInstance(app).commandTemplateDao)
        val info = ytdlp.getVideoTextInfo(url).getOrThrow()
        val title = info.optString("title").takeIf { !info.isNull("title") }.orEmpty()

        val options = ArrayList<Option>()
        val manual = info.optJSONObject("subtitles")
        val automatic = info.optJSONObject("automatic_captions")
        val originalAuto = automatic?.keys()?.asSequence()?.firstOrNull { it.endsWith("-orig") }
        // el idioma del vídeo: el que dice yt-dlp o, si no, el de los subtítulos automáticos originales
        val language = info.optString("language").takeIf { !info.isNull("language") && it.isNotBlank() }
            ?: originalAuto?.removeSuffix("-orig")

        // 1. subtítulos del autor en el idioma del vídeo (una traducción no es la letra)
        chooseManual(manual, language)?.let { key ->
            readTrack(ytdlp, url, manual!!.optJSONArray(key), key, automatic = false)
                ?.takeIf { useful(it) }
                ?.let { options.add(Option(Kind.CAPTIONS, it, textOf(it), title)) }
        }

        // 2. la letra pegada en la descripción
        val description = info.optString("description").takeIf { !info.isNull("description") }.orEmpty()
        DescriptionLyrics.find(description)?.let { text ->
            options.add(Option(Kind.DESCRIPTION, text.lines().map { LyricsFinder.Line(-1, it.trim()) }, text, title))
        }

        // 3. los automáticos de YouTube en el idioma original (lo que reconoce de la voz)
        val autoKey = originalAuto ?: language?.takeIf { automatic?.has(it) == true }
        if (autoKey != null) {
            readTrack(ytdlp, url, automatic?.optJSONArray(autoKey), autoKey, automatic = true)
                ?.takeIf { useful(it) }
                ?.let { options.add(Option(Kind.AUTO_CAPTIONS, it, textOf(it), title)) }
        }

        cache.put(videoId, options)
        return options
    }

    private fun chooseManual(manual: JSONObject?, language: String?): String? {
        if (manual == null) return null
        val keys = manual.keys().asSequence().filter { it != "live_chat" }.toList()
        if (keys.isEmpty()) return null
        if (language == null) {
            val device = Locale.getDefault().language
            return keys.firstOrNull { it == device || it.startsWith("$device-") } ?: keys.first()
        }
        return keys.firstOrNull { it == language || it.startsWith("$language-") }
    }

    // ------------------------------------------------------------------------------------------
    // Leer un subtítulo
    // ------------------------------------------------------------------------------------------

    /** Las líneas de un subtítulo: de su dirección (json3 o vtt) o, si YouTube no lo deja leer, bajado por yt-dlp. */
    private suspend fun readTrack(
        ytdlp: YTDLPUtil,
        url: String,
        formats: JSONArray?,
        key: String,
        automatic: Boolean
    ): List<LyricsFinder.Line>? {
        val byExt = HashMap<String, String>()
        if (formats != null) {
            for (i in 0 until formats.length()) {
                val format = formats.optJSONObject(i) ?: continue
                val ext = format.optString("ext")
                val link = format.optString("url")
                if (ext.isNotBlank() && link.startsWith("http")) byExt.putIfAbsent(ext, link)
            }
        }
        for (ext in listOf("json3", "vtt")) {
            val link = byExt[ext] ?: continue
            val body = runCatching { fetch(link) }.getOrNull() ?: continue
            val lines = parse(body, ext, automatic)
            if (lines.isNotEmpty()) return lines
        }
        val file = ytdlp.downloadSubtitle(url, key, automatic).getOrNull() ?: return null
        return try {
            parse(file.readText(Charsets.UTF_8), file.extension, automatic)
        } finally {
            runCatching { file.delete() }
        }
    }

    private fun fetch(link: String): String? {
        val request = Request.Builder().url(link).header("User-Agent", "Mozilla/5.0").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return response.body.string().takeIf { it.isNotBlank() }
        }
    }

    fun parse(text: String, ext: String, automatic: Boolean): List<LyricsFinder.Line> {
        val json = ext.equals("json3", true) || text.trimStart().startsWith("{")
        val lines = when {
            // los automáticos vienen cortados por tiempo ("We're no strangers to" / "love. You know..."): se rehacen
            // los versos con el momento de cada palabra
            json && automatic -> parseJson3Words(text).ifEmpty { parseJson3(text) }
            json -> parseJson3(text)
            else -> parseVtt(text)
        }
        return withoutRepeats(lines)
    }

    /**
     * Subtítulos automáticos en json3: cada palabra trae su momento ("tOffsetMs"). Los versos se cortan en las pausas,
     * después de un punto o cuando ya son largos, que es como se canta.
     */
    private fun parseJson3Words(text: String): List<LyricsFinder.Line> {
        val events = runCatching { JSONObject(text).optJSONArray("events") }.getOrNull() ?: return emptyList()
        val words = ArrayList<Pair<Long, String>>()
        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i) ?: continue
            val segs = event.optJSONArray("segs") ?: continue
            val start = event.optLong("tStartMs", -1L)
            if (start < 0) continue
            for (j in 0 until segs.length()) {
                val seg = segs.optJSONObject(j) ?: continue
                val word = clean(seg.optString("utf8"))
                if (word.isBlank()) continue
                words.add(start + seg.optLong("tOffsetMs", 0L) to word)
            }
        }
        words.sortBy { it.first }

        // versos: momento de inicio, palabras y si terminó una frase (punto, interrogación...)
        class Verse(val start: Long, val words: ArrayList<String>, var endsSentence: Boolean)
        val verses = ArrayList<Verse>()
        val current = ArrayList<String>()
        var lineStart = 0L
        var lastTime = 0L
        fun endsSentence(word: String?) = word != null && (word.endsWith('.') || word.endsWith('?') || word.endsWith('!'))
        fun flush() {
            if (current.isEmpty()) return
            val previous = verses.lastOrNull()
            // una o dos palabras sueltas tras una nota larga ("strangers to" / "love") van con el verso anterior
            if (current.size <= 2 && previous != null && !previous.endsSentence &&
                previous.words.size + current.size <= MAX_WORDS
            ) {
                previous.words.addAll(current)
                previous.endsSentence = endsSentence(current.last())
            } else {
                verses.add(Verse(lineStart, ArrayList(current), endsSentence(current.last())))
            }
            current.clear()
        }
        for ((time, word) in words) {
            val pause = time - lastTime >= WORD_PAUSE_MS && current.size >= MIN_WORDS_FOR_PAUSE
            if (current.isNotEmpty() && (endsSentence(current.last()) || pause || current.size >= MAX_WORDS)) {
                flush()
            }
            if (current.isEmpty()) lineStart = time
            current.add(word)
            lastTime = time
        }
        flush()

        return verses.mapNotNull { verse ->
            var line = verse.words.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            // el reconocimiento de voz pone puntos al final de las frases; en una letra sobran
            if (line.endsWith(".") && !line.endsWith("..")) line = line.dropLast(1)
            line.takeIf { it.isNotBlank() }?.let { LyricsFinder.Line(verse.start, it) }
        }
    }

    /** json3 de YouTube: {"events": [{"tStartMs", "dDurationMs", "segs": [{"utf8"}]}]}. */
    private fun parseJson3(text: String): List<LyricsFinder.Line> {
        val events = runCatching { JSONObject(text).optJSONArray("events") }.getOrNull() ?: return emptyList()
        val out = ArrayList<LyricsFinder.Line>()
        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i) ?: continue
            val segs = event.optJSONArray("segs") ?: continue
            val start = event.optLong("tStartMs", -1L)
            if (start < 0) continue
            val joined = StringBuilder()
            for (j in 0 until segs.length()) joined.append(segs.optJSONObject(j)?.optString("utf8").orEmpty())
            // un mismo subtítulo puede traer dos líneas: la segunda empieza un poco después
            val parts = joined.toString().split('\n').map { clean(it) }.filter { it.isNotBlank() }
            val duration = event.optLong("dDurationMs", 0L).coerceAtLeast(0L)
            parts.forEachIndexed { index, part ->
                out.add(LyricsFinder.Line(start + duration * index / parts.size, part))
            }
        }
        return out.sortedBy { it.timeMs }
    }

    /** WebVTT: "00:01:02.500 --> 00:01:05.000" y el texto debajo (los automáticos repiten la línea anterior). */
    private fun parseVtt(text: String): List<LyricsFinder.Line> {
        val out = ArrayList<LyricsFinder.Line>()
        val rows = text.replace("\r\n", "\n").split('\n')
        var i = 0
        while (i < rows.size) {
            val row = rows[i]
            if (row.contains("-->")) {
                val start = parseVttTime(row.substringBefore("-->").trim())
                i++
                while (i < rows.size && rows[i].isNotBlank()) {
                    val line = clean(rows[i].replace(Regex("<[^>]*>"), ""))
                    if (start >= 0 && line.isNotBlank()) out.add(LyricsFinder.Line(start, line))
                    i++
                }
            } else {
                i++
            }
        }
        return out.sortedBy { it.timeMs }
    }

    private fun parseVttTime(raw: String): Long {
        val parts = raw.split(':')
        return runCatching {
            val seconds = parts.last().replace(',', '.').toDouble()
            val minutes = parts.getOrNull(parts.size - 2)?.toLong() ?: 0L
            val hours = if (parts.size >= 3) parts[parts.size - 3].toLong() else 0L
            ((hours * 3600 + minutes * 60) * 1000 + seconds * 1000).toLong()
        }.getOrDefault(-1L)
    }

    /** Sin marcas de sonido ("[Música]", "(Aplausos)", ♪) ni espacios de más. */
    private val soundTags = Regex(
        """[\[(（]\s*(m[uú]sica|music|musique|musik|aplausos?|applause|risas?|laughter|instrumental|intro|outro|""" +
                """silencio|silence|canto|singing|vocalizing|vocalizaci[oó]n|♪+)\s*[\])）]""",
        RegexOption.IGNORE_CASE
    )

    private fun clean(raw: String): String {
        var line = soundTags.replace(raw, " ")
        line = line.replace(Regex("""\[[^\]]{0,40}]"""), " ")
        line = line.replace("♪", " ").replace("♫", " ").replace(">>", " ")
        return line.replace(Regex("\\s+"), " ").trim()
    }

    /** Fuera las líneas repetidas seguidas (los subtítulos automáticos repiten mucho). */
    private fun withoutRepeats(lines: List<LyricsFinder.Line>): List<LyricsFinder.Line> {
        val out = ArrayList<LyricsFinder.Line>(lines.size)
        for (line in lines) {
            val last = out.lastOrNull()
            if (last != null && last.text.equals(line.text, ignoreCase = true)) continue
            out.add(line)
        }
        return out
    }

    /** ¿Hay letra de verdad? (no solo "[Música]" o un par de palabras). */
    private fun useful(lines: List<LyricsFinder.Line>): Boolean {
        val letters = lines.sumOf { line -> line.text.count { it.isLetter() } }
        return lines.size >= MIN_LINES && letters >= MIN_LETTERS
    }

    /** La letra para copiar: una línea por subtítulo y una línea en blanco donde hay una pausa larga. */
    private fun textOf(lines: List<LyricsFinder.Line>): String {
        val text = StringBuilder()
        lines.forEachIndexed { index, line ->
            if (index > 0) {
                text.append('\n')
                if (line.timeMs - lines[index - 1].timeMs > STANZA_GAP_MS) text.append('\n')
            }
            text.append(line.text)
        }
        return text.toString().trim()
    }
}

/**
 * La letra pegada en la descripción de un vídeo: el bloque más largo de líneas cortas que parecen versos (o lo que
 * va después de "Letra:" / "Lyrics:"), sin enlaces, redes, créditos ni "suscríbete".
 */
internal object DescriptionLyrics {

    private const val MIN_LINES = 8
    private const val MIN_LINES_WITH_MARKER = 4
    private const val MAX_LINE = 90

    private val marker = Regex(
        """^\W*(letra|lyrics?|paroles|testo|letras|songtext)\b.{0,30}$""",
        RegexOption.IGNORE_CASE
    )
    private val notLyrics = Regex(
        """(https?://|www\.|@\w|#\w|suscr[ií]b|subscribe|s[ií]gueme|s[ií]guenos|follow|instagram|tiktok|facebook|""" +
                """twitter|spotify|apple music|deezer|amazon music|soundcloud|youtube music|booking|contrataci|""" +
                """management|merch|tickets|boletos|gira |tour |℗|©|copyright|all rights|derechos reservados|""" +
                """video oficial|official video|official music|lyric video|v[ií]deo musical|director|producid|""" +
                """producer|prod\.|mezcla|mixed|mastered|masteriz|grabad|recorded|filmad|filmed|descarga|download|""" +
                """stream|escucha |listen |patreon|paypal|donaci|link|enlace|canal|channel)""",
        RegexOption.IGNORE_CASE
    )

    /** Créditos del estilo "Compositor: Fulano" (pocas palabras antes de los dos puntos). */
    private val credit = Regex("""^[\p{L} .&/'-]{1,30}:\s*\S.*$""")

    fun find(description: String): String? {
        if (description.isBlank()) return null
        val rows = description.replace("\r\n", "\n").split('\n').map { it.trim() }

        // después de "Letra:" o "Lyrics:"
        val markerIndex = rows.indexOfFirst { marker.matches(it) }
        if (markerIndex >= 0) {
            block(rows, markerIndex + 1)?.takeIf { it.count { l -> l.isNotBlank() } >= MIN_LINES_WITH_MARKER }
                ?.let { return it.joinToString("\n").trim() }
        }

        // si no, el bloque de versos más largo
        var best: List<String>? = null
        var i = 0
        while (i < rows.size) {
            if (isVerse(rows[i])) {
                val found = block(rows, i)
                if (found != null) {
                    if (best == null || verses(found) > verses(best)) best = found
                    i += found.size
                    continue
                }
            }
            i++
        }
        return best?.takeIf { verses(it) >= MIN_LINES }?.joinToString("\n")?.trim()
    }

    /** Versos seguidos desde [from], con una línea en blanco como mucho entre estrofas. */
    private fun block(rows: List<String>, from: Int): List<String>? {
        val out = ArrayList<String>()
        var i = from
        // se saltan las líneas en blanco del principio
        while (i < rows.size && rows[i].isBlank()) i++
        var blanks = 0
        while (i < rows.size) {
            val row = rows[i]
            if (row.isBlank()) {
                blanks++
                if (blanks > 1) break
                out.add("")
            } else if (isVerse(row)) {
                blanks = 0
                out.add(row)
            } else {
                break
            }
            i++
        }
        while (out.isNotEmpty() && out.last().isBlank()) out.removeAt(out.size - 1)
        return out.takeIf { it.isNotEmpty() }
    }

    private fun isVerse(row: String): Boolean {
        if (row.isBlank() || row.length > MAX_LINE) return false
        if (notLyrics.containsMatchIn(row)) return false
        if (credit.matches(row) && !row.trimEnd().endsWith(":")) return false
        return row.count { it.isLetter() } >= 2
    }

    private fun verses(lines: List<String>): Int = lines.count { it.isNotBlank() }
}
