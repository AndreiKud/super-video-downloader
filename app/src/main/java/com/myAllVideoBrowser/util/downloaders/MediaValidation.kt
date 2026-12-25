package com.myAllVideoBrowser.util.downloaders

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.util.concurrent.TimeUnit

internal enum class RequiredTracks { VIDEO, AUDIO, BOTH }

internal fun File.hasPlayableSamples(required: RequiredTracks, durationMs: Long? = null): Boolean {
    if (!isFile || length() == 0L) return false
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(absolutePath)
        // An initialization segment can advertise tracks without containing media samples.
        fun hasSamples(prefix: String): Boolean {
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
            } ?: return false
            extractor.selectTrack(index)
            return try {
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                if (extractor.sampleTrackIndex != index) return false
                if (prefix == "video/" && durationMs != null && durationMs > 30_000) {
                    val durationUs = TimeUnit.MILLISECONDS.toMicros(durationMs)
                    extractor.seekTo(durationUs / 2, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    if (extractor.sampleTime < durationUs / 4) return false
                }
                extractor.sampleTrackIndex == index
            } finally {
                extractor.unselectTrack(index)
            }
        }
        when (required) {
            RequiredTracks.AUDIO -> hasSamples("audio/")
            RequiredTracks.VIDEO -> hasSamples("video/")
            RequiredTracks.BOTH -> hasSamples("video/") && hasSamples("audio/")
        }
    } catch (_: Exception) {
        false
    } finally {
        extractor.release()
    }
}

// Direct downloads can also be formats that Android's MediaExtractor cannot open.
internal fun File.isMp4OrWebM(): Boolean {
    val header = ByteArray(8)
    if (inputStream().use { it.read(header) } < header.size) return false
    return header.decodeToString(4, 8) == "ftyp" ||
        header.copyOfRange(0, 4).contentEquals(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte()))
}
