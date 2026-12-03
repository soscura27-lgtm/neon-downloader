package com.deniscerri.ytdl.util

import android.content.Context
import androidx.preference.PreferenceManager
import com.deniscerri.ytdl.App
import com.deniscerri.ytdl.R
import com.deniscerri.ytdl.database.DBManager
import com.deniscerri.ytdl.database.models.DownloadItem
import com.deniscerri.ytdl.database.repository.DownloadRepository
import com.deniscerri.ytdl.database.repository.HistoryRepository
import com.deniscerri.ytdl.database.viewmodel.DownloadViewModel
import com.deniscerri.ytdl.database.viewmodel.DownloadViewModel.AlreadyExistsIDs
import com.deniscerri.ytdl.database.viewmodel.DownloadViewModel.QueueDownloadsResult
import com.deniscerri.ytdl.util.Extensions.needsDataUpdating
import com.deniscerri.ytdl.util.extractors.ytdlp.YTDLPUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.sequences.toList
import kotlin.text.split

class DownloadQueueUtil(private val context: Context) {
    private val db = DBManager.getInstance(context)
    private val dao = db.downloadDao
    private val repository = DownloadRepository(dao)
    private val historyRepository = HistoryRepository(db.historyDao)
    private val ytdlpUtil = YTDLPUtil(context, db.commandTemplateDao)
    private val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    data class Result(
        val queued: List<DownloadItem>,
        val duplicates: List<DownloadViewModel.AlreadyExistsIDs>,
        val message: String
    )

    suspend fun enqueue(items: List<DownloadItem>, ignoreDuplicates: Boolean = false): Result {
        val alarmScheduler = AlarmScheduler(context)
        val queuedItems = mutableListOf<DownloadItem>()

        //download id, history item id
        //history item id if the existing item is already downloaded
        //if history id is empty, it just found an existing item in the queue/active list
        val existingItemIDs = mutableListOf<AlreadyExistsIDs>()

        val downloadArchive =   runCatching {
            File(FileUtil.getDownloadArchivePath(context)).useLines { it.toList() }
        }
            .getOrElse { listOf() }
            .map { it.split(" ")[1] }

        val checkDuplicate = sharedPreferences.getString("prevent_duplicate_downloads", "")!!
        val activeAndQueuedDownloads = withContext(Dispatchers.IO){
            repository.getActiveAndQueuedDownloads()
        }

        var lastQueueOrder = withContext(Dispatchers.IO) {
            dao.getLastQueueOrder()
        }

        items.forEachIndexed { idx, it ->
            if (it.downloadStartTime > 0) {
                it.status = DownloadRepository.Status.Scheduled.toString()
            }else {
                it.status = DownloadRepository.Status.Queued.toString()
            }
            if (it.rowNumber == 0 && items.size > 1) {
                it.rowNumber = idx + 1
            }
            it.queueOrder = lastQueueOrder + 1
            lastQueueOrder++

            //CHECK DUPLICATES
            var isDuplicate = false
            if (checkDuplicate.isNotEmpty() && !ignoreDuplicates){
                when(checkDuplicate){
                    "download_archive" -> {
                        if (downloadArchive.any { d -> it.url.contains(d) }){
                            isDuplicate = true
                            if (it.id == 0L){
                                val id = runBlocking {
                                    repository.insert(it)
                                }
                                it.id = id
                            }
                            it.status = DownloadRepository.Status.Duplicate.toString()
                            repository.update(it)
                            existingItemIDs.add(AlreadyExistsIDs(it.id,null))
                        }
                    }
                    "url_type" -> {
                        val existingDownload = activeAndQueuedDownloads.firstOrNull { a -> a.type == it.type && a.url == it.url  }
                        if (existingDownload != null){
                            isDuplicate = true
                            if (it.id == 0L){
                                val id = runBlocking {
                                    repository.insert(it)
                                }
                                it.id = id
                            }
                            it.status = DownloadRepository.Status.Duplicate.toString()
                            repository.update(it)
                            existingItemIDs.add(AlreadyExistsIDs(it.id,null))
                        }else{
                            //check if downloaded and file exists
                            val history = withContext(Dispatchers.IO){
                                historyRepository.getAllByURL(it.url).filter { item -> item.downloadPath.any { path -> FileUtil.exists(path) } }
                            }

                            val existingHistoryItem = history.firstOrNull {
                                    h -> h.type == it.type
                            }

                            if (existingHistoryItem != null){
                                isDuplicate = true
                                if (it.id == 0L){
                                    val id = runBlocking {
                                        repository.insert(it)
                                    }
                                    it.id = id
                                }
                                it.status = DownloadRepository.Status.Duplicate.toString()
                                repository.update(it)
                                existingItemIDs.add(AlreadyExistsIDs(it.id,existingHistoryItem.id))
                            }
                        }
                    }
                    "config" -> {
                        val currentCommand = ytdlpUtil.buildYTDLRequest(it)
                        val parsedCurrentCommand = ytdlpUtil.parseYTDLRequestString(currentCommand)
                        val existingDownload = activeAndQueuedDownloads.firstOrNull{d ->
                            val normalized = d.copy(
                                id = 0,
                                logID = null,
                                customFileNameTemplate = it.customFileNameTemplate,
                                status = DownloadRepository.Status.Queued.toString()
                            )
                            normalized.toString() == it.toString()
                        }

                        if (existingDownload != null){
                            isDuplicate = true
                            if (it.id == 0L){
                                val id = runBlocking {
                                    repository.insert(it)
                                }
                                it.id = id
                            }
                            it.status = DownloadRepository.Status.Duplicate.toString()
                            repository.update(it)
                            existingItemIDs.add(AlreadyExistsIDs(it.id, null))
                        }else{
                            //check if downloaded and file exists
                            val history = withContext(Dispatchers.IO){
                                historyRepository.getAllByURL(it.url).filter { item -> item.downloadPath.any { path -> FileUtil.exists(path) } }
                            }

                            val existingHistoryItem = history.firstOrNull {
                                    h -> h.command.replace("(-P \"(.*?)\")|(--trim-filenames \"(.*?)\")".toRegex(), "") == parsedCurrentCommand.replace("(-P \"(.*?)\")|(--trim-filenames \"(.*?)\")".toRegex(), "")
                            }

                            if (existingHistoryItem != null){
                                isDuplicate = true
                                if (it.id == 0L){
                                    val id = runBlocking {
                                        repository.insert(it)
                                    }
                                    it.id = id
                                }
                                it.status = DownloadRepository.Status.Duplicate.toString()
                                repository.update(it)
                                existingItemIDs.add(AlreadyExistsIDs(it.id, existingHistoryItem.id))
                            }
                        }
                    }
                }
            }

            if (!isDuplicate){
                queuedItems.add(it)
            }


        }

        var queued : List<DownloadItem> = listOf()
        var resultMessage = ""

        // Mix en tandas: entra a la cola la primera tanda y el resto espera en reserva (util/MixBatches)
        val reserved = withContext(Dispatchers.IO) { MixBatches.reserveOverflow(queuedItems, dao) }
        val reservedMessage = if (reserved.isEmpty()) "" else context.getString(
            R.string.mix_batches_queued,
            MixBatches.BATCH_SIZE,
            reserved.size
        )

        //if scheduler is on
        val useScheduler = sharedPreferences.getBoolean("use_scheduler", false)
        if (useScheduler && !alarmScheduler.isDuringTheScheduledTime()){
            if (alarmScheduler.canSchedule()){
                val stored = repository.updateAll(queuedItems)
                applyQueuePlacement(stored)
                alarmScheduler.schedule()
                resultMessage = reservedMessage
            }else{
                sharedPreferences.edit().putBoolean("use_scheduler", false).apply()
                resultMessage = context.getString(R.string.enable_alarm_permission)
            }
        }else{
            queued = repository.updateAll(queuedItems)
            applyQueuePlacement(queued)
            // los de la reserva no van al descargador: entran después, tanda a tanda
            val toStart = queued.filter { it.status != DownloadRepository.Status.Reserved.toString() }
            resultMessage = repository.startDownloadWorker(toStart, context).getOrElse { "" }
            if (reservedMessage.isNotEmpty()) {
                resultMessage = if (resultMessage.isBlank()) reservedMessage else "${resultMessage.trimEnd()}\n$reservedMessage"
            }
        }

        return Result(queued = queued, duplicates = existingItemIDs, message = resultMessage)
    }

    /**
     * Si el usuario pidió un lugar concreto de la cola para estas descargas ("que sea la siguiente", "la 3"),
     * se les da ahora que ya tienen id. Las programadas no entran: su orden lo marca la hora.
     */
    private suspend fun applyQueuePlacement(stored: List<DownloadItem>) {
        // (id, lugar pedido), en el orden en que llegaron
        val placed = ArrayList<Pair<Long, Int>>()
        stored.forEach { item ->
            if (item.id <= 0L || item.status != DownloadRepository.Status.Queued.toString()) return@forEach
            val position = QueuePlacement.consume(item.url) ?: return@forEach
            placed.add(item.id to position)
        }
        if (placed.isEmpty()) return

        // los que piden lugares seguidos (P, P+1, P+2...) forman un bloque y se colocan de una sola vez
        val blocks = ArrayList<Pair<Int, MutableList<Long>>>()
        placed.forEach { (id, position) ->
            val last = blocks.lastOrNull()
            if (last != null && position == last.first + last.second.size) {
                last.second.add(id)
            } else {
                blocks.add(position to mutableListOf(id))
            }
        }

        withContext(Dispatchers.IO) {
            blocks.forEach { (start, ids) ->
                dao.putAtPositionInQueue(ids, start)
            }
        }
    }
}