package com.myAllVideoBrowser.util.downloaders

import android.media.MediaExtractor
import android.media.MediaFormat
import com.antonkarpenko.ffmpegkit.FFprobeKit
import com.antonkarpenko.ffmpegkit.ReturnCode
import java.io.File
import java.util.concurrent.TimeUnit

internal enum class RequiredTracks { VIDEO, AUDIO, BOTH }

internal fun File.hasPlayableSamples(required: RequiredTracks, durationMs: Long? = null): Boolean {
    if (!isFile || length() == 0L) return false
    if (hasPlatformSamples(required, durationMs)) return true
    // Android extractors can reject valid VP9 MP4 and fragmented streams that the player supports.
    return when (required) {
        RequiredTracks.VIDEO -> probePackets("V:0", durationMs)
        RequiredTracks.AUDIO -> probePackets("a:0", null)
        RequiredTracks.BOTH -> probePackets("V:0", durationMs) && probePackets("a:0", null)
    }
}

private fun File.probePackets(stream: String, durationMs: Long?): Boolean {
    val midpoint = durationMs?.takeIf { it > 30_000 }?.div(2000.0)
    val intervals = if (midpoint == null) "%+#32" else "%+#32,$midpoint%+#32"
    return try {
        // Require actual packets, not just stream headers in a DASH initialization fragment.
        val session = FFprobeKit.executeWithArguments(arrayOf(
            "-v", "error", "-protocol_whitelist", "file",
            "-format_whitelist", "mov,matroska,webm,mp3,mpegts,flv,ogg,aac",
            "-select_streams", stream, "-read_intervals", intervals,
            "-show_entries", "packet=pts_time,size,flags", "-of", "compact=p=0:nk=0",
            "-i", absolutePath
        ))
        if (!ReturnCode.isSuccess(session.returnCode)) return false
        session.output.orEmpty().lineSequence().any { line ->
            val packet = line.split('|').associate { it.substringBefore('=') to it.substringAfter('=') }
            val size = packet["size"]?.toLongOrNull() ?: return@any false
            val time = packet["pts_time"]?.toDoubleOrNull() ?: 0.0
            size > 0 && 'C' !in packet["flags"].orEmpty() && (midpoint == null || time >= midpoint / 2)
        }
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }
}

private fun File.hasPlatformSamples(required: RequiredTracks, durationMs: Long?): Boolean {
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
                // Some fragmented files can be read from the start but have no seek index.
                if (extractor.sampleTrackIndex != index) extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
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
