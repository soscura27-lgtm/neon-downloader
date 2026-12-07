package com.deniscerri.ytdl.ui.lyrics

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import androidx.preference.PreferenceManager
import com.deniscerri.ytdl.util.extractors.LrcLibUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
 * Busca la letra de lo que suena.
 *
 * 1. Qué canción es. Además del título del vídeo, se pregunta a YouTube Music por el vídeo (nombre real de la canción
 *    y artistas, si es una canción oficial) y a la página del vídeo en YouTube, cuya sección "Música" dice qué canción
 *    reconoció YouTube por cómo suena (sirve para covers, vídeos con letra, directos o títulos cualquiera).
 * 2. Con esos nombres se pregunta a la vez a todas las fuentes:
 *     - YouTube Music: la letra del propio vídeo y la de la canción oficial buscada por su nombre (las de su app,
 *       de Musixmatch o LyricFind, casi siempre con tiempos);
 *     - LRCLIB (letras libres, casi siempre con tiempos);
 *     - NetEase Cloud Music (catálogo enorme, también latino, casi siempre con tiempos);
 *     - la descripción del vídeo (si el autor pegó la letra) y lyrics.ovh (solo texto).
 *    Gana la primera con tiempos que valgan para lo que suena, en ese orden de preferencia; si ninguna trae tiempos
 *    que valgan, la mejor sin tiempos. No se espera a las fuentes lentas si ya hay una mejor que ellas.
 * 3. Lo que el usuario elige a mano ("Buscar otra letra" o "Sacar la letra del vídeo") se recuerda para esa canción.
 *
 * Los subtítulos del vídeo ya no se buscan solos (casi nunca traen la letra y tardan): quedan en "Sacar la letra del
 * vídeo". Una letra solo se marca como sincronizada si sus tiempos valen para lo que suena (misma duración o la
 * canción misma); si no, se enseña como texto. Lo encontrado se guarda un rato en memoria.
 */
object LyricsFinder {

    data class Line(val timeMs: Long, val text: String)

    enum class Source {
        YOUTUBE_MUSIC, LRCLIB, NETEASE, LYRICS_OVH, VIDEO_CAPTIONS, VIDEO_DESCRIPTION, VIDEO_AUTO_CAPTIONS
    }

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
        val sourceNote: String = ""
    )

    /** Un resultado de "Buscar otra letra". */
    class SearchResult internal constructor(
        val source: Source,
        internal val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationSec: Int,
        /** Si ya se sabe si trae tiempos; null si no se sabe hasta abrirla. */
        val synced: Boolean?,
        /** Las primeras líneas, si ya se tienen. */
        val preview: String,
        internal val lrclib: LrcLibUtil.Lyrics? = null
    )

    private const val PREF_CHOICES = "neon_lyrics_choices"
    private const val PREF_VIDEO_CHOICES = "neon_lyrics_video_choices"
    private const val MAX_CHOICES = 300
    private const val NOT_FOUND_TTL_MS = 10 * 60 * 1000L

    /** Tolerancia para dar por buenos los tiempos de una letra (como la propia búsqueda de LRCLIB). */
    private const val SYNC_TOLERANCE_SEC = 3

    /** Cuánto se espera como mucho a saber qué canción es y, después, a las fuentes. */
    private const val IDENTIFY_TIMEOUT_MS = 10_000L
    private const val SOURCES_TIMEOUT_MS = 14_000L

    /** Cuántas búsquedas distintas se hacen en cada fuente (cada una con un nombre de canción distinto). */
    private const val MAX_QUERIES = 2

    /** Cuántas pistas de YouTube Music se abren como mucho buscando una letra con tiempos que valgan. */
    private const val MAX_YTM_TRACKS = 3

    /** Resultados de cada fuente en "Buscar otra letra". */
    private const val PER_SOURCE = 8

    /** Preferencia entre fuentes (menos es mejor), con y sin tiempos. */
    private const val RANK_YTM_VIDEO = 0
    private const val RANK_YTM_SEARCH = 1
    private const val RANK_LRCLIB = 2
    private const val RANK_NETEASE = 3
    private const val RANK_DESCRIPTION = 4
    private const val RANK_OVH = 5

    private val found = LruCache<String, Lyrics>(40)
    private val missing = LruCache<String, Long>(40)

    /**
     * Las peticiones a las fuentes van aparte de quien espera la letra: si ya no hace falta su respuesta (llegó otra
     * mejor o se cerró la pantalla), terminan solas sin hacer esperar a nadie (cada una tiene su tiempo máximo).
     */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
        /** Se llama (desde un hilo de fondo) al pasar a sacar la letra del vídeo, que tarda más. */
        onVideoStep: (() -> Unit)? = null
    ): Lyrics? = withContext(Dispatchers.IO) {
        val key = track.key
        if (force) {
            found.remove(key)
            missing.remove(key)
            forgetChoice(context, track)
        } else {
            found.get(key)?.let { return@withContext it }
            missing.get(key)?.let { if (SystemClock.elapsedRealtime() - it < NOT_FOUND_TTL_MS) return@withContext null }
        }
        val attempt = Attempt()
        val result = search(context, track, attempt, onVideoStep)
        if (result != null) {
            found.put(key, result)
            missing.remove(key)
            return@withContext result
        }
        // se preguntó y ninguna fuente contestó: sin conexión (no se recuerda como "no tiene letra")
        if (attempt.asked && !attempt.reached) throw attempt.error ?: IOException("sin conexión")
        missing.put(key, SystemClock.elapsedRealtime())
        null
    }

    // ------------------------------------------------------------------------------------------
    // Búsqueda automática
    // ------------------------------------------------------------------------------------------

    /** Lleva la cuenta de si alguna fuente respondió (para distinguir "no hay letra" de "no hay conexión"). */
    private class Attempt {
        @Volatile
        var asked = false

        @Volatile
        var reached = false

        @Volatile
        var error: Exception? = null

        inline fun <T> ask(block: () -> T?): T? {
            asked = true
            return try {
                block().also { reached = true }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e
                null
            }
        }
    }

    /** Lo que se sabe de la canción para buscarla en las fuentes. */
    private class Clues(
        val track: LyricsTrack,
        /** Duración de lo que suena (0 si no se sabe). */
        val durationSec: Int,
        /** Nombres posibles (canción, artista), del más fiable al menos. */
        val names: List<Pair<String, String>>,
        /** No se sabe qué canción es (YouTube no la reconoció y no es una canción oficial): solo queda el título. */
        val weak: Boolean,
        val hl: String,
        val gl: String
    ) {
        /** Sin saber qué canción es: la parte del título que la nombra ("Mon Laferte Tu Falta de Querer"). */
        val head: String = if (weak) TitleParser.head(track.title) else ""

        /**
         * Es un cover, un directo, un acústico... que YouTube no reconoció: la letra es la de la canción original, pero
         * no se canta a los mismos tiempos (aunque dure casi lo mismo), así que se enseña sin tiempos.
         */
        val performance: Boolean = weak && TitleParser.isPerformance(track.title)

        /**
         * Búsquedas distintas ("artista canción"), sin repetir las que solo cambian de orden; sin saber qué canción es,
         * la última es [head].
         */
        val queries: List<String> by lazy {
            val seen = HashSet<String>()
            fun key(text: String) = TitleParser.normalize(text).split(' ').filter { it.isNotBlank() }.sorted().joinToString(" ")
            val byName = names.mapNotNull { (title, artist) ->
                "$artist $title".trim().takeIf { seen.add(key("$title $artist")) }
            }
            val extra = head.takeIf { it.isNotBlank() && seen.add(key(it)) }
            if (extra == null) byName.take(MAX_QUERIES) else byName.take(MAX_QUERIES - 1) + extra
        }

        /**
         * ¿Es esta canción? Coincide con alguno de los nombres o, si no se sabe qué canción es, su nombre y alguno de
         * sus artistas están en el título del vídeo ("Mon Laferte Tu Falta de Querer EN VIVO" -> "Tu Falta De Querer"
         * de Mon Laferte).
         */
        fun accepts(trackName: String, artistName: String): Boolean =
            TitleParser.matchesAny(trackName, artistName, names) ||
                    (weak && TitleParser.containedIn(trackName, artistName, track.title))
    }

    private suspend fun search(
        context: Context,
        track: LyricsTrack,
        attempt: Attempt,
        onVideoStep: (() -> Unit)?
    ): Lyrics? {
        val (hl, gl) = language()

        // 1. lo que se eligió a mano para esta canción: la letra del propio vídeo o una letra concreta
        savedVideoChoice(context, track)?.let { kind ->
            onVideoStep?.invoke()
            attempt.ask { videoLyrics(context, track) }?.firstOrNull { it.source == kind }?.let { return it }
        }
        savedChoice(context, track)?.let { choice ->
            attempt.ask { open(choice, track.durationSec, hl, gl) }?.let { return it }
        }

        // 2. qué canción es: YouTube Music y la página del vídeo, a la vez
        val videoId = track.videoId
        val infoTask = videoId?.let { id -> detached(attempt) { YoutubeMusicLyrics.info(id, hl, gl) } }
        val pageTask = videoId?.let { id -> detached(attempt) { YoutubeVideoInfo.get(id, hl, gl) } }
        val identifyUntil = SystemClock.elapsedRealtime() + IDENTIFY_TIMEOUT_MS
        val info = infoTask?.awaitUntil(identifyUntil)

        // la letra de YouTube Music del propio vídeo; si es la canción misma, trae tiempos y no hay nada mejor
        val browseId = info?.lyricsBrowseId
        val ownLyrics = if (info != null && browseId != null) {
            detached(attempt) {
                YoutubeMusicLyrics.lyrics(browseId, hl, gl)?.let { youtube ->
                    fromYoutube(youtube, info, track, synced = youtube.timed && info.timingMatchesSong)
                }
            }
        } else {
            null
        }
        if (ownLyrics != null && info?.timingMatchesSong == true) {
            ownLyrics.awaitUntil(SystemClock.elapsedRealtime() + SOURCES_TIMEOUT_MS)
                ?.takeIf { it.synced }
                ?.let { return it }
        }

        val page = pageTask?.awaitUntil(identifyUntil)
        val duration = info?.durationSec?.takeIf { it > 0 } ?: track.durationSec
        val weak = recognized(page).isEmpty() && info?.isSong != true
        val clues = Clues(track, duration, TitleParser.candidates(track, info, page), weak, hl, gl)

        // 3. todas las fuentes a la vez (la descripción ya llegó con la página)
        val initial = HashMap<Int, Lyrics>()
        page?.description?.let { DescriptionLyrics.find(it) }?.let { text ->
            initial[RANK_DESCRIPTION] = fromDescription(text, track, clues)
        }
        val tasks = LinkedHashMap<Int, suspend () -> Lyrics?>()
        if (ownLyrics != null) tasks[RANK_YTM_VIDEO] = { ownLyrics.await() }
        if (clues.queries.isNotEmpty()) {
            tasks[RANK_YTM_SEARCH] = { attempt.ask { youtubeMusicSearch(clues, page) } }
            tasks[RANK_LRCLIB] = { attempt.ask { lrclib(clues) } }
            tasks[RANK_NETEASE] = { attempt.ask { netEase(clues) } }
        }
        if (clues.names.isNotEmpty()) tasks[RANK_OVH] = { attempt.ask { lyricsOvh(clues) } }
        if (clues.performance) {
            // ninguna trae tiempos que valgan: gana la fuente preferida sin esperar a las demás
            val withoutTimes = tasks.mapValues { (_, task) -> untimed(task) }
            return best(race(withoutTimes, plainOnly = withoutTimes.keys, initial = initial))
        }
        return best(race(tasks, plainOnly = setOf(RANK_OVH), initial = initial))
    }

    private fun untimed(task: suspend () -> Lyrics?): suspend () -> Lyrics? = { task()?.let { withoutTiming(it) } }

    /**
     * Lanza todas las [tasks] a la vez y devuelve lo que encontraron (más [initial]). Deja de esperar en cuanto
     * ninguna de las que faltan puede mejorar lo que ya hay (las de [plainOnly] nunca traen tiempos), o cuando se
     * acaba el tiempo.
     */
    private suspend fun race(
        tasks: Map<Int, suspend () -> Lyrics?>,
        plainOnly: Set<Int>,
        initial: Map<Int, Lyrics>
    ): Map<Int, Lyrics> {
        val out = HashMap(initial)
        if (tasks.isEmpty()) return out
        val channel = Channel<Pair<Int, Lyrics?>>(Channel.UNLIMITED)
        tasks.forEach { (rank, task) ->
            background.launch {
                val value = try {
                    task()
                } catch (e: Exception) {
                    null
                }
                channel.trySend(rank to value)
            }
        }
        val pending = tasks.keys.toMutableSet()
        withTimeoutOrNull(SOURCES_TIMEOUT_MS) {
            while (pending.any { canImprove(it, canSync = it !in plainOnly, results = out) }) {
                val (rank, value) = channel.receive()
                pending.remove(rank)
                if (value != null) out[rank] = value
            }
        }
        channel.close()
        return out
    }

    /** ¿Una fuente que aún no contestó puede ganar a la mejor de [results]? */
    private fun canImprove(rank: Int, canSync: Boolean, results: Map<Int, Lyrics>): Boolean {
        val bestRank = bestRank(results) ?: return true
        return if (results.getValue(bestRank).synced) canSync && rank < bestRank else canSync || rank < bestRank
    }

    /** La primera con tiempos (por preferencia de fuente); si no hay, la primera sin tiempos. */
    private fun bestRank(results: Map<Int, Lyrics>): Int? {
        val ranks = results.keys.sorted()
        return ranks.firstOrNull { results[it]?.synced == true } ?: ranks.firstOrNull()
    }

    private fun best(results: Map<Int, Lyrics>): Lyrics? = bestRank(results)?.let { results[it] }

    private fun <T> detached(attempt: Attempt, block: () -> T?): Deferred<T?> =
        background.async { attempt.ask(block) }

    /** Espera a [this] como mucho hasta [until] (reloj de [SystemClock.elapsedRealtime]); null si no llegó. */
    private suspend fun <T> Deferred<T?>.awaitUntil(until: Long): T? =
        withTimeoutOrNull((until - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) { await() }

    private fun language(): Pair<String, String> {
        val locale = Locale.getDefault()
        return locale.language.ifBlank { "es" } to locale.country.ifBlank { "US" }
    }

    // ------------------------------------------------------------------------------------------
    // Cada fuente
    // ------------------------------------------------------------------------------------------

    /**
     * YouTube Music, buscando la canción oficial por su nombre (o yendo directo a la pista que dio la sección "Música"
     * del vídeo). Vale aunque lo que suena sea un vídeo con letra o un cover: la letra es la de la canción.
     */
    private fun youtubeMusicSearch(clues: Clues, page: YoutubeVideoInfo.Info?): Lyrics? {
        val tried = HashSet<String>()
        clues.track.videoId?.let { tried.add(it) }
        var plain: Lyrics? = null
        var opened = 0

        /**
         * La letra de la pista si trae tiempos que valen (o si es un cover o un directo, que no los usa); si solo trae
         * texto, se guarda por si no hay nada mejor.
         */
        fun tryTrack(videoId: String): Lyrics? {
            if (opened >= MAX_YTM_TRACKS || !tried.add(videoId)) return null
            opened++
            val lyrics = youtubeMusicSong(videoId, clues) ?: return null
            if (lyrics.synced || clues.performance) return lyrics
            if (plain == null) plain = lyrics
            return null
        }

        // la pista que YouTube reconoció en el vídeo
        recognized(page).mapNotNull { it.musicVideoId }.forEach { id -> tryTrack(id)?.let { return it } }

        for (query in clues.queries) {
            if (opened >= MAX_YTM_TRACKS) break
            val found = YoutubeMusicLyrics.searchSongs(query, clues.hl, clues.gl).filter { it.videoId !in tried }
            var songs = found
                .filter { clues.accepts(it.title, it.artists.joinToString(", ")) }
                .sortedWith(
                    compareBy(
                        { !TitleParser.sameTitle(it.title, clues.names) },
                        { durationGap(it.durationSec, clues.durationSec) }
                    )
                )
            // un cover o un directo sin el artista original en el título: la canción es la primera que YouTube Music
            // da con ese mismo nombre (la más escuchada)
            if (songs.isEmpty() && clues.performance && query == clues.head) {
                songs = listOfNotNull(found.firstOrNull { TitleParser.sameName(it.title, clues.head) })
            }
            for (song in songs.take(2)) tryTrack(song.videoId)?.let { return it }
        }
        return plain
    }

    /** La letra de una pista de YouTube Music, con tiempos solo si dura lo mismo que lo que suena. */
    private fun youtubeMusicSong(videoId: String, clues: Clues): Lyrics? {
        val info = YoutubeMusicLyrics.info(videoId, clues.hl, clues.gl) ?: return null
        val browseId = info.lyricsBrowseId ?: return null
        val youtube = YoutubeMusicLyrics.lyrics(browseId, clues.hl, clues.gl) ?: return null
        val fits = youtube.timed && timingFits(info.durationSec, clues.durationSec)
        return fromYoutube(youtube, info, clues.track, synced = fits)
    }

    /**
     * LRCLIB: primero la letra registrada exactamente con ese nombre y duración; si no, su búsqueda, quedándose con la
     * que de verdad es esa canción (con tiempos que valgan, si hay).
     */
    private fun lrclib(clues: Clues): Lyrics? {
        var plain: Lyrics? = null
        clues.names.firstOrNull()?.let { (title, artist) ->
            LrcLibUtil.exact(title, artist, "", clues.durationSec)
                ?.takeIf { clues.accepts(it.trackName, it.artistName) }
                ?.let { exact ->
                    // LRCLIB ya comprobó la duración: sus tiempos valen
                    if (exact.isSynced) return fromLrclib(exact, synced = true)
                    plain = fromLrclib(exact, synced = false)
                }
        }
        val order = { list: List<LrcLibUtil.Lyrics> ->
            list.sortedWith(
                compareBy(
                    { !TitleParser.sameTitle(it.trackName, clues.names) },
                    { durationGap(it.durationSec, clues.durationSec) }
                )
            )
        }
        for (query in clues.queries) {
            if (clues.performance) plain?.let { return it }
            val results = LrcLibUtil.search(query).filter { clues.accepts(it.trackName, it.artistName) }
            order(results.filter { it.isSynced && timingFits(it.durationSec, clues.durationSec) })
                .firstOrNull()
                ?.let { return fromLrclib(it, synced = true) }
            if (plain == null) order(results).firstOrNull()?.let { plain = fromLrclib(it, synced = false) }
        }
        return plain
    }

    /** NetEase: la canción que coincide (la de duración más parecida) y su letra. */
    private fun netEase(clues: Clues): Lyrics? {
        val tried = HashSet<Long>()
        var plain: Lyrics? = null
        for (query in clues.queries) {
            val songs = NetEaseLyrics.search(query)
                .filter { it.id !in tried && clues.accepts(it.title, it.artists.joinToString(", ")) }
                .sortedWith(
                    compareBy(
                        { !TitleParser.sameTitle(it.title, clues.names) },
                        { durationGap(it.durationSec, clues.durationSec) }
                    )
                )
            for (song in songs.take(2)) {
                tried.add(song.id)
                val lyrics = NetEaseLyrics.lyrics(song.id) ?: continue
                val result = fromNetEase(lyrics, song, synced = lyrics.timed && timingFits(song.durationSec, clues.durationSec))
                if (result.synced || clues.performance) return result
                if (plain == null) plain = result
            }
        }
        return plain
    }

    /** lyrics.ovh: solo texto, con el nombre exacto. */
    private fun lyricsOvh(clues: Clues): Lyrics? {
        for ((title, artist) in clues.names.take(MAX_QUERIES)) {
            val text = LyricsOvh.lyrics(title, artist) ?: continue
            return plainLyrics(title, artist, text, Source.LYRICS_OVH)
        }
        return null
    }

    /** Las canciones que YouTube reconoció en el vídeo; si son muchas es una recopilación y no se sabe cuál suena. */
    private fun recognized(page: YoutubeVideoInfo.Info?): List<YoutubeVideoInfo.Song> =
        page?.songs?.takeIf { it.size <= TitleParser.MAX_RECOGNIZED }.orEmpty()

    // ------------------------------------------------------------------------------------------
    // Buscar otra letra a mano
    // ------------------------------------------------------------------------------------------

    /**
     * Busca [query] en YouTube Music, LRCLIB y NetEase a la vez. Los resultados se alternan (el 1.º de cada fuente, el
     * 2.º de cada una...). Lanza IOException si ninguna fuente respondió.
     */
    suspend fun searchEverywhere(query: String): List<SearchResult> {
        val (hl, gl) = language()
        val attempt = Attempt()
        val tasks = listOf(
            detached(attempt) {
                YoutubeMusicLyrics.searchSongs(query, hl, gl).take(PER_SOURCE).map {
                    SearchResult(
                        Source.YOUTUBE_MUSIC, it.videoId, it.title, it.artists.joinToString(", "), it.album,
                        it.durationSec, synced = null, preview = ""
                    )
                }
            },
            detached(attempt) {
                LrcLibUtil.search(query).take(PER_SOURCE).map {
                    val preview = (if (it.isSynced) it.synced.map { line -> line.text } else it.plain.lines())
                        .filter { line -> line.isNotBlank() }
                        .take(2)
                        .joinToString("\n")
                    SearchResult(
                        Source.LRCLIB, it.id.toString(), it.trackName, it.artistName, it.albumName, it.durationSec,
                        synced = it.isSynced, preview = preview, lrclib = it
                    )
                }
            },
            detached(attempt) {
                NetEaseLyrics.search(query).take(PER_SOURCE).map {
                    SearchResult(
                        Source.NETEASE, it.id.toString(), it.title, it.artists.joinToString(", "), it.album,
                        it.durationSec, synced = null, preview = ""
                    )
                }
            }
        )
        val until = SystemClock.elapsedRealtime() + SOURCES_TIMEOUT_MS
        val lists = tasks.map { it.awaitUntil(until).orEmpty() }
        if (lists.all { it.isEmpty() } && !attempt.reached) throw attempt.error ?: IOException("sin conexión")
        val out = ArrayList<SearchResult>()
        val longest = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until longest) lists.forEach { list -> list.getOrNull(i)?.let { out.add(it) } }
        return out
    }

    /**
     * Abre un resultado de "Buscar otra letra" (la trae si aún no se tiene) y, si suena algo, lo recuerda para esa
     * canción. null si esa no trae letra. Bloquea: llamar desde un hilo de fondo. Lanza IOException sin conexión.
     */
    fun choose(context: Context, track: LyricsTrack?, result: SearchResult): Lyrics? {
        val (hl, gl) = language()
        val playing = track?.durationSec ?: 0
        val choice = Choice(result.source, result.id, result.durationSec, result.title, result.artist)
        val lyrics = result.lrclib?.let { fromLrclib(it, synced = it.isSynced && timingFits(it.durationSec, playing)) }
            ?: open(choice, playing, hl, gl)
            ?: return null
        if (track != null) {
            found.put(track.key, lyrics)
            missing.remove(track.key)
            removeKey(context, PREF_VIDEO_CHOICES, track.key)
            saveChoice(context, track, choice)
        }
        return lyrics
    }

    /** Una letra concreta de una fuente, para recordarla: la fuente, su id y lo necesario para volver a traerla. */
    private class Choice(val source: Source, val id: String, val durationSec: Int, val title: String, val artist: String) {
        fun toJson(): JSONObject = JSONObject()
            .put("s", source.name)
            .put("id", id)
            .put("d", durationSec)
            .put("t", title)
            .put("a", artist)

        companion object {
            /** Antes solo se guardaba el número de la letra de LRCLIB: se sigue entendiendo. */
            fun parse(value: Any?): Choice? = when (value) {
                is Number -> fromLrclibId(value.toLong())
                is JSONObject -> fromJson(value)
                is String -> value.toLongOrNull()?.let { fromLrclibId(it) }
                    ?: runCatching { JSONObject(value) }.getOrNull()?.let { fromJson(it) }
                else -> null
            }

            private fun fromLrclibId(id: Long): Choice? =
                id.takeIf { it > 0 }?.let { Choice(Source.LRCLIB, it.toString(), 0, "", "") }

            private fun fromJson(json: JSONObject): Choice? {
                val source = Source.values().firstOrNull { it.name == json.optString("s") } ?: return null
                val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
                return Choice(source, id, json.optInt("d"), json.optString("t"), json.optString("a"))
            }
        }
    }

    /** Trae la letra de una elección; tiempos solo si valen para lo que suena ([playingSec]). Bloquea. */
    private fun open(choice: Choice, playingSec: Int, hl: String, gl: String): Lyrics? = when (choice.source) {
        Source.LRCLIB -> choice.id.toLongOrNull()?.let { LrcLibUtil.byId(it) }?.let {
            fromLrclib(it, synced = it.isSynced && timingFits(it.durationSec, playingSec))
        }
        Source.YOUTUBE_MUSIC -> YoutubeMusicLyrics.info(choice.id, hl, gl)?.let { info ->
            info.lyricsBrowseId?.let { YoutubeMusicLyrics.lyrics(it, hl, gl) }?.let { youtube ->
                val track = LyricsTrack(choice.id, choice.title, choice.artist, playingSec)
                fromYoutube(youtube, info, track, synced = youtube.timed && timingFits(info.durationSec, playingSec))
            }
        }
        Source.NETEASE -> choice.id.toLongOrNull()?.let { id ->
            NetEaseLyrics.lyrics(id)?.let { lyrics ->
                val song = NetEaseLyrics.Song(id, choice.title, listOf(choice.artist), "", choice.durationSec)
                fromNetEase(lyrics, song, synced = lyrics.timed && timingFits(choice.durationSec, playingSec))
            }
        }
        Source.LYRICS_OVH -> LyricsOvh.lyrics(choice.title, choice.artist)?.let { text ->
            plainLyrics(choice.title, choice.artist, text, Source.LYRICS_OVH)
        }
        else -> null
    }

    // ------------------------------------------------------------------------------------------
    // La letra del propio vídeo
    // ------------------------------------------------------------------------------------------

    /**
     * Todas las letras que se pueden sacar del vídeo que suena (subtítulos, descripción, subtítulos automáticos), de
     * la más fiable a la menos (vacía si no trae ninguna). Tarda unos segundos la primera vez. Lanza una excepción si
     * no se pudo preguntar a YouTube.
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

    private fun fromDescription(text: String, track: LyricsTrack, clues: Clues): Lyrics {
        val (song, artist) = clues.names.firstOrNull() ?: TitleParser.parse(track.title, track.artist)
        return plainLyrics(song, artist, text, Source.VIDEO_DESCRIPTION)
    }

    // ------------------------------------------------------------------------------------------
    // De cada fuente a una letra
    // ------------------------------------------------------------------------------------------

    /** Los tiempos de una letra valen si dura lo mismo que lo que suena (o si no se sabe cuánto dura). */
    private fun timingFits(lyricsDurationSec: Int, playingDurationSec: Int): Boolean {
        if (playingDurationSec <= 0 || lyricsDurationSec <= 0) return true
        return abs(lyricsDurationSec - playingDurationSec) <= SYNC_TOLERANCE_SEC
    }

    /** La misma letra, sin tiempos. */
    private fun withoutTiming(lyrics: Lyrics): Lyrics {
        if (!lyrics.synced) return lyrics
        val text = lyrics.text.ifBlank { lyrics.lines.joinToString("\n") { it.text } }
        return lyrics.copy(lines = text.lines().map { Line(-1, it.trim()) }, synced = false, text = text)
    }

    private fun durationGap(a: Int, b: Int): Int = if (a > 0 && b > 0) abs(a - b) else Int.MAX_VALUE / 2

    private fun plainLyrics(title: String, artist: String, text: String, source: Source) = Lyrics(
        title = title,
        artist = artist,
        lines = text.lines().map { Line(-1, it.trim()) },
        synced = false,
        text = text,
        source = source
    )

    private fun fromYoutube(
        youtube: YoutubeMusicLyrics.Found,
        info: YoutubeMusicLyrics.Info,
        track: LyricsTrack,
        synced: Boolean
    ): Lyrics {
        val lines = if (synced) youtube.lines else youtube.text.lines().map { Line(-1, it.trim()) }
        val parsed = TitleParser.parse(track.title, track.artist)
        val isSong = info.isSong || info.videoType.isBlank()
        return Lyrics(
            title = info.title.takeIf { isSong && it.isNotBlank() } ?: parsed.first,
            artist = info.artists.joinToString(", ").takeIf { isSong && it.isNotBlank() } ?: parsed.second,
            lines = lines,
            synced = synced,
            text = youtube.text,
            source = Source.YOUTUBE_MUSIC,
            sourceNote = youtube.sourceNote
        )
    }

    private fun fromLrclib(lyrics: LrcLibUtil.Lyrics, synced: Boolean): Lyrics {
        val text = lyrics.plain.replace("\r\n", "\n").trim()
        val lines = if (synced) {
            lyrics.synced.map { Line(it.timeMs, it.text.trim()) }
        } else {
            text.lines().map { Line(-1, it.trim()) }
        }
        return Lyrics(
            title = lyrics.trackName,
            artist = lyrics.artistName,
            lines = lines,
            synced = synced,
            text = text,
            source = Source.LRCLIB
        )
    }

    private fun fromNetEase(lyrics: NetEaseLyrics.Found, song: NetEaseLyrics.Song, synced: Boolean): Lyrics {
        val lines = if (synced) lyrics.lines else lyrics.text.lines().map { Line(-1, it.trim()) }
        return Lyrics(
            title = song.title,
            artist = song.artists.joinToString(", "),
            lines = lines,
            synced = synced,
            text = lyrics.text,
            source = Source.NETEASE
        )
    }

    // ------------------------------------------------------------------------------------------
    // Letras elegidas a mano
    // ------------------------------------------------------------------------------------------

    private fun readMap(context: Context, pref: String): JSONObject {
        val raw = PreferenceManager.getDefaultSharedPreferences(context).getString(pref, null)
        return runCatching { JSONObject(raw ?: "{}") }.getOrDefault(JSONObject())
    }

    private fun writeMap(context: Context, pref: String, map: JSONObject) {
        // solo las últimas: las más viejas se olvidan
        while (map.length() > MAX_CHOICES) map.remove(map.keys().next())
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(pref, map.toString()).apply()
    }

    private fun savedChoice(context: Context, track: LyricsTrack): Choice? =
        Choice.parse(readMap(context, PREF_CHOICES).opt(track.key))

    private fun saveChoice(context: Context, track: LyricsTrack, choice: Choice) {
        val all = readMap(context, PREF_CHOICES)
        all.remove(track.key)
        all.put(track.key, choice.toJson())
        writeMap(context, PREF_CHOICES, all)
    }

    private fun forgetChoice(context: Context, track: LyricsTrack) {
        removeKey(context, PREF_CHOICES, track.key)
        removeKey(context, PREF_VIDEO_CHOICES, track.key)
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
        removeKey(context, PREF_CHOICES, track.key)
        writeMap(context, PREF_VIDEO_CHOICES, all)
    }
}

/**
 * Del título de un vídeo de YouTube a canción y artista: "Bad Bunny - DtMF (Video Oficial)" con el canal
 * "Bad Bunny" -> ("DtMF", "Bad Bunny"); "DtMF" con el canal "Bad Bunny - Topic" -> ("DtMF", "Bad Bunny").
 */
internal object TitleParser {

    /** Más canciones reconocidas que esto en un vídeo: es una recopilación y no se sabe cuál suena. */
    const val MAX_RECOGNIZED = 2

    /** Paréntesis y corchetes que no son parte del nombre de la canción. */
    private val junkBrackets = Regex(
        """\s*[(\[【][^)\]】]*(official|oficial|video|vídeo|videoclip|audio|lyric|lyrics|letra|visuali[sz]er|""" +
                """\bhd\b|\bhq\b|\b4k\b|\bmv\b|m/v|remaster|explicit|expl[ií]cito|clean|subtitulad|sub español|""" +
                """traduc|translat|karaoke)[^)\]】]*[)\]】]""",
        RegexOption.IGNORE_CASE
    )

    /** Cualquier paréntesis o corchete (para la versión más limpia del nombre). */
    private val anyBrackets = Regex("""\s*[(\[【][^)\]】]*[)\]】]""")
    private val trailingSections = Regex("""\s+(\||//|｜)\s+.*$""")
    private val pipeSplit = Regex("""\s*(\||//|｜)\s*""")
    private val dashSplit = Regex("""\s+[-–—‒―−~]\s+""")
    private val quoted = Regex("""^(.*?)\s*["“”«]([^"“”«»]{1,80})["“”»]\s*(.*)$""")
    private val hashtags = Regex("""(^|\s)#\S+""")
    private val symbols = Regex("""[\p{So}\p{Cs}‍️]+""")
    private val featuring = Regex("""\s*[(\[]?\s*\b(ft\.?|feat\.?|featuring)\s+[^)\]]*[)\]]?""", RegexOption.IGNORE_CASE)
    private val topicSuffix = Regex("""\s*-\s*(topic|tema)\s*$""", RegexOption.IGNORE_CASE)
    private val channelWords = Regex("""(\s*\b(official|oficial|music)|vevo)\s*$""", RegexOption.IGNORE_CASE)
    private val camelCase = Regex("""(?<=[a-zà-ÿ])(?=[A-ZÀ-Þ])""")
    private val edgePunctuation = Regex("""^[\s\-–—:|,.]+|[\s\-–—:|,.]+$""")
    private val spaces = Regex("""\s{2,}""")

    /** Dónde empieza lo que sobra en un título sin separadores: "EN VIVO", "Cover", "Lyrics", un año... */
    private val noise = Regex(
        """\b(en vivo|live|covers?|karaoke|ac[uú]stic[oa]|acoustic|unplugged|lyrics?|letras?|official|oficial|""" +
                """video|vídeo|videoclip|audio|hd|4k|sesi[oó]n|session|concierto|concert|tour|gira|(19|20)\d{2})\b""",
        RegexOption.IGNORE_CASE
    )

    /** Un cover, un directo, un acústico...: lo que suena es otra versión de una canción. */
    private val performanceWords = Regex(
        """\b(covers?|karaoke|en vivo|live|ac[uú]stic[oa]|acoustic|unplugged|versi[oó]n|tributo|tribute)\b""",
        RegexOption.IGNORE_CASE
    )

    /** Palabras de los trozos de título que no son ni la canción ni el artista ("| Lyrics", "- Video Oficial"). */
    private val junkWords = setOf(
        "official", "oficial", "video", "videoclip", "clip", "audio", "lyric", "lyrics", "letra", "letras", "con",
        "with", "visualizer", "visualiser", "hd", "hq", "4k", "mv", "music", "musical", "sub", "subs", "subtitulado",
        "subtitulada", "subtitulos", "espanol", "english", "ingles", "traducida", "traducido", "traduccion",
        "translation", "translated", "karaoke", "en", "vivo", "live", "remaster", "remastered", "explicit", "clean",
        "version", "full", "y", "and", "the", "de", "la", "el", "new", "nuevo", "nueva", "estreno", "premiere"
    )

    /** (canción, artista) a partir del título y el canal: la lectura más probable. */
    fun parse(rawTitle: String, rawArtist: String): Pair<String, String> = readings(rawTitle, rawArtist).first()

    /**
     * Las lecturas posibles del título, de la más probable a la menos (nunca vacía). Con "A - B" lo normal es
     * "Artista - Canción", pero también se da la vuelta ("Canción - Artista"): la fuente dirá cuál existe.
     */
    private fun readings(rawTitle: String, rawArtist: String): List<Pair<String, String>> {
        val channel = cleanChannel(rawArtist)
        val title = cleanTitle(rawTitle, keepSections = true)
        // "A | B | Lyrics": los trozos entre barras, sin los que no son nombres
        val sections = title.split(pipeSplit).map { it.trim() }.filter { it.isNotBlank() && !isJunk(it) }
        val main = sections.firstOrNull { dashSplit.containsMatchIn(it) } ?: sections.firstOrNull() ?: title

        val dashed = main.split(dashSplit).map { it.trim() }.filter { it.isNotBlank() && !isJunk(it) }
        val pair = when {
            dashed.size >= 2 -> dashed[0] to dashed.drop(1).joinToString(" - ")
            sections.size >= 2 -> sections[0] to sections[1]
            else -> null
        }
        if (pair != null) {
            val (left, right) = pair
            // "Canción - Artista" si el canal (o el artista conocido) es el de la derecha
            return if (channel.isNotBlank() && similar(right, channel) && !similar(left, channel)) {
                listOf(left to right, right to left)
            } else {
                listOf(right to left, left to right)
            }
        }

        // Artista "Canción"
        quoted.matchEntire(main)?.let { match ->
            val song = match.groupValues[2].trim()
            val artist = match.groupValues[1].replace(edgePunctuation, "")
                .ifBlank { match.groupValues[3].replace(edgePunctuation, "") }
                .takeIf { !isJunk(it) }
                .orEmpty()
            if (song.isNotBlank()) {
                return listOfNotNull(
                    song to artist.ifBlank { channel },
                    (song to channel).takeIf { artist.isNotBlank() && channel.isNotBlank() }
                )
            }
        }

        // sin separador: el título es la canción; si lleva el nombre del artista delante o detrás, se le quita
        val mainNorm = normalize(main)
        val channelNorm = normalize(channel)
        if (channelNorm.isNotBlank() && mainNorm != channelNorm && containsWords(mainNorm, channelNorm)) {
            val without = Regex(Regex.escape(channel), RegexOption.IGNORE_CASE).replace(main, " ")
                .replace(edgePunctuation, "")
                .replace(spaces, " ")
            if (without.isNotBlank() && without != main) return listOf(without to channel, main to channel)
        }
        return listOf(main.ifBlank { rawTitle.trim() } to channel)
    }

    /**
     * Nombres (canción, artista) para buscar, del más fiable al menos: la canción que YouTube reconoció en el vídeo,
     * la de YouTube Music si el vídeo es una canción oficial, y lo que se lee del título (con los artistas que YouTube
     * asocia al vídeo para saber qué parte es el artista).
     */
    fun candidates(
        track: LyricsTrack,
        info: YoutubeMusicLyrics.Info?,
        page: YoutubeVideoInfo.Info?
    ): List<Pair<String, String>> {
        val out = LinkedHashMap<String, Pair<String, String>>()
        fun add(title: String, artist: String) {
            val t = title.trim()
            val a = artist.trim()
            if (t.isBlank() || isJunk(t)) return
            out.putIfAbsent(normalize(t) + "|" + normalize(a), t to a)
        }
        fun addWithVariants(title: String, artist: String) {
            add(title, artist)
            add(cleanTitle(title), artist)
            add(bareTitle(title), artist)
        }

        page?.songs?.takeIf { it.size <= MAX_RECOGNIZED }?.forEach { addWithVariants(it.title, it.artist) }
        if (info != null && info.isSong && info.title.isNotBlank()) {
            addWithVariants(info.title, info.artists.firstOrNull().orEmpty())
            if (info.artists.size > 1) add(bareTitle(info.title), info.artists.joinToString(", "))
        }

        // el artista que YouTube asocia al vídeo ayuda a saber qué lado del guion es el artista
        val people = page?.artists.orEmpty()
        val titleWords = normalize(track.title)
        val hint = people.firstOrNull { containsWords(titleWords, normalize(it)) }
        listOfNotNull(hint, track.artist, people.firstOrNull()).distinct().forEach { artist ->
            readings(track.title, artist).forEach { (title, who) -> addWithVariants(title, who) }
        }

        // el título que da YouTube Music (a veces distinto del de la página)
        if (info != null && !info.isSong && info.title.isNotBlank() && info.title != track.title) {
            val (title, artist) = readings(info.title, hint ?: info.artists.firstOrNull() ?: track.artist).first()
            addWithVariants(title, artist)
        }
        return out.values.toList()
    }

    /**
     * La parte del título que nombra la canción, para buscarla cuando no se sabe cuál es:
     * "Mon Laferte Tu Falta de Querer  EN VIVO Chile mayo 2016" -> "Mon Laferte Tu Falta de Querer";
     * "Ella baila sola (Cover)" -> "Ella baila sola".
     */
    fun head(rawTitle: String): String {
        val bare = featuring.replace(anyBrackets.replace(cleanTitle(rawTitle, keepSections = true), " "), " ")
        val main = bare.split(pipeSplit).map { it.trim() }.firstOrNull { it.isNotBlank() && !isJunk(it) } ?: return ""
        val cut = noise.find(main)?.let { main.substring(0, it.range.first) } ?: main
        return cut.replace(edgePunctuation, "").replace(spaces, " ").ifBlank { main.replace(spaces, " ").trim() }
    }

    /** ¿El título dice que es un cover, un directo, un acústico...? */
    fun isPerformance(rawTitle: String): Boolean = performanceWords.containsMatchIn(rawTitle)

    /**
     * ¿El nombre de la canción y, aparte, alguno de sus artistas están en [text] (el título del vídeo)? Aparte, para que
     * "Ella baila sola (Cover)" no se quede con "Ella Baila Sola" del grupo Ella Baila Sola.
     */
    fun containedIn(trackName: String, artistName: String, text: String): Boolean {
        val words = normalize(text)
        val title = listOf(comparableTitle(trackName), normalize(bareTitle(trackName)))
            .firstOrNull { it.isNotBlank() && containsWords(words, it) } ?: return false
        val rest = " $words ".replaceFirst(" $title ", " ").trim()
        return artistParts(artistName).any { containsWords(rest, it) }
    }

    /** ¿Es el mismo nombre sin nada entre paréntesis? ("Ella Baila Sola (Peso Pluma)" y "Ella baila sola"). */
    fun sameName(trackName: String, name: String): Boolean {
        val found = normalize(bareTitle(trackName))
        return found.isNotBlank() && found == normalize(bareTitle(name))
    }

    /** ¿Coincide con alguno de los nombres buscados? */
    fun matchesAny(trackName: String, artistName: String, names: List<Pair<String, String>>): Boolean =
        names.any { (title, artist) -> matches(trackName, artistName, title, artist) }

    /** ¿El nombre es exactamente (sin adornos) el de alguno de los buscados? */
    fun sameTitle(trackName: String, names: List<Pair<String, String>>): Boolean {
        val found = comparableTitle(trackName)
        return names.any { comparableTitle(it.first) == found }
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
        val titleOk = found == wanted || containsWords(found, wanted) || containsWords(wanted, found)
        if (!titleOk) return false
        val foundArtist = normalize(artistName)
        val foundArtists = artistParts(artistName)
        return wantedArtists.any { containsWords(foundArtist, it) } ||
                foundArtists.any { part -> wantedArtists.any { containsWords(it, part) } }
    }

    /** ¿[text] contiene [part] como palabras enteras? ("el rey" está en "el rey de reyes"; "rey" no está en "reyes"). */
    private fun containsWords(text: String, part: String): Boolean {
        if (part.isBlank() || text.isBlank()) return false
        return " $text ".contains(" $part ")
    }

    /** ¿Es un trozo sin nombres ("Lyrics", "Video Oficial", "2024")? */
    private fun isJunk(part: String): Boolean {
        val words = normalize(part).split(' ').filter { it.isNotBlank() }
        return words.isNotEmpty() && words.all { it in junkWords || it.all(Char::isDigit) }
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

    /** Sin "(Video Oficial)", "| Lyrics", hashtags ni emojis. */
    fun cleanTitle(raw: String, keepSections: Boolean = false): String {
        var title = symbols.replace(raw, " ")
        title = hashtags.replace(title, " ")
        title = junkBrackets.replace(title, "")
        if (!keepSections) title = trailingSections.replace(title, "")
        return title.replace(spaces, " ").trim()
    }

    /** Solo el nombre: sin nada entre paréntesis ni "feat. ...". */
    private fun bareTitle(raw: String): String =
        featuring.replace(anyBrackets.replace(cleanTitle(raw), ""), "").replace(spaces, " ").trim()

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
