package com.deniscerri.ytdl.util

import android.content.Context
import com.deniscerri.ytdl.database.DBManager
import com.deniscerri.ytdl.database.dao.DownloadDao
import com.deniscerri.ytdl.database.models.DownloadItem
import com.deniscerri.ytdl.database.repository.DownloadRepository
import com.deniscerri.ytdl.util.Extensions.getIDFromYoutubeURL
import com.deniscerri.ytdl.util.Extensions.isYoutubeURL
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Mix de YouTube en tandas.
 *
 * Un Mix (list=RD...) puede traer cientos de vídeos. En vez de meterlos todos en la cola de golpe, entran de
 * [BATCH_SIZE] en [BATCH_SIZE]: el resto espera "en reserva" (estado Reserved, fuera de la cola y del descargador)
 * y la siguiente tanda entra sola, al principio de la cola y en su orden, cuando la anterior ya no tiene vídeos
 * esperando (los últimos se están descargando). Así nunca hay hueco libre sin usar ni cientos de vídeos encolados.
 *
 * La tanda nueva la pasa el propio descargador (DownloadWorker) al ver la cola del Mix vacía. [resume] lo repasa al
 * abrir la app o la pantalla de descargas, por si la app se cerró justo entre dos tandas.
 *
 * Mientras la cola esté en pausa ("pausar todo") no entra ninguna tanda; al reanudar se sigue.
 * "Cancelar todo" y "borrar la cola" también se llevan la reserva.
 */
object MixBatches {

    /** Vídeos de un Mix que entran a la cola de una vez. */
    const val BATCH_SIZE = 10

    /** El mismo criterio que DownloadDao.countWaitingMixVideos (LIKE '%list=RD%', que no distingue mayúsculas). */
    private val MIX_LIST = Regex("list=RD", RegexOption.IGNORE_CASE)

    private val releaseLock = Mutex()

    /** Dirección de un Mix de YouTube (watch?v=...&list=RD...). */
    fun isMixUrl(url: String?): Boolean =
        !url.isNullOrBlank() && url.isYoutubeURL() && MIX_LIST.containsMatchIn(url)

    /** Un vídeo concreto (con su id) que se descarga desde un Mix. */
    fun isMixVideo(item: DownloadItem): Boolean =
        isMixUrl(item.playlistURL) && item.url.getIDFromYoutubeURL() != null

    /**
     * De lo que va a entrar en la cola, deja en reserva los vídeos de Mix que pasan de una tanda (solo si son más de
     * [BATCH_SIZE]; los primeros, en el orden en que llegan, entran ya). Cambia su estado a Reserved y les da el
     * orden de la reserva, detrás de lo que ya esperaba. Devuelve los que quedan en reserva.
     */
    suspend fun reserveOverflow(items: List<DownloadItem>, dao: DownloadDao): List<DownloadItem> {
        val mixVideos = items.filter { isMixVideo(it) }
        if (mixVideos.size <= BATCH_SIZE) return emptyList()

        val reserved = mixVideos.drop(BATCH_SIZE)
        var order = dao.getLastReservedOrder()
        reserved.forEach {
            it.status = DownloadRepository.Status.Reserved.toString()
            order++
            it.queueOrder = order
        }
        // el lugar de la cola elegido para el Mix vale para su primera tanda; las siguientes entran al principio
        QueuePlacement.request(reserved.map { it.url }, QueuePlacement.END)
        return reserved
    }

    /**
     * Si ya no queda ningún vídeo de Mix esperando en la cola, pasa la siguiente tanda de la reserva a la cola.
     * Devuelve los que entraron (vacío si no tocaba o no queda reserva). Se puede llamar todas las veces que haga
     * falta: solo hace algo cuando de verdad toca.
     *
     * [fromWorker]: lo pide el descargador en marcha, que solo corre cuando la cola no está en pausa.
     */
    suspend fun releaseNextBatch(context: Context, fromWorker: Boolean = false): List<Long> = releaseLock.withLock {
        val dao = DBManager.getInstance(context).downloadDao
        if (dao.countReserved() == 0) return@withLock emptyList()
        val now = System.currentTimeMillis()
        // la tanda anterior aún tiene vídeos esperando, o la cola está en pausa
        if (dao.countWaitingMixVideos(now) > 0) return@withLock emptyList()
        if (dao.countByStatus(DownloadRepository.Status.QueuedPaused.toString()) > 0) return@withLock emptyList()

        val ids = dao.getNextReservedIds(BATCH_SIZE, now)
        if (ids.isEmpty()) return@withLock emptyList()

        // "pausar todo" con la cola ya vacía (sin descargador): la tanda entra en pausa, como entraría cualquier otra
        // cosa en cola. Con el descargador en marcha no hay pausa general (una descarga pausada a mano no frena el Mix)
        val pausedAll = !fromWorker &&
                dao.countByStatus(DownloadRepository.Status.Paused.toString()) > 0 &&
                dao.countByStatus(DownloadRepository.Status.Active.toString()) == 0
        val status = if (pausedAll) DownloadRepository.Status.QueuedPaused else DownloadRepository.Status.Queued
        dao.moveReservedToQueue(ids, status.toString())
        ids
    }

    /**
     * Para cuando no hay descargador en marcha (al abrir la app o la pantalla de descargas): si toca, pasa la
     * siguiente tanda y arranca el descargador.
     */
    suspend fun resume(context: Context) {
        val released = runCatching { releaseNextBatch(context) }.getOrElse { emptyList() }
        if (released.isEmpty()) return
        val dao = DBManager.getInstance(context).downloadDao
        val items = dao.getDownloadsByIds(released)
        val startable = items.filter {
            it.status == DownloadRepository.Status.Queued.toString() ||
                    it.status == DownloadRepository.Status.Scheduled.toString()
        }
        if (startable.isNotEmpty()) {
            DownloadRepository(dao).startDownloadWorker(startable, context)
        }
    }

    /** Quita de la reserva los vídeos que faltan (los que ya están en la cola o descargándose siguen). */
    suspend fun clear(context: Context): Int {
        return releaseLock.withLock {
            val dao = DBManager.getInstance(context).downloadDao
            val count = dao.countReserved()
            dao.deleteReserved()
            count
        }
    }
}
