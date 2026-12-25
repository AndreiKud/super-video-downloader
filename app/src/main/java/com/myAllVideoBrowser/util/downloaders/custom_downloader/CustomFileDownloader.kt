package com.myAllVideoBrowser.util.downloaders.custom_downloader

import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.downloaders.mediaRange
import com.myAllVideoBrowser.util.downloaders.requireMedia
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Date
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.io.IOException

interface DownloadListener {
    fun onSuccess()

    fun onFailure(e: Throwable)

    fun onProgressUpdate(downloadedBytes: Long, totalBytes: Long)

    fun onChunkProgressUpdate(downloadedBytes: Long, allBytesChunk: Long, chunkIndex: Int)

    fun onChunkFailure(e: Throwable, index: CustomFileDownloader.Chunk)
}

class CustomFileDownloader(
    private val url: URL,
    // File is always must be placed in folder with file name without extension
    private val file: File,
    private val threadCount: Int,
    private val headers: Map<String, String>,
    private val client: OkHttpClient,
    private val listener: DownloadListener?,
    private val isForceStreamDownloadMode: Boolean,
) {
    private val executorService: ExecutorService = Executors.newFixedThreadPool(threadCount)
    private val isPaused = AtomicBoolean(false)

    private val isSaved = AtomicBoolean(false)
    private val isCanceled = AtomicBoolean(false)
    private var lastProgressUpdate = AtomicLong(0L)
    private val totalBytesAll = AtomicLong(0L)
    private val totalBytesChunks = AtomicLongArray(threadCount)
    private val copiedBytesChunks = AtomicLongArray(threadCount)
    private val callBackIntervalMin = 1000

    companion object {
        const val PAUSE_ACTION = "PAUSE_ACTION"

        const val STOPPED_AND_SAVE_ACTION = "STOPPED_AND_SAVE_ACTION"

        const val CANCELED_ACTION = "CANCELED_ACTION"

        fun pause(fileToPause: File) {
            if (fileToPause.isDirectory) {
                throw IllegalArgumentException("fileToPause is directory")
            }
            File(fileToPause.parentFile, Helper.PAUSE_FILE_NAME).createNewFile()
        }

        fun pauseByDownloadsFolder(directoryToPause: File) {
            if (!directoryToPause.isDirectory) {
                throw IllegalArgumentException("fileToPause is not dir")
            }
            File(directoryToPause.parentFile, Helper.PAUSE_FILE_NAME).createNewFile()
        }

        fun stopAndSave(fileToSave: File) {
            if (fileToSave.isDirectory) {
                throw IllegalArgumentException("fileToSave is directory")
            }
            val isPaused = Helper.isPaused(fileToSave)
            File(fileToSave.parentFile, Helper.SAVE_FILE_NAME).createNewFile()
            if (isPaused) {
                Helper.unPause(fileToSave)
            }
        }

        fun isPaused(fileToPause: File): Boolean {
            if (fileToPause.isDirectory) {
                throw IllegalArgumentException("fileToPause is directory")
            }
            return Helper.isPaused(fileToPause)
        }

        fun isStoppedAndSave(fileToSave: File): Boolean {
            if (fileToSave.isDirectory) {
                throw IllegalArgumentException("File is directory")
            }

            return Helper.isSave(fileToSave)
        }

        fun cancel(fileToCancel: File) {
            if (fileToCancel.isDirectory) {
                throw IllegalArgumentException("File is directory")
            }

            fileToCancel.parentFile?.deleteRecursively()
        }

        fun cancelByDownloadDirectory(dirToCancel: File) {
            if (!dirToCancel.isDirectory) {
                throw IllegalArgumentException("File is not dir")
            }

            dirToCancel.deleteRecursively()
        }
    }

    // Separate audio and video in the same task may have identical byte ranges.
    private val checkpoints = File(file.parentFile, ".chunks").resolve(file.name)

    private val totalCopiedBytes: Long
        get() {
            var sum = 0L
            for (i in 0..<copiedBytesChunks.length()) {
                val value = copiedBytesChunks.get(i)
                sum += value
            }

            return sum
        }

    fun download() {
        val contentSize = if (threadCount == 1 && isForceStreamDownloadMode) null else rangeSize()
        val randomAccessFile = try {
            RandomAccessFile(file, "rw")
        } catch (e: Throwable) {
            this.onFailure(e)

            return
        }
        val fileChannel = randomAccessFile.channel

        Helper.unPause(file)
        Helper.unStopAndSave(file)

        if (contentSize == null || contentSize < threadCount) {
            try {
                fileChannel.use { downloadRegularStream(it) }
            } catch (e: Exception) {
                this.onFailure(e)
            }
            return
        }

        totalBytesAll.set(contentSize)
        try {
            if (fileChannel.size() > contentSize) fileChannel.truncate(contentSize)
        } catch (e: IOException) {
            fileChannel.close()
            onFailure(e)
            return
        }
        val chunkSize = contentSize / threadCount
        val ranges = (0 until threadCount).map {
            val start = it * chunkSize
            val end = if (it == threadCount - 1) contentSize - 1 else (it + 1) * chunkSize - 1
            start..end
        }

        val chunkFutureMap = mutableMapOf<Chunk, Future<*>>()
        AppLogger.d(
            "Start Downloading: file: $file threadCount: $threadCount ranges: $ranges"
        )
        ranges.forEachIndexed { index, range ->
            chunkFutureMap[Chunk(index, range, chunkSize)] = executorService.submit {
                downloadChunk(range, fileChannel, index * chunkSize, index)
            }
        }

        var allPartsSucceed = true
        chunkFutureMap.forEach { entry ->
            try {
                entry.value.get()
            } catch (e: Throwable) {
                allPartsSucceed = false
                this.onChunkFailure(e, entry.key)
            }
        }

        fileChannel.close()
        val isPausedLocal = isPaused.get() || Helper.isPaused(file)
        val isCanceledLocal = isCanceled.get() || Helper.isCanceled(file)
        val isSavedLocal = isSaved.get() || Helper.isSave(file)

        val complete = allPartsSucceed && totalCopiedBytes == contentSize && file.length() == contentSize
        if (complete && !isPausedLocal && !isCanceledLocal && !isSavedLocal) {
            this.onSuccess()
        } else if (isSavedLocal) {
            AppLogger.d("CHUNKS STOPPED AND SAVE")
            this.onFailure(Exception(STOPPED_AND_SAVE_ACTION))
        } else if (isPausedLocal) {
            AppLogger.d("CHUNKS PAUSED")
            this.onFailure(Exception(PAUSE_ACTION))
        } else if (isCanceledLocal) {
            AppLogger.d("CHUNKS CANCELED")
            this.onFailure(Exception(CANCELED_ACTION))
        } else {
            AppLogger.d("CHUNKS ERROR")
            this.onFailure(Exception("Not All Chunks downloaded, retry"))
        }
    }

    private fun downloadRegularStream(fileChannel: FileChannel) {
        client.newCall(request()).execute().use { res ->
            res.requireMedia()
            val contentLength = res.body.contentLength()
            val buffer = ByteArray(Helper.DOWNLOAD_BUFFER_SIZE)
            totalBytesAll.set(contentLength)
            totalBytesChunks[0] = contentLength
            copiedBytesChunks[0] = 0L
            var copied = 0L
            // A server without byte ranges cannot safely resume an older partial file.
            fileChannel.truncate(0)
            checkpoints.listFiles()?.forEach { it.delete() }
            val input = res.body.byteStream()
            while (!isSaved.get() && !isPaused.get() && !isCanceled.get()) {
                val count = input.read(buffer)
                if (count < 0) break
                fileChannel.writeFully(ByteBuffer.wrap(buffer, 0, count), copied)
                copied += count
                copiedBytesChunks[0] = copied
                onProgressUpdate(copied, contentLength)
            }
            checkInterruption()
            val expected = if (res.code == 206) res.header("Content-Range")?.substringAfterLast('/')
                ?.toLongOrNull() ?: contentLength else contentLength
            if (copied == 0L || (expected >= 0 && copied != expected)) {
                throw IOException("Incomplete media file")
            }
        }
        onSuccess()
    }

    private fun checkInterruption() {
        if (isPaused.get() || Helper.isPaused(file)) throw IOException(PAUSE_ACTION)
        if (isSaved.get() || Helper.isSave(file)) throw IOException(STOPPED_AND_SAVE_ACTION)
        if (isCanceled.get() || Helper.isCanceled(file)) throw IOException(CANCELED_ACTION)
    }

    private fun FileChannel.writeFully(buffer: ByteBuffer, offset: Long) {
        var position = offset
        while (buffer.hasRemaining()) {
            val written = write(buffer, position)
            if (written <= 0) throw IOException("Failed to write media data")
            position += written
        }
    }

    private fun onSuccess() {
        executorService.shutdown()

        AppLogger.d("DOWNLOAD SUCCESS: $file")

        listener?.onSuccess()
    }

    private fun onFailure(e: Throwable) {
        executorService.shutdown()

        AppLogger.e("Task Download Failed $e")

        if (e.message == CANCELED_ACTION) {
            val downloadDir = file.parentFile
            if (downloadDir?.exists() == true && downloadDir.isDirectory) {
                downloadDir.deleteRecursively()
            }
        }


        listener?.onFailure(e)
    }

    private fun onProgressUpdate(downloadedBytes: Long, totalBytes: Long) {
        val time = Date().time
        if (time - lastProgressUpdate.get() >= callBackIntervalMin) {
            isPaused.set(Helper.isPaused(file))
            isCanceled.set(Helper.isCanceled(file))
            isSaved.set(Helper.isSave(file))

            lastProgressUpdate.set(time)
            listener?.onProgressUpdate(downloadedBytes, totalBytes)
        }
    }

    private fun onChunkProgressUpdate(downloadedBytes: Long, allBytes: Long, chunkIndex: Int) {
        copiedBytesChunks[chunkIndex] = downloadedBytes

        onProgressUpdate(totalCopiedBytes, totalBytesAll.get())

        listener?.onChunkProgressUpdate(downloadedBytes, allBytes, chunkIndex)
    }

    private fun onChunkFailure(e: Throwable, index: Chunk) {
        AppLogger.e("Chunk $index Download Failed")
        e.printStackTrace()
        listener?.onChunkFailure(e, index)
    }

    private fun downloadChunk(
        range: LongRange, fileChannel: FileChannel, offset: Long, chunkIndex: Int
    ) {
        val total = totalBytesAll.get()
        val expected = range.last - range.first + 1
        // Chunk boundaries can change if the user adjusts parallelism before resuming.
        checkpoints.mkdirs()
        val chunkFile = File(checkpoints, "${total}_${range.first}_${range.last}")
        val saved = if (chunkFile.isFile) chunkFile.readText().trim().toLongOrNull() else null
        var copied = saved?.takeIf { it in 0..expected && offset + it <= fileChannel.size() } ?: 0L
        copiedBytesChunks[chunkIndex] = copied
        totalBytesChunks[chunkIndex] = expected
        if (copied == expected) return

        val remaining = (range.first + copied)..range.last
        client.newCall(request(remaining)).execute().use { response ->
            response.requireMedia(remaining, total)
            val buffer = ByteArray(Helper.DOWNLOAD_BUFFER_SIZE)
            val input = response.body.byteStream()
            RandomAccessFile(chunkFile, "rw").channel.use { checkpoint ->
                checkpoint.truncate(0)
                while (!isSaved.get() && !isPaused.get() && !isCanceled.get()) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > expected - copied) {
                        checkpoint.truncate(0)
                        throw IOException("Oversized byte range")
                    }
                    fileChannel.writeFully(ByteBuffer.wrap(buffer, 0, count), offset + copied)
                    copied += count
                    checkpoint.writeFully(ByteBuffer.wrap(copied.toString().toByteArray()), 0)
                    onChunkProgressUpdate(copied, expected, chunkIndex)
                }
                checkInterruption()
                if (copied != expected) throw IOException("Incomplete byte range")
            }
        }
    }

    private fun request(range: LongRange? = null): Request =
        Request.Builder().url(url).headers(headers.toHeaders()).mediaRange(range).build()

    private fun rangeSize(): Long? {
        val probe = 0L..0L
        return try {
            client.newCall(request(probe)).execute().use { response ->
                response.requireMedia(probe)
                response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            }
        } catch (_: IOException) {
            // Some CDNs reject Range but serve the complete file normally.
            null
        }
    }

    data class Chunk(val chunkIndex: Int, val range: LongRange, val chunkSize: Long) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as Chunk

            if (chunkIndex != other.chunkIndex) return false
            if (range != other.range) return false
            if (chunkSize != other.chunkSize) return false

            return true
        }

        override fun hashCode(): Int {
            var result = chunkIndex
            result = 31 * result + range.hashCode()
            result = 31 * result + chunkSize.hashCode()
            return result
        }
    }

    private object Helper {
        const val PAUSE_FILE_NAME = "pause"

        const val CANCEL_FILE_NAME = "cancel"

        const val SAVE_FILE_NAME = "save"

        const val DOWNLOAD_BUFFER_SIZE = 32 * 1024

        fun unPause(fileToUnStop: File) {
            File(fileToUnStop.parentFile, PAUSE_FILE_NAME).delete()
        }

        fun unStopAndSave(fileToUnStop: File) {
            File(fileToUnStop.parentFile, SAVE_FILE_NAME).delete()
        }

        fun isPaused(fileToCheck: File): Boolean {
            return File(
                fileToCheck.parentFile, PAUSE_FILE_NAME
            ).exists()
        }

        fun isSave(fileToCheck: File): Boolean {
            return File(
                fileToCheck.parentFile, SAVE_FILE_NAME
            ).exists()
        }

        fun isCanceled(fileToCheck: File): Boolean {
            return !(fileToCheck.parentFile?.exists() ?: false) || File(
                fileToCheck.parentFile, CANCEL_FILE_NAME
            ).exists()
        }
    }
}
