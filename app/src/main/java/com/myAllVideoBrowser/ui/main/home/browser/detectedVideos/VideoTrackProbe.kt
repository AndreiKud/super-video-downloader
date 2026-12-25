package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.TsExtractor
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.util.knownValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import javax.inject.Inject

@OptIn(UnstableApi::class)
class VideoTrackProbe @Inject constructor(private val probe: MediaProbe) {
    private data class Sample(val url: HttpUrl, val data: ByteArray, val totalBytes: Long)

    suspend fun inspect(format: VideoFormatEntity, page: String): VideoFormatEntity? {
        val url = (format.videoOnlyUrl.knownValue() ?: format.url)?.toHttpUrlOrNull() ?: return null
        val origin = page.toHttpUrlOrNull()
        val request = Request.Builder().url(url).apply {
            for ((name, value) in format.httpHeaders.orEmpty()) {
                when (name.lowercase()) {
                    "user-agent", "referer", "origin", "accept", "accept-language" -> header(name, value)
                    "cookie", "authorization" -> if (origin != null && url.sameOrigin(origin)) {
                        header(name, value)
                    }
                }
            }
        }.build()
        val first = sample(request) ?: return null
        val prefix = first.data.decodeToString(0, minOf(first.data.size, 2048))
        val track = when (MediaProbe.manifestKind(prefix)) {
            MediaKind.HLS -> return inspectPlaylist(format, request, first)
            MediaKind.DASH -> {
                val manifest = DashManifestParser().parse(first.url.toString().toUri(), first.data.inputStream())
                if (manifest.periodCount == 0) return null
                val videos = manifest.getPeriod(0).adaptationSets.filter { it.type == C.TRACK_TYPE_VIDEO }
                    .flatMap { it.representations }
                val rep = videos.singleOrNull { it.format.id == format.formatId }
                    ?: videos.singleOrNull { it.format.bitrate.toLong() == format.bitrate }
                    ?: videos.singleOrNull() ?: return null
                if (rep.format.height > 0) rep.format else {
                    val init = rep.initializationUri ?: return null
                    val base = rep.baseUrls.firstOrNull()?.url ?: return null
                    val target = init.resolveUriString(base).toHttpUrlOrNull() ?: return null
                    sample(request.forPart(target), init.start, init.length)?.let { extract(it) }
                }
            }
            else -> extract(first, request) ?: return first.totalBytes.takeIf {
                it > 0 && format.fileSize <= 0 && format.fileSizeApproximate <= 0 &&
                    (format.duration ?: 0) > 0
            }?.let { format.copy(fileSize = it) }
        } ?: return null
        return format.withTrack(track)
    }

    private fun VideoFormatEntity.withTrack(track: Format): VideoFormatEntity? {
        if (track.height <= 0) return null
        return copy(
            width = track.width.coerceAtLeast(0),
            height = track.height,
            vcodec = vcodec.knownValue() ?: track.codecs
                ?: track.sampleMimeType?.substringAfter('/')?.removePrefix("x-vnd.on2.")
        )
    }

    private suspend fun inspectPlaylist(
        format: VideoFormatEntity, request: Request, first: Sample
    ): VideoFormatEntity? {
        fun parse(sample: Sample) = HlsPlaylistParser().parse(
            sample.url.toString().toUri(), sample.data.inputStream()
        )
        var source = first
        var headers = request.forPart(source.url)
        val playlist = when (val parsed = parse(first)) {
            is HlsMediaPlaylist -> parsed
            is HlsMultivariantPlaylist -> {
                // A shared master must not assign the highest quality to every card.
                val variant = parsed.variants.singleOrNull()
                    ?: parsed.variants.singleOrNull {
                        it.format.bitrate > 0 && it.format.bitrate.toLong() == format.bitrate
                    } ?: return null
                format.withTrack(variant.format)?.let { return it }
                val child = variant.url.toString().toHttpUrlOrNull() ?: return null
                headers = headers.forPart(child)
                source = sample(headers) ?: return null
                parse(source) as? HlsMediaPlaylist ?: return null
            }
            else -> return null
        }
        val segment = playlist.segments.firstOrNull { !it.hasGapTag && it.durationUs > 0 }
            ?: return null
        val part = segment.initializationSegment ?: segment
        val target = source.url.resolve(part.url) ?: return null
        if (part.drmInitData != null) return null
        val canEstimate = format.tbr <= 0 && (format.bitrate ?: 0) <= 0
        val encrypted = part.fullSegmentEncryptionKeyUri != null
        if (encrypted && !canEstimate) return null
        val bytes = sample(
            headers.forPart(target), part.byteRangeOffset,
            if (encrypted) 1L else part.byteRangeLength
        )
        if (!encrypted && bytes != null) extract(bytes)?.let { return format.withTrack(it) }

        // A byte range belongs to one segment, while Content-Range can cover the entire movie.
        if (!canEstimate) return null
        val size = when {
            segment.byteRangeLength > 0 -> segment.byteRangeLength
            part === segment -> bytes?.totalBytes ?: return null
            else -> {
                val url = source.url.resolve(segment.url) ?: return null
                sample(headers.forPart(url), length = 1)?.totalBytes ?: return null
            }
        }
        if (size <= 0) return null
        return format.copy(bitrate = (size * 8_000_000.0 / segment.durationUs).toLong())
    }

    private fun HttpUrl.sameOrigin(other: HttpUrl) =
        scheme == other.scheme && host == other.host && port == other.port

    private fun Request.forPart(target: HttpUrl) = newBuilder().url(target).apply {
        if (!this@forPart.url.sameOrigin(target)) {
            removeHeader("Cookie")
            removeHeader("Authorization")
        }
    }.build()

    // Cap reads even when the server ignores Range or the stream has no end.
    private suspend fun sample(request: Request, offset: Long = 0, length: Long = -1): Sample? {
        currentCoroutineContext().ensureActive()
        val limit = minOf(length.takeIf { it > 0 } ?: Long.MAX_VALUE, 256L * 1024)
        val start = offset.coerceAtLeast(0)
        if (start > Long.MAX_VALUE - limit) return null
        val call = probe.newCall(request, "bytes=$start-${start + limit - 1}")
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching {
                call.execute().use { response ->
                    if (!response.isSuccessful || (start > 0 && response.code != 206)) return@use null
                    val range = response.header("Content-Range")
                    if (response.code == 206 && !range?.substringBefore('-').equals("bytes $start", true)) {
                        return@use null
                    }
                    val total = if (response.code == 206) {
                        range?.substringAfterLast('/')?.toLongOrNull()
                    } else response.body.contentLength()
                    val data = response.peekBody(limit).bytes()
                    if (data.isEmpty() || response.header("Content-Type")?.startsWith("text/html", true) == true) {
                        return@use null
                    }
                    Sample(response.request.url, data, total ?: C.LENGTH_UNSET.toLong())
                }
            })
        }
    }

    private suspend fun extract(sample: Sample, request: Request? = null): Format? {
        val extractors = DefaultExtractorsFactory().setTsExtractorMode(TsExtractor.MODE_HLS)
            .createExtractors(sample.url.toString().toUri(), emptyMap())
        val length = if (request != null) sample.totalBytes else C.LENGTH_UNSET.toLong()
        var input = DefaultExtractorInput(sample.data.inputStream()::read, 0, length)
        try {
            val extractor = extractors.firstOrNull {
                try {
                    it.sniff(input)
                } catch (_: IOException) {
                    false
                } finally {
                    input.resetPeekPosition()
                }
            } ?: return null
            var video: Format? = null
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    if (type != C.TRACK_TYPE_VIDEO) return DiscardingTrackOutput()
                    return object : ForwardingTrackOutput(DiscardingTrackOutput()) {
                        override fun format(format: Format) {
                            if (format.height > 0) video = format
                        }
                    }
                }
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            })
            val position = PositionHolder()
            var followedSeek = false
            repeat(512) {
                val result = extractor.read(input, position)
                if (video != null || result == Extractor.RESULT_END_OF_INPUT) return video
                if (result == Extractor.RESULT_SEEK) {
                    // MP4 can place its track metadata after the media payload.
                    val offset = position.position
                    if (request == null || followedSeek || offset <= 0 ||
                        (length > 0 && offset >= length)) return null
                    followedSeek = true
                    val next = sample(request, offset) ?: return null
                    input = DefaultExtractorInput(next.data.inputStream()::read, offset, length)
                }
            }
            return video
        } catch (_: IOException) {
            // A capped sample can end inside a frame. Its total size is still useful.
            return null
        } finally {
            extractors.forEach { it.release() }
        }
    }
}
