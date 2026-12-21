package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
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
    private data class Sample(val url: HttpUrl, val data: ByteArray)

    suspend fun inspect(format: VideoFormatEntity, page: String): VideoFormatEntity? {
        val url = (format.videoOnlyUrl ?: format.url)?.toHttpUrlOrNull() ?: return null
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
            MediaKind.HLS -> {
                val playlist = HlsPlaylistParser().parse(first.url.toString().toUri(), first.data.inputStream())
                    as? HlsMediaPlaylist ?: return null
                val segment = playlist.segments.firstOrNull { !it.hasGapTag } ?: return null
                val part = segment.initializationSegment ?: segment
                if (part.fullSegmentEncryptionKeyUri != null || part.drmInitData != null) return null
                val target = first.url.resolve(part.url) ?: return null
                val bytes = sample(request.forPart(target), part.byteRangeOffset, part.byteRangeLength)
                bytes?.let { extract(it) }
            }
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
            else -> extract(first)
        } ?: return null
        if (track.height <= 0) return null
        return format.copy(
            width = track.width.coerceAtLeast(0),
            height = track.height,
            vcodec = format.vcodec.knownValue() ?: track.codecs ?: track.sampleMimeType?.substringAfter('/')
        )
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
                    Sample(response.request.url, response.peekBody(limit).bytes())
                }
            })
        }
    }

    private fun extract(sample: Sample): Format? {
        val extractors = DefaultExtractorsFactory().setTsExtractorMode(TsExtractor.MODE_HLS)
            .createExtractors(sample.url.toString().toUri(), emptyMap())
        val stream = sample.data.inputStream()
        val input = DefaultExtractorInput(stream::read, 0, C.LENGTH_UNSET.toLong())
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
            repeat(512) {
                val result = extractor.read(input, position)
                if (video != null || result != Extractor.RESULT_CONTINUE) return video
            }
            return video
        } finally {
            extractors.forEach { it.release() }
        }
    }
}
