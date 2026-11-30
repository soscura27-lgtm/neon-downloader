package com.deniscerri.ytdl.ui.lyrics

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import androidx.preference.PreferenceManager
import com.deniscerri.ytdl.util.extractors.LrcLibUtil
import org.json.JSONObject
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/** Canción de la que se busca la letra: lo que se sabe de lo que suena. */
data class LyricsTrack(
    /** Vídeo de YouTube (si se sabe). */
    val videoId: String?,
    /** Título tal cual llega (de la página o del reproductor). */
    val title: String,
    /** Canal o artista. */
    val artist: String,
    /** Duración en segundos (0 si no se sabe). */
    val durationSec: Int
) {
    /** Si cambia, es otra canción. */
    val key: String
        get() = videoId ?: (title.trim().lowercase(Locale.ROOT) + "|" + artist.trim().lowercase(Locale.ROOT))
}

/**
 * Busca la letra de una canción, en este orden:
 *  1. La que el usuario eligió a mano otra vez para esta misma canción.
 *  2. YouTube Music, por el vídeo: es la letra de esa canción exacta (de Musixmatch o LyricFind) y además da el
 *     nombre real de la canción y del artista, que sirven para el paso siguiente.
 *  3. LRCLIB (letras libres, casi siempre con tiempos), con esos nombres y la duración del vídeo.
 *  4. Si ninguna la tiene (covers, canciones poco conocidas...), la letra del propio vídeo: sus subtítulos, la
 *     descripción o los subtítulos automáticos de YouTube ([VideoLyrics]).
 *
 * La letra solo se marca como sincronizada si sus tiempos valen para este vídeo (misma duración o la canción
 * misma); si no, se enseña como texto. Lo encontrado se guarda unos minutos en memoria.
 *
 * Todo bloquea: llamar desde un hilo de fondo.
 */
object LyricsFinder {

    data class Line(val timeMs: Long, val text: String)

    enum class Source { YOUTUBE_MUSIC, LRCLIB, VIDEO_CAPTIONS, VIDEO_DESCRIPTION, VIDEO_AUTO_CAPTIONS }

    data class Lyrics(
        /** Canción y artista encontrados. */
        val title: String,
        val artist: String,
        /** Lo que se enseña: con tiempos (timeMs >= 0) si [synced]. */
        val lines: List<Line>,
        val synced: Boolean,
        /** Lo que se copia: la letra entera, con las estrofas separadas. */
        val text: String,
        val source: Source,
        /** "Fuente: Musixmatch", "Source: LyricFind"... (lo que dice YouTube Music). */
        val sourceNote: String = "",
        val lrclibId: Long = 0L
    )

    private const val PREF_CHOICES = "neon_lyrics_choices"
    private const val PREF_VIDEO_CHOICES = "neon_lyrics_video_choices"
    private const val MAX_CHOICES = 300
    private const val NOT_FOUND_TTL_MS = 10 * 60 * 1000L

    /** Tolerancia para dar por buenos los tiempos de una letra de LRCLIB (como su propia búsqueda). */
    private const val SYNC_TOLERANCE_SEC = 3

    /** Cuántas combinaciones de nombre y artista se prueban en LRCLIB. */
    private const val MAX_NAME_TRIES = 3

    private val found = LruCache<String, Lyrics>(40)
    private val missing = LruCache<String, Long>(40)

    /** Lo ya encontrado para esta canción (sin buscar). */
    fun cached(track: LyricsTrack): Lyrics? = found.get(track.key)

    /**
     * La letra de [track], o null si no hay. Lanza IOException si no se pudo llegar a ninguna fuente (sin conexión).
     * Con [force] se vuelve a buscar aunque ya se tenga (y se olvida lo elegido a mano).
     */
    suspend fun find(
        context: Context,
        track: LyricsTrack,
        force: Boolean = false,
        /** Se llama (desde el hilo de fondo) al pasar a sacar la letra del vídeo, que tarda más. */
        onVideoStep: (() -> Unit)? = null
    ): Lyrics? {
        val key = track.key
        if (force) {
            found.remove(key)
            missing.remove(key)
            forgetChoice(context, track)
        } else {
            found.get(key)?.let { return it }
            missing.get(key)?.let { if (SystemClock.elapsedRealtime() - it < NOT_FOUND_TTL_MS) return null }
        }
        val attempt = Attempt()
        val result = search(context, track, attempt, onVideoStep)
        if (result != null) {
            found.put(key, result)
            missing.remove(key)
            return result
        }
        if (!attempt.reached) throw attempt.error ?: IOException("sin conexión")
        missing.put(key, SystemClock.elapsedRealtime())
        return null
    }

    /** Búsqueda libre en LRCLIB (para "Buscar otra letra"). */
    fun searchLrclib(query: String): List<LrcLibUtil.Lyrics> = LrcLibUtil.search(query)

    /** El usuario eligió esta letra para esta canción: se usará siempre que vuelva a sonar. */
    fun choose(context: Context, track: LyricsTrack?, choice: LrcLibUtil.Lyrics, durationSec: Int): Lyrics {
        val lyrics = fromLrclib(choice, synced = choice.isSynced && timingFits(choice.durationSec, durationSec))
        if (track != null) {
            found.put(track.key, lyrics)
            missing.remove(track.key)
            removeKey(context, PREF_VIDEO_CHOICES, track.key)
            if (choice.id > 0) saveChoice(context, track, choice.id)
        }
        return lyrics
    }

    // ------------------------------------------------------------------------------------------
    // Búsqueda
    // ------------------------------------------------------------------------------------------

    /** Lleva la cuenta de si alguna fuente respondió (para distinguir "no hay letra" de "no hay conexión"). */
    private class Attempt {
        var reached = false
        var error: Exception? = null

        inline fun <T> ask(block: () -> T?): T? {
            return try {
                block().also { reached = true }
            } catch (e: Exception) {
                error = e
                null
            }
        }
    }

    private suspend fun search(
        context: Context,
        track: LyricsTrack,
        attempt: Attempt,
        onVideoStep: (() -> Unit)?
    ): Lyrics? {
        // 1. lo que se eligió a mano para esta canción: una letra de LRCLIB o la del propio vídeo
        savedVideoChoice(context, track)?.let { kind ->
            onVideoStep?.invoke()
            attempt.ask { videoLyrics(context, track) }?.firstOrNull { it.source == kind }?.let { return it }
        }
        savedChoice(context, track)?.let { id ->
            attempt.ask { LrcLibUtil.byId(id) }?.let { chosen ->
                return fromLrclib(chosen, synced = chosen.isSynced && timingFits(chosen.durationSec, track.durationSec))
            }
        }

        val locale = Locale.getDefault()
        val hl = locale.language.ifBlank { "es" }
        val gl = locale.country.ifBlank { "US" }

        // 2. YouTube Music por el vídeo (con tiempos solo si el vídeo es la canción misma)
        val info = track.videoId?.let { id -> attempt.ask { YoutubeMusicLyrics.info(id, hl, gl) } }
        val duration = info?.durationSec?.takeIf { it > 0 } ?: track.durationSec
        val youtube = info?.lyricsBrowseId?.let { id -> attempt.ask { YoutubeMusicLyrics.lyrics(id, hl, gl) } }
        if (info != null && youtube != null && youtube.timed && info.timingMatchesSong) {
            return fromYoutube(youtube, info, track, synced = true)
        }

        // 3. LRCLIB con los nombres reales (sincronizada si la duración coincide); solo si es esa canción de verdad
        val names = TitleParser.candidates(track, info)
        var lrclibPlain: LrcLibUtil.Lyrics? = null
        for ((title, artist) in names.take(MAX_NAME_TRIES)) {
            val result = attempt.ask { LrcLibUtil.find(title, artist, "", duration) } ?: continue
            if (!TitleParser.matches(result.trackName, result.artistName, title, artist)) continue
            if (result.isSynced && timingFits(result.durationSec, duration)) return fromLrclib(result, synced = true)
            if (lrclibPlain == null) lrclibPlain = result
        }

        // 4. la de YouTube Music (exacta para el vídeo). Sus tiempos son los de la canción: en un videoclip valen si la
        //    canción (según LRCLIB) dura lo mismo que el vídeo; si no, se enseña como texto. Si no, la de LRCLIB.
        if (info != null && youtube != null) {
            val songFits = youtube.timed && lrclibPlain != null && lrclibPlain.durationSec > 0 &&
                    timingFits(lrclibPlain.durationSec, duration)
            return fromYoutube(youtube, info, track, synced = songFits)
        }
        lrclibPlain?.let { return fromLrclib(it, synced = false) }

        // 5. búsqueda libre en LRCLIB, solo si el título y el artista coinciden
        for ((title, artist) in names.take(MAX_NAME_TRIES)) {
            val results = attempt.ask { LrcLibUtil.search("$artist $title".trim()) } ?: continue
            val best = TitleParser.bestMatch(results, title, artist, duration) ?: continue
            return fromLrclib(best, synced = best.isSynced && timingFits(best.durationSec, duration))
        }

        // 6. nadie la tiene: la letra del propio vídeo (subtítulos, descripción o subtítulos automáticos)
        if (track.videoId != null) {
            onVideoStep?.invoke()
            attempt.ask { videoLyrics(context, track) }?.firstOrNull()?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------------------------------
    // La letra del propio vídeo
    // ------------------------------------------------------------------------------------------

    /**
     * Todas las letras que se pueden sacar del vídeo que suena, de la más fiable a la menos (vacía si no trae
     * ninguna). Tarda unos segundos la primera vez. Lanza una excepción si no se pudo preguntar a YouTube.
     */
    suspend fun videoLyrics(context: Context, track: LyricsTrack): List<Lyrics> {
        val videoId = track.videoId ?: return emptyList()
        return VideoLyrics.extract(context, videoId).map { fromVideo(it, track) }
    }

    /** El usuario eligió la letra del vídeo para esta canción: se usará siempre que vuelva a sonar. */
    fun chooseVideo(context: Context, track: LyricsTrack, lyrics: Lyrics) {
        found.put(track.key, lyrics)
        missing.remove(track.key)
        saveVideoChoice(context, track, lyrics.source)
    }

    private fun fromVideo(option: VideoLyrics.Option, track: LyricsTrack): Lyrics {
        val (song, artist) = TitleParser.parse(track.title.ifBlank { option.title }, track.artist)
        return Lyrics(
            title = song,
            artist = artist,
            lines = option.lines,
            synced = option.timed,
            text = option.text,
            source = when (option.kind) {
                VideoLyrics.Kind.CAPTIONS -> Source.VIDEO_CAPTIONS
                VideoLyrics.Kind.DESCRIPTION -> Source.VIDEO_DESCRIPTION
                VideoLyrics.Kind.AUTO_CAPTIONS -> Source.VIDEO_AUTO_CAPTIONS
            }
        )
    }

    /** Los tiempos de una letra valen si dura lo mismo que lo que suena (o si no se sabe cuánto dura). */
    private fun timingFits(lyricsDurationSec: Int, playingDurationSec: Int): Boolean {
        if (playingDurationSec <= 0 || lyricsDurationSec <= 0) return true
        return abs(lyricsDurationSec - playingDurationSec) <= SYNC_TOLERANCE_SEC
    }

    private fun fromYoutube(
        found: YoutubeMusicLyrics.Found,
        info: YoutubeMusicLyrics.Info,
        track: LyricsTrack,
        synced: Boolean
    ): Lyrics {
        val lines = if (synced) found.lines else found.text.lines().map { Line(-1, it.trim()) }
        return Lyrics(
            title = info.title.ifBlank { TitleParser.parse(track.title, track.artist).first },
            artist = info.artists.joinToString(", ").ifBlank { TitleParser.parse(track.title, track.artist).second },
            lines = lines,
            synced = synced,
            text = found.text,
            source = Source.YOUTUBE_MUSIC,
            sourceNote = found.sourceNote
        )
    }

    private fun fromLrclib(lyrics: LrcLibUtil.Lyrics, synced: Boolean): Lyrics {
        val lines = if (synced) {
            lyrics.synced.map { Line(it.timeMs, it.text.trim()) }
        } else {
            lyrics.plain.replace("\r\n", "\n").trim().lines().map { Line(-1, it.trim()) }
        }
        return Lyrics(
            title = lyrics.trackName,
            artist = lyrics.artistName,
            lines = lines,
            synced = synced,
            text = lyrics.plain.replace("\r\n", "\n").trim(),
            source = Source.LRCLIB,
            lrclibId = lyrics.id
        )
    }

    // ------------------------------------------------------------------------------------------
    // Letras elegidas a mano
    // ------------------------------------------------------------------------------------------

    private fun choices(context: Context): JSONObject {
        val raw = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_CHOICES, null)
        return runCatching { JSONObject(raw ?: "{}") }.getOrDefault(JSONObject())
    }

    private fun savedChoice(context: Context, track: LyricsTrack): Long? =
        choices(context).optLong(track.key, 0L).takeIf { it > 0 }

    private fun saveChoice(context: Context, track: LyricsTrack, id: Long) {
        val all = choices(context)
        all.remove(track.key)
        all.put(track.key, id)
        // solo las últimas: las más viejas se olvidan
        while (all.length() > MAX_CHOICES) {
            val oldest = all.keys().next()
            all.remove(oldest)
        }
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(PREF_CHOICES, all.toString()).apply()
    }

    private fun forgetChoice(context: Context, track: LyricsTrack) {
        removeKey(context, PREF_CHOICES, track.key)
        removeKey(context, PREF_VIDEO_CHOICES, track.key)
    }

    private fun readMap(context: Context, pref: String): JSONObject {
        val raw = PreferenceManager.getDefaultSharedPreferences(context).getString(pref, null)
        return runCatching { JSONObject(raw ?: "{}") }.getOrDefault(JSONObject())
    }

    private fun removeKey(context: Context, pref: String, key: String) {
        val all = readMap(context, pref)
        if (!all.has(key)) return
        all.remove(key)
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(pref, all.toString()).apply()
    }

    private fun savedVideoChoice(context: Context, track: LyricsTrack): Source? {
        if (track.videoId == null) return null
        val name = readMap(context, PREF_VIDEO_CHOICES).optString(track.key)
        return Source.values().firstOrNull { it.name == name }
    }

    private fun saveVideoChoice(context: Context, track: LyricsTrack, source: Source) {
        val all = readMap(context, PREF_VIDEO_CHOICES)
        all.remove(track.key)
        all.put(track.key, source.name)
        while (all.length() > MAX_CHOICES) all.remove(all.keys().next())
        removeKey(context, PREF_CHOICES, track.key)
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(PREF_VIDEO_CHOICES, all.toString()).apply()
    }
}

/**
 * Del título de un vídeo de YouTube a canción y artista: "Bad Bunny - DtMF (Video Oficial)" con el canal
 * "Bad Bunny" -> ("DtMF", "Bad Bunny"); "DtMF" con el canal "Bad Bunny - Topic" -> ("DtMF", "Bad Bunny").
 */
internal object TitleParser {

    /** Paréntesis y corchetes que no son parte del nombre de la canción. */
    private val junkBrackets = Regex(
        """\s*[(\[【][^)\]】]*(official|oficial|video|vídeo|videoclip|audio|lyric|lyrics|letra|visuali[sz]er|""" +
                """\bhd\b|\bhq\b|\b4k\b|\bmv\b|m/v|remaster|explicit|expl[ií]cito|clean)[^)\]】]*[)\]】]""",
        RegexOption.IGNORE_CASE
    )
    private val trailingSections = Regex("""\s+(\||//|｜)\s+.*$""")
    private val dashSplit = Regex("""\s+[-–—~]\s+""")
    private val featuring = Regex("""\s*[(\[]?\s*\b(ft\.?|feat\.?|featuring)\s+[^)\]]*[)\]]?""", RegexOption.IGNORE_CASE)
    private val topicSuffix = Regex("""\s*-\s*(topic|tema)\s*$""", RegexOption.IGNORE_CASE)
    private val channelWords = Regex("""(\s*\b(official|oficial|music)|vevo)\s*$""", RegexOption.IGNORE_CASE)
    private val camelCase = Regex("""(?<=[a-zà-ÿ])(?=[A-ZÀ-Þ])""")

    /** (canción, artista) a partir del título y el canal. */
    fun parse(rawTitle: String, rawArtist: String): Pair<String, String> {
        val title = cleanTitle(rawTitle)
        val channel = cleanChannel(rawArtist)
        val parts = title.split(dashSplit, limit = 2)
        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            val left = parts[0].trim()
            val right = parts[1].trim()
            // lo normal es "Artista - Canción"; "Canción - Artista" solo si el canal es el de la derecha
            return if (channel.isNotBlank() && similar(right, channel) && !similar(left, channel)) {
                left to right
            } else {
                right to left
            }
        }
        return title to channel
    }

    /** Combinaciones de (canción, artista) para buscar en LRCLIB, de la más fiable a la menos. */
    fun candidates(track: LyricsTrack, info: YoutubeMusicLyrics.Info?): List<Pair<String, String>> {
        val out = LinkedHashMap<String, Pair<String, String>>()
        fun add(title: String, artist: String) {
            val t = title.trim()
            val a = artist.trim()
            if (t.isBlank()) return
            out.putIfAbsent(normalize(t) + "|" + normalize(a), t to a)
        }
        if (info != null && info.title.isNotBlank()) {
            val main = info.artists.firstOrNull().orEmpty()
            // tal cual ("Bohemian Rhapsody (Digital Remaster)") y sin lo que va entre paréntesis
            add(info.title, main)
            add(cleanTitle(info.title), main)
        }
        val (title, artist) = parse(track.title, track.artist)
        add(title, artist)
        val withoutFeat = featuring.replace(title, "").trim()
        if (withoutFeat != title) add(withoutFeat, artist)
        if (info != null && info.artists.size > 1) add(cleanTitle(info.title), info.artists.joinToString(", "))
        return out.values.toList()
    }

    /** De una búsqueda libre, el resultado que es de verdad esa canción (null si ninguno). */
    fun bestMatch(results: List<LrcLibUtil.Lyrics>, title: String, artist: String, durationSec: Int): LrcLibUtil.Lyrics? {
        val wantedTitle = comparableTitle(title)
        return results
            .filter { matches(it.trackName, it.artistName, title, artist) }
            .minWithOrNull(
                compareBy<LrcLibUtil.Lyrics>(
                    { comparableTitle(it.trackName) != wantedTitle },
                    { if (durationSec > 0 && it.durationSec > 0) abs(it.durationSec - durationSec) else 0 },
                    { !it.isSynced }
                )
            )
    }

    /**
     * ¿La letra encontrada ([trackName] de [artistName]) es de la canción buscada? El nombre tiene que coincidir (o
     * contener al otro) y algún artista tiene que estar en los dos; sin artista, el nombre tiene que ser el mismo.
     * Así un vídeo que no es una canción no se queda con la letra de otra que se llame parecido.
     */
    fun matches(trackName: String, artistName: String, title: String, artist: String): Boolean {
        val wanted = comparableTitle(title)
        val found = comparableTitle(trackName)
        if (wanted.isBlank() || found.isBlank()) return false
        val wantedArtists = artistParts(artist)
        if (wantedArtists.isEmpty()) return found == wanted
        val titleOk = found == wanted || found.contains(wanted) || wanted.contains(found)
        val foundArtist = normalize(artistName)
        val foundArtists = artistParts(artistName)
        val artistOk = wantedArtists.any { foundArtist.contains(it) } ||
                foundArtists.any { part -> wantedArtists.any { it.contains(part) } }
        return titleOk && artistOk
    }

    private val artistSplit = Regex(
        """\s*(?:,|&|/|\+|\bx\b|\by\b|\band\b|\bwith\b|\bcon\b|\bfeat\.?|\bft\.?|\bfeaturing\b)\s*""",
        RegexOption.IGNORE_CASE
    )

    /** "Peso Pluma, Natanael Cano" / "Wisin y Yandel" -> nombres sueltos, ya normalizados. */
    private fun artistParts(raw: String): List<String> =
        raw.split(artistSplit).map { normalize(it) }.filter { it.length >= 2 }

    /** El nombre de la canción sin paréntesis de "video oficial", "remaster", ni "feat. ...". */
    private fun comparableTitle(raw: String): String = normalize(featuring.replace(cleanTitle(raw), ""))

    fun cleanTitle(raw: String): String {
        var title = raw.trim()
        title = junkBrackets.replace(title, "")
        title = trailingSections.replace(title, "")
        return title.replace(Regex("\\s{2,}"), " ").trim()
    }

    fun cleanChannel(raw: String): String {
        var channel = topicSuffix.replace(raw.trim(), "")
        // "LuisFonsiVEVO" -> "LuisFonsi" -> "Luis Fonsi"
        repeat(2) { channel = channelWords.replace(channel, "") }
        if (!channel.contains(' ')) channel = channel.split(camelCase).joinToString(" ")
        return channel.trim()
    }

    /** Minúsculas, sin acentos ni signos: para comparar nombres. */
    fun normalize(text: String): String {
        val plain = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        return plain.replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    }

    private fun similar(a: String, b: String): Boolean {
        val x = normalize(a).replace(" ", "")
        val y = normalize(b).replace(" ", "")
        if (x.isBlank() || y.isBlank()) return false
        return x == y || x.contains(y) || y.contains(x)
    }
}
