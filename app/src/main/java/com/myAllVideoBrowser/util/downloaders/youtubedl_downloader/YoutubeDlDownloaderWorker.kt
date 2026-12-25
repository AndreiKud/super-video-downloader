package com.myAllVideoBrowser.util.downloaders.youtubedl_downloader

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import androidx.core.net.toUri
import androidx.work.WorkerParameters
import com.myAllVideoBrowser.data.local.VideoMetadataManager
import com.myAllVideoBrowser.data.local.model.Proxy
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.util.CookieUtils
import com.myAllVideoBrowser.util.downloaders.generic_downloader.GenericDownloader
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import com.myAllVideoBrowser.util.downloaders.generic_downloader.workers.GenericDownloadWorkerWrapper
import com.google.gson.Gson
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.Memory
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import java.io.File
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class YoutubeDlDownloaderWorker(appContext: Context, workerParams: WorkerParameters) :
    GenericDownloadWorkerWrapper(appContext, workerParams) {
    companion object {
        const val IS_FINISHED_DOWNLOAD_ACTION_ERROR_KEY = "IS_FINISHED_DOWNLOAD_ACTION_ERROR_KEY"
        const val DOWNLOAD_FILENAME_KEY = "download_filename"
        const val IS_FINISHED_DOWNLOAD_ACTION_KEY = "action"
        private const val UPDATE_INTERVAL = 2000
    }

    private lateinit var tmpFile: File
    private var isLiveCounter: Int = 0
    private var isDownloadOk: Boolean = false
    private var monitorProcessDisposable: Disposable? = null
    private var progressCached = 0
    private var requestedFormatInfo: String? = null
    private var cookieFile: File? = null
    private var lastTmpDirSize = 0L

    @Volatile
    var time = 0L

    override suspend fun afterDone() {
        super.afterDone()
        monitorProcessDisposable?.dispose()
    }

    override fun handleAction(
        action: String, task: VideoTaskItem, headers: Map<String, String>, isFileRemove: Boolean
    ) {
        val taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)
        if (taskId.isNullOrBlank()) {
            failWork("Missing download ID")
            return
        }

        when (action) {
            GenericDownloader.DownloaderActions.DOWNLOAD -> startDownload(task)
            GenericDownloader.DownloaderActions.RESUME -> startDownload(task, isContinue = true)
            GenericDownloader.DownloaderActions.CANCEL -> {
                YoutubeDL.getInstance().destroyProcessById(taskId)
                if (isFileRemove) fileUtil.tmpDir.resolve(taskId).deleteRecursively()
                finishWork(task.also { it.taskState = VideoTaskState.CANCELED })
            }
            GenericDownloader.DownloaderActions.PAUSE -> {
                YoutubeDL.getInstance().destroyProcessById(taskId)
                finishWork(task.also { it.taskState = VideoTaskState.PAUSE })
            }
            GenericDownloader.DownloaderActions.STOP_SAVE_ACTION -> stopAndSave(task)
            else -> failWork("Unknown download action")
        }
    }

    override fun onDownloadStopped() {
        setDone()
        monitorProcessDisposable?.dispose()
        cookieFile?.delete()
        val action = inputData.getString(GenericDownloader.Constants.ACTION_KEY)
        if (action == GenericDownloader.DownloaderActions.DOWNLOAD ||
            action == GenericDownloader.DownloaderActions.RESUME
        ) {
            inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)?.let {
                YoutubeDL.getInstance().destroyProcessById(it)
            }
        }
    }

    private fun stopAndSave(task: VideoTaskItem) {
        YoutubeDL.getInstance().destroyProcessById(task.mId)
        val folder = fileUtil.tmpDir.resolve(task.mId)
        // Live captures may still have the .part suffix. Never promote a fragment or sidecar.
        val capture = folder.listFiles()?.singleOrNull {
            it.isFile && it.length() > 0 && it.name.removeSuffix(".part")
                .substringAfterLast('.').lowercase() in setOf("mp4", "ts", "mkv", "webm", "flv", "mov")
        }
        if (capture == null) {
            failDownload(task, R.string.download_output_missing)
            return
        }
        saveMedia(task, capture, "${task.title}.mp4")
    }

    private fun failDownload(task: VideoTaskItem, message: Int) {
        task.taskState = VideoTaskState.ERROR
        task.errorCode = 1
        task.errorMessage = applicationContext.getString(message)
        finishWork(task)
    }

    private fun saveMedia(task: VideoTaskItem, source: File, name: String) {
        val destination = File(fixFileName(fileUtil.folderDir.resolve(name).absolutePath, false))
        val size = source.length()
        val moved = try {
            fileUtil.moveMedia(applicationContext, source.toUri(), destination.toUri())
        } catch (_: Exception) {
            false
        }
        if (!moved) {
            failDownload(task, R.string.media_move_error)
            return
        }
        task.totalSize = size
        task.downloadSize = size
        task.fileName = destination.name
        task.percent = 100F
        task.taskState = VideoTaskState.SUCCESS
        finishWork(task)
    }

    private fun startDownload(task: VideoTaskItem, isContinue: Boolean = false) {
        try {
            prepareDownload(task, isContinue)
        } catch (e: Exception) {
            if (!getDone() && !isStopped) handleError(task, e)
        }
    }

    private fun prepareDownload(task: VideoTaskItem, isContinue: Boolean) {
        val taskId = task.mId
        val vFormat = deserializeVideoFormat(taskId)
        val url = inputData.getString(GenericDownloader.Constants.ORIGIN_KEY)
        if (vFormat == null || url.isNullOrBlank()) {
            failDownload(task, R.string.download_metadata_error)
            return
        }

        val taskTitle = task.title.orEmpty().ifBlank { taskId }

        hideNotifications(taskId)

        val request = YoutubeDLRequest(url)

        cookieFile = CookieUtils.addCookiesToRequest(
            url, request, inputData.getString(GenericDownloader.Constants.ORIGIN_KEY)
        )

        tmpFile = File(
            "${fileUtil.tmpDir}/$taskId"
        )

        if (!tmpFile.isDirectory && !tmpFile.mkdirs()) {
            failDownload(task, R.string.media_move_error)
            return
        }

        // Monitoring for LIVE stream downloading (youtubedlp doesn't show progress on live streams)
        monitorDownloadProcess(taskId, task)

        val audioOnly = configureYoutubedlRequest(request, vFormat, taskTitle, isContinue)

        val startInfo = requestedFormatInfo ?: applicationContext.getString(R.string.download_started)
        AppLogger.d("Starting yt-dlp download $taskId: $startInfo")
        showProgress(taskId, taskTitle, 0, startInfo, tmpFile, false)
        saveProgress(
            taskId,
            line = LineInfo(
                taskId,
                0.0,
                0.0,
                sourceLine = startInfo
            ),
            task.also { it.taskState = VideoTaskState.DOWNLOADING }).blockingFirst(Unit)

        if (getDone() || isStopped) return
        if (fileUtil.isFreeSpaceAvailable()) {
            try {
                startDownloadProcess(request, task, audioOnly, tmpFile, vFormat.duration)
            } catch (failure: YoutubeDLException) {
                if (getDone() || isStopped) return
                if (audioOnly || vFormat.height <= 0 ||
                    inputData.getBoolean(GenericDownloader.Constants.IS_LIVE, false) ||
                    !fileUtil.isFreeSpaceAvailable()) throw failure

                // Never append an alternate rendition to a partial download.
                val folder = File(tmpFile, "alternative")
                if (!folder.isDirectory && !folder.mkdirs()) throw failure
                val alternative = YoutubeDLRequest(url)
                cookieFile?.delete()
                cookieFile = CookieUtils.addCookiesToRequest(url, alternative)
                val height = "[height=${vFormat.height}]"
                val progressive = "b$height[protocol=https]/b$height[protocol=http]"
                val hls = "b$height[protocol^=m3u8]"
                val dash = "bv$height[protocol^=http_dash_segments]+ba"
                val selector = when {
                    vFormat.isMpd -> "$progressive/$hls"
                    vFormat.isM3u8 -> "$progressive/$dash"
                    else -> "$hls/$dash"
                }
                configureYoutubedlRequest(alternative, vFormat, taskTitle, false, folder, selector)
                alternative.addOption("--force-overwrites")
                if (!isStopped && !getDone()) {
                    startDownloadProcess(alternative, task, false, folder, vFormat.duration)
                }
            }
        } else {
            finishWork(task.also {
                task.mId = taskId
                task.taskState = VideoTaskState.ERROR
                task.errorMessage =
                    "${applicationContext.getString(R.string.download_error)} Not enough space"
            })
        }
    }

    private fun startDownloadProcess(
        request: YoutubeDLRequest, task: VideoTaskItem, audioOnly: Boolean,
        folder: File, expectedDurationMs: Long?
    ) {
        val taskId = task.mId
        // Only after_move knows the final path after merging, recoding and subtitle processing.
        val report = File.createTempFile("result-", ".txt", tmpFile)
        request.addCommands(listOf("--print-to-file", "after_move:%(filepath)s", report.absolutePath))
        try {
            val response = YoutubeDL.getInstance().execute(request, taskId) { pr, _, line ->
                if (getDone() || isStopped) return@execute
                if (Memory.isMemoryCritical(applicationContext)) {
                    YoutubeDL.getInstance().destroyProcessById(taskId)
                    finishWork(task.also {
                        it.mId = taskId
                        it.taskState = VideoTaskState.ERROR
                        it.errorMessage =
                            "${applicationContext.getString(R.string.download_error)} OOM error"
                    })
                    return@execute
                }

                if (line.contains(Regex("""\[download] {3}\d+"""))) {
                    isDownloadOk = true
                }

                val lineInfo: LineInfo? = try {
                    parseInfoFromLine(line)
                } catch (e: Throwable) {
                    null
                }

                progressCached = pr.toInt()

                if (Date().time - time > UPDATE_INTERVAL && !getDone()) {
                    time = Date().time

                    val totalBytes = (lineInfo?.total ?: 0).toLong()

                    val downloadBytes = (totalBytes * (pr / 100)).toLong()
                    val downloadBytesFixed = if (downloadBytes > 0) {
                        downloadBytes
                    } else {
                        0
                    }
                    task.also {
                        it.percent = pr
                        it.totalSize = totalBytes
                        it.downloadSize = downloadBytesFixed
                        it.taskState = VideoTaskState.DOWNLOADING
                    }

                    saveProgress(
                        taskId, lineInfo, task
                    ).blockingFirst(Unit)
                    showProgress(
                        taskId, task.title, pr.toInt(), line, tmpFile, false
                    )

                    if (!fileUtil.isFreeSpaceAvailable()) {
                        YoutubeDL.getInstance().destroyProcessById(taskId)
                        finishWork(task.also {
                            it.mId = taskId
                            it.taskState = VideoTaskState.ERROR
                            it.errorMessage =
                                "${applicationContext.getString(R.string.download_error)} Not enough space"
                        })

                        return@execute
                    }
                }
            }
            monitorProcessDisposable?.dispose()
            if (getDone() || isStopped) return
            if (response.exitCode != 0) {
                throw YoutubeDLException(response.err.trim().ifEmpty {
                    applicationContext.getString(R.string.download_error)
                })
            }

            val output = report.readLines().singleOrNull()?.let { File(it).canonicalFile }
            val expected = if (audioOnly) "mp3" else "mp4"
            if (output == null || output.parentFile != folder.canonicalFile ||
                !output.isFile || output.length() == 0L || !output.extension.equals(expected, true)
            ) {
                throw YoutubeDLException(applicationContext.getString(R.string.download_output_missing))
            }
            if (!audioOnly && !hasVideoAndAudio(output, expectedDurationMs)) {
                throw YoutubeDLException(applicationContext.getString(R.string.download_tracks_missing))
            }
            if (getDone() || isStopped) return
            saveMedia(task, output, output.name)
            if (task.taskState == VideoTaskState.SUCCESS) tmpFile.deleteRecursively()
        } finally {
            report.delete()
        }
    }

    private fun hasVideoAndAudio(file: File, durationMs: Long?): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            // An initialization segment can advertise both tracks yet contain no playable samples.
            fun hasSamples(prefix: String): Boolean {
                val index = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
                } ?: return false
                extractor.selectTrack(index)
                return try {
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    if (extractor.sampleTrackIndex != index) return false
                    if (prefix == "video/" && durationMs != null && durationMs > 30_000 &&
                        !inputData.getBoolean(GenericDownloader.Constants.IS_LIVE, false)) {
                        val durationUs = TimeUnit.MILLISECONDS.toMicros(durationMs)
                        extractor.seekTo(durationUs / 2, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        if (extractor.sampleTime < durationUs / 4) return false
                    }
                    extractor.sampleTrackIndex == index
                } finally {
                    extractor.unselectTrack(index)
                }
            }
            hasSamples("video/") && hasSamples("audio/")
        } catch (_: Exception) {
            false
        } finally {
            extractor.release()
        }
    }

    private fun videoSelector(formatId: String?): String {
        // Plain "best" can return a silent stream when the source has no audio.
        val combined = "bv*[acodec!=?none]"
        val fallback = "bv+ba/$combined"
        if (formatId.isNullOrBlank()) return fallback

        // Recheck the tracks on the current manifest, even when resuming an old selection.
        val escaped = formatId.replace("\\", "\\\\").replace("\"", "\\\"")
        val selected = "[format_id=\"$escaped\"]"
        return "$combined$selected/bv$selected+ba/$fallback"
    }

    private fun configureYoutubedlRequest(
        request: YoutubeDLRequest, vFormat: VideoFormatEntity, fileName: String, isContinue: Boolean,
        folder: File = tmpFile, alternativeSelector: String? = null
    ): Boolean {
        val isLive = inputData.getBoolean(GenericDownloader.Constants.IS_LIVE, false)
        // disable logs for live stream to prevent OOM error
        if (isLive) {
            request.addOption("--quiet")
        }

        request.addOption("--no-warnings")
        request.addOption("--no-playlist")
        if (!isLive) request.addOption("--abort-on-unavailable-fragments")
        request.addOption("--newline")
        request.addOption("--progress-delta", "2")

        request.addOption("--progress")

        if (sharedPrefHelper.getIsDownloadSubtitles()) {
            request.addOption("--write-sub")
            request.addOption("--write-auto-sub")
            request.addOption("--embed-subs")
            request.addOption("--convert-subs", "srt")

            val deviceLanguage = Locale.getDefault().language
            request.addOption("--sub-langs", "$deviceLanguage.*")
        }

        val threadsCount = sharedPrefHelper.getM3u8DownloaderThreadCount()
        request.addOption("-N", threadsCount)

        val isAudioOnlyExtract =
            inputData.getBoolean(GenericDownloader.Constants.IS_AUDIO_ONLY_EXTRACT, false)
        val isAudioOnly =
            (vFormat.vcodec == "none" && vFormat.acodec != "none") || isAudioOnlyExtract

        if (isAudioOnly) {
            request.addOption("--audio-quality", "0")
            request.addOption("--extract-audio")
            request.addOption("--audio-format", "mp3")
        } else {
            val selector = alternativeSelector ?: videoSelector(vFormat.formatId)
            request.addOption("-f", selector)
            val details = listOfNotNull(
                vFormat.ext?.takeIf { it.isNotBlank() },
                vFormat.height.takeIf { it > 0 }?.let { "${it}p" }
            ).joinToString(" ")
            requestedFormatInfo = applicationContext.getString(
                R.string.requested_format, listOfNotNull(
                    vFormat.formatId?.takeIf { alternativeSelector == null && it.isNotBlank() },
                    details.takeIf { it.isNotEmpty() }?.let { "($it)" }
                ).joinToString(" ").ifEmpty { "auto" }, selector
            )

            request.addOption("--recode-video", "mp4")
            request.addOption("--merge-output-format", "mp4")
        }


        // any another downloader has issues
        request.addOption("--hls-prefer-native")
        // without this download will start again from beginning after error
        request.addOption("--hls-use-mpegts")

        if (isContinue) {
            request.addOption("--continue")
        }

//        $youtube-dl --proxy http://user:password@your_proxy.com:port url
        val currentProxy = proxyController.getCurrentRunningProxy()
        if (currentProxy != Proxy.noProxy()) {
            val (user, password) = proxyController.getProxyCredentials()
            if (user.isNotEmpty() && password.isNotEmpty()) {
                request.addOption(
                    "--proxy",
                    "http://${user}:${password}@${currentProxy.host}:${currentProxy.port}"
                )
            } else {
                request.addOption("--proxy", "${currentProxy.host}:${currentProxy.port}")
            }
        }

        val outputBase = folder.resolve(fileName).absolutePath.replace("%", "%%")
        request.addOption("-o", "$outputBase.%(ext)s")

        vFormat.httpHeaders?.forEach {
            if (it.key.lowercase() !in setOf("cookie", "range", "if-range", "host", "content-length",
                    "accept-encoding", "if-modified-since", "if-none-match")) {
                request.addOption("--add-header", "${it.key}:${it.value}")
            }
        }
        return isAudioOnly
    }

    @SuppressLint("CheckResult")
    private fun monitorDownloadProcess(taskId: String, task: VideoTaskItem) {
        monitorProcessDisposable =
            Observable.interval(0, 1, TimeUnit.SECONDS).subscribeOn(Schedulers.io())
                .map { FileUtil.calculateFolderSize(tmpFile) }.onErrorReturn { -1 }
                .subscribe { folderSize ->
                    if (folderSize > 0 && folderSize != lastTmpDirSize) {
                        val downloadedTmpFolderSize =
                            FileUtil.getFileSizeReadable(folderSize.toDouble())
                        lastTmpDirSize = folderSize

                        if (progressCached > 0) {
                            isDownloadOk = true
                            monitorProcessDisposable?.dispose()
                            return@subscribe
                        }

                        if (!isDownloadOk) {
                            ++isLiveCounter
                            if (isLiveCounter > 2) {
                                isLiveCounter = 3

                                val downloaded = lastTmpDirSize
                                saveProgress(
                                    taskId, LineInfo(
                                        "LIVE",
                                        downloaded.toDouble(),
                                        downloaded.toDouble(),
                                        sourceLine = "[RECORDING] live stream: $downloadedTmpFolderSize, ${
                                            applicationContext.getString(
                                                com.myAllVideoBrowser.R.string.stop_and_save_message
                                            )
                                        }"
                                    ), task.also { item ->
                                        item.setIsLive(true)
                                        item.taskState = VideoTaskState.DOWNLOADING
                                        item.lineInfo = downloadedTmpFolderSize
                                        item.downloadSize = downloaded
                                        item.totalSize = downloaded
                                    }).blockingFirst(Unit)
                                showProgress(
                                    taskId,
                                    task.title,
                                    99,
                                    "[RECORDING] $downloadedTmpFolderSize",
                                    tmpFile,
                                    true
                                )
                                if (!fileUtil.isFreeSpaceAvailable()) {
                                    YoutubeDL.getInstance().destroyProcessById(taskId)
                                    finishWork(task.also {
                                        it.setIsLive(true)
                                        it.mId = taskId
                                        it.taskState = VideoTaskState.ERROR
                                        it.errorMessage =
                                            "${applicationContext.getString(R.string.download_error)} Not enough space"
                                    })
                                }

                                if (Memory.isMemoryCritical(applicationContext)) {
                                    YoutubeDL.getInstance().destroyProcessById(taskId)
                                    finishWork(task.also {
                                        it.setIsLive(true)
                                        it.mId = taskId
                                        it.taskState = VideoTaskState.ERROR
                                        it.errorMessage =
                                            "${applicationContext.getString(R.string.download_error)} OOM error"
                                    })
                                }
                            }
                        }
                    }
                }
    }

    private fun handleError(task: VideoTaskItem, error: Exception) {
        if (error is YoutubeDL.CanceledException) {
            task.taskState = VideoTaskState.PAUSE
        } else {
            task.taskState = VideoTaskState.ERROR
            task.errorCode = 1
            task.errorMessage = error.message.orEmpty().replace(Regex("WARNING:.+\n"), "").trim()
                .ifEmpty { applicationContext.getString(R.string.download_error) }
        }
        finishWork(task)
    }

    //[download]   0.3% of ~  49.94MiB at  438.62KiB/s ETA 04:41 (frag 2/201)
    private fun parseInfoFromLine(line: String?): LineInfo? {
        if (line == null || !line.startsWith("[download]")) {
            return if (line != null) LineInfo("download", 0.0, 0.0, sourceLine = line) else null
        }

        val parts = line.split(Regex(" +"))
        val percent = parts[1].replace("%", "").trim().toDoubleOrNull() ?: return null

        val totalStrIndex = if (line.contains("~")) 4 else 3
        val totalStr = parts[totalStrIndex]

        val unitMatcher = Regex("\\p{L}").find(totalStr) ?: return null
        val totalValue =
            totalStr.substring(0, unitMatcher.range.first).toDoubleOrNull() ?: return null
        val totalUnit = totalStr.substring(unitMatcher.range.first)
        val totalParsed = LineInfo.parse("$totalValue $totalUnit")

        val fragInfo = parts.last().let {
            if (it.contains(")")) {
                val (downloadedFragStr, totalFragStr) = it.split("/")
                val downloadedFrag = downloadedFragStr.replace("(frag ", "").toIntOrNull()
                val totalFrag = totalFragStr.replace(") ", "").toIntOrNull()
                downloadedFrag to totalFrag
            } else {
                null to null
            }
        }

        return LineInfo(
            "download",
            totalParsed * percent / 100,
            totalParsed,
            fragInfo.first,
            fragInfo.second,
            sourceLine = line
        )
    }

    private class LineInfo(
        val id: String,
        val progress: Double,
        val total: Double,
        val fragDownloaded: Int? = null,
        val fragTotal: Int? = null,
        val sourceLine: String
    ) {
        companion object {
            private const val KB_FACTOR: Long = 1000
            private const val KIB_FACTOR: Long = 1024
            private const val MB_FACTOR = 1000 * KB_FACTOR
            private const val MIB_FACTOR = 1024 * KIB_FACTOR
            private const val GB_FACTOR = 1000 * MB_FACTOR
            private const val GIB_FACTOR = 1024 * MIB_FACTOR

            fun parse(arg0: String): Double {
                val spaceNdx = arg0.indexOf(" ")
                val ret = arg0.substring(0, spaceNdx).toDouble()
                when (arg0.substring(spaceNdx + 1)) {
                    "GB" -> return ret * GB_FACTOR
                    "GiB" -> return ret * GIB_FACTOR
                    "MB" -> return ret * MB_FACTOR
                    "MiB" -> return ret * MIB_FACTOR
                    "KB" -> return ret * KB_FACTOR
                    "KiB" -> return ret * KIB_FACTOR
                    "B" -> return ret
                }
                return (-1).toDouble()
            }
        }

        override fun toString(): String {
            return "${FileUtil.getFileSizeReadable(progress)} / ${
                FileUtil.getFileSizeReadable(
                    total
                )
            }  frag: $fragDownloaded / $fragTotal"
        }
    }

    private fun showProgress(
        taskId: String, name: String, progress: Int, line: String, tmpFile: File, isLive: Boolean
    ) {
        val text = line.replace(tmpFile.toString(), "")

        val taskItem = VideoTaskItem("").also {
            it.setIsLive(isLive)
            it.mId = taskId
            it.fileName = name
            it.taskState = VideoTaskState.DOWNLOADING
            it.percent = progress.toFloat()
            it.lineInfo = text
        }
        val data = notificationsHelper.createNotificationBuilder(taskItem)

        showLongRunningNotificationAsync(data.first, data.second)
    }


    override fun finishWork(item: VideoTaskItem?) {
        synchronized(this) {
            if (getDone() || isStopped) return
            setDone()
        }

        monitorProcessDisposable?.dispose()
        cookieFile?.delete()
        val taskId = inputData.getString(GenericDownloader.Constants.TASK_ID_KEY)
        if (taskId == null || item == null) {
            getContinuation().resume(Result.failure())
            return
        }

        item.mId = taskId
        if (item.fileName.isNullOrBlank()) item.fileName = item.title.orEmpty()
        if (item.taskState == VideoTaskState.ERROR) {
            requestedFormatInfo?.let { format ->
                item.errorMessage = "$format\n${item.errorMessage.orEmpty()}".trimEnd()
            }
        }

        var result = Result.failure()
        try {
            val line = LineInfo(taskId, 0.0, 0.0, sourceLine = item.errorMessage.orEmpty())
            saveProgress(taskId, line, item).blockingFirst(Unit)
            if (item.taskState != VideoTaskState.ERROR) result = Result.success()
            YoutubeDlDownloader.deleteHeadersStringFromSharedPreferences(applicationContext, taskId)
            notificationsHelper.hideNotification(taskId.hashCode())
            showNotificationFinal(taskId.hashCode(), notificationsHelper.createNotificationBuilder(item).second)
        } catch (e: Exception) {
            AppLogger.e("Could not finalize download $taskId: ${e.javaClass.simpleName}")
        } finally {
            getContinuation().resume(result)
        }
    }

    private fun saveProgress(
        taskId: String, line: LineInfo? = null, task: VideoTaskItem
    ): Observable<Unit> {
        if (getDone() && task.taskState == VideoTaskState.DOWNLOADING) {
            AppLogger.d(
                "saveProgress task returned cause DONE!!!"
            )
            return Observable.empty()
        }
        val isBytesNoTouch = line?.total == null || line.total == 0.0
        val iProgressUpdate = task.downloadSize > 0L

        return progressRepository.getProgressInfos().take(1).toObservable()
            .flatMap { progressList ->
                val dbTask = progressList.find { it.id == taskId }

                if (!isBytesNoTouch) {
                    dbTask?.progressTotal = (line?.total ?: task.totalSize).toLong()
                }

                if (task.taskState != VideoTaskState.SUCCESS) {
                    if (!isBytesNoTouch && iProgressUpdate) {
                        dbTask?.progressDownloaded = task.downloadSize
                    }
                } else {
                    // The last progress line may describe a tiny audio fragment before the final merge.
                    dbTask?.progressTotal = task.totalSize
                    dbTask?.progressDownloaded = task.downloadSize
                }

                dbTask?.fragmentsTotal = line?.fragTotal ?: 1
                dbTask?.fragmentsDownloaded = line?.fragDownloaded ?: 0
                dbTask?.downloadStatus = task.taskState

                dbTask?.infoLine = line?.sourceLine ?: ""

                if (line?.id == "LIVE" && dbTask?.isLive != true) {
                    dbTask?.isLive = true
                }

                if (dbTask != null) {
                    if (getDone() && task.taskState == VideoTaskState.DOWNLOADING) {
                        AppLogger.d(
                            "saveProgress task returned cause DONE!!!"
                        )
                    } else {
                        progressRepository.saveProgressInfo(dbTask)
                    }
                }
                Observable.empty()
            }
    }

    private fun deserializeVideoFormat(taskId: String): VideoFormatEntity? {
        // The queue retains the selection if a previous worker cleared its temporary copy.
        val selected = VideoMetadataManager.getVideoInfo(taskId)?.formats?.allFormats()?.firstOrNull()
        if (selected != null) return selected
        return try {
            val encoded = YoutubeDlDownloader.loadHeadersStringFromSharedPreferences(
                applicationContext, taskId
            ) ?: return null
            val data = Base64.decode(YoutubeDlDownloader.decompressString(encoded), Base64.DEFAULT)
            Gson().fromJson(String(data, Charsets.UTF_8), VideoFormatEntity::class.java)
        } catch (_: Exception) {
            null
        }
    }

}
