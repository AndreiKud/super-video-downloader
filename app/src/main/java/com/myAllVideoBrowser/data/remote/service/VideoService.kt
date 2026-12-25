package com.myAllVideoBrowser.data.remote.service

import com.myAllVideoBrowser.data.local.model.Proxy
import com.myAllVideoBrowser.data.local.model.VideoInfoWrapper
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.ui.main.home.browser.CustomWebViewClient
import com.myAllVideoBrowser.util.CookieUtils
import com.myAllVideoBrowser.util.proxy_utils.CustomProxyController
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.DetectionLogger
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import okhttp3.Request
import org.json.JSONObject
import java.util.*
import kotlin.text.lowercase

// Use an independent process ID so leaving a page cannot cancel a download.
class DetectionProcess {
    val id = "detect-" + UUID.randomUUID()
    @Volatile var cancelled = false
        private set

    fun cancel() {
        cancelled = true
        java.util.concurrent.ForkJoinPool.commonPool().execute {
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        }
    }
}

interface VideoService {
    fun getVideoInfo(
        url: Request,
        isM3u8: Boolean = false,
        isMpd: Boolean = false,
        isAudioCheck: Boolean
    ): VideoInfoWrapper?
}

open class VideoServiceLocal(
    private val proxyController: CustomProxyController
) : VideoService {
    companion object {
        const val MP4_EXT = "mp4"
        private const val FACEBOOK_HOST = ".facebook."
        private const val COOKIE_HEADER = "Cookie"
    }

    override fun getVideoInfo(
        url: Request,
        isM3u8: Boolean,
        isMpd: Boolean,
        isAudioCheck: Boolean
    ): VideoInfoWrapper? {
        if (CustomWebViewClient.isBotChallengeOrCaptcha(url.url.toString())) {
            return null
        }

        val urlType = if (isM3u8) {
            "M3U8/MPD"
        } else {
            "URL"
        }
        DetectionLogger.log("YOUTUBE-DLP $urlType", "START", url.url.toString())
        AppLogger.d("Getting video info for ${url.url.host}")

        var result: VideoInfoWrapper? = null

        try {
            result = handleYoutubeDlUrl(url, isM3u8 || isMpd, isAudioCheck)
        } catch (e: Throwable) {
            DetectionLogger.log(
                "YOUTUBE-DLP $urlType",
                "FAILED",
                url.url.toString(),
                e.message ?: "unknown"
            )
            AppLogger.d("YoutubeDL Error: $e")
        }
        if (result != null) {
            DetectionLogger.log("YOUTUBE-DLP $urlType", "SUCCESS", url.url.toString())
        }

        return result
    }

    private fun handleYoutubeDlUrl(
        url: Request,
        isM3u8OrMpd: Boolean = false,
        isAudioCheck: Boolean
    ): VideoInfoWrapper {
        val originalUrl =
            url.url.toString().replace(Regex("&feature=youtu.be|#bottom-sheet"), "").trim()
        val request = YoutubeDLRequest(originalUrl)

        request.addOption("--dump-json")
        request.addOption("--no-playlist")
        request.addOption("--socket-timeout", "12")

        url.headers.forEach { (name, value) ->
            if (!name.equals(COOKIE_HEADER, ignoreCase = true)) {
                request.addOption("--add-header", "$name:${value}")
            }
        }

        val currentProxy = proxyController.getCurrentRunningProxy()
        if (currentProxy != Proxy.noProxy()) {
            attachProxyToRequest(request, currentProxy)
        }

        val tmpCookieFile = CookieUtils.addCookiesToRequest(originalUrl, request)

        try {
            val process = url.tag(DetectionProcess::class.java)
            if (process?.cancelled == true) throw java.util.concurrent.CancellationException()
            val response = YoutubeDL.getInstance().execute(request, process?.id)
            val jsonStr = response.out

            val json = JSONObject(jsonStr)

            val videoTitle = json.optString("title", "no title")
            val videoDuration = json.optLong("duration", 0L)
            val videoThumbnail = json.optString("thumbnail", "")
            val videoExt = json.optString("ext", MP4_EXT)
            val isLiveStream = json.optBoolean("is_live")

            val formats = mutableListOf<VideoFormatEntity>()
            val formatsArray = json.optJSONArray("formats")

            if (formatsArray != null) {
                for (i in 0 until formatsArray.length()) {
                    val f = formatsArray.getJSONObject(i)

                    // Extract localization (language)
                    val lang = f.optString("language", "").replace("null", "")
                    val formatNote = f.optString("format_note", "").takeUnless { it == "null" }.orEmpty()

                    // Create localization label: "original [en]" or just "[en]"
                    val localizedNote = when {
                        lang.isNotBlank() && !formatNote.isNullOrBlank() -> "$formatNote [$lang]"
                        lang.isNotBlank() -> "[$lang]"
                        else -> formatNote
                    }

                    val vcodec = f.optString("vcodec").takeUnless { it.isBlank() || it == "null" }
                    val acodec = f.optString("acodec").takeUnless { it.isBlank() || it == "null" }
                    val size = f.optString("resolution").lowercase().split('x')
                    if (vcodec == "none" && acodec == "none") continue

                    val protocol = f.optString("protocol")
                    val note = localizedNote.ifBlank {
                        if (protocol.startsWith("http_dash_segments")) {
                            if (vcodec == "none") "DASH audio" else "DASH video"
                        } else ""
                    }
                    val mediaHeaders = url.headers.newBuilder()
                    f.optJSONObject("http_headers")?.let { headers ->
                        for (name in headers.keys()) {
                            if (name.lowercase() in setOf("user-agent", "referer", "origin", "accept-language")) {
                                headers.optString(name).takeIf { it.isNotBlank() }?.let { mediaHeaders.set(name, it) }
                            }
                        }
                    }
                    val entity = VideoFormatEntity(
                        formatId = f.optString("format_id"),
                        format = f.optString("format"),
                        formatNote = note,
                        url = f.optString("url"),
                        ext = f.optString("ext"),
                        vcodec = vcodec,
                        acodec = acodec,
                        width = f.optInt("width").takeIf { it > 0 }
                            ?: size.takeIf { it.size == 2 }?.first()?.toIntOrNull() ?: 0,
                        height = f.optInt("height").takeIf { it > 0 }
                            ?: size.last().removeSuffix("p").toIntOrNull() ?: 0,
                        fps = f.optInt("fps", 0),
                        asr = f.optDouble("asr", 0.0).toInt(),
                        tbr = f.optDouble("tbr", 0.0).toInt(),
                        abr = f.optDouble("abr", 0.0).toInt(),
                        fileSize = f.optLong("filesize", 0L),
                        fileSizeApproximate = f.optLong("filesize_approx", 0L),
                        bitrate = f.optDouble("vbr", 0.0).takeIf { it > 0 }?.let { (it * 1000).toLong() },
                        duration = videoDuration * 1000,
                        protocol = protocol,
                        manifestUrl = f.optString("manifest_url").takeIf { it.startsWith("http") },
                        httpHeaders = mediaHeaders.build().toMap()
                    )
                    formats.add(entity)
                }
            }

            val filtered = if (originalUrl.contains(FACEBOOK_HOST)) {
                formats.filter {
                    it.formatId?.lowercase(Locale.ROOT)?.contains(Regex("hd|sd")) == true
                }
            } else {
                emptyList()
            }

            val listFormats = VideFormatEntityList(filtered.ifEmpty {
                if (isAudioCheck) {
                    formats
                } else {
                    formats.filter { it.vcodec != "none" }
                }
            })

            return VideoInfoWrapper(
                VideoInfo(
                    title = videoTitle,
                    formats = listFormats
                ).apply {
                    ext = videoExt
                    thumbnail = videoThumbnail
                    duration = videoDuration * 1000 // Convert to millis
                    this.originalUrl = originalUrl
                    downloadUrls = if (isM3u8OrMpd) emptyList() else listOf(
                        url.newBuilder().tag(DetectionProcess::class.java, null).build()
                    )
                    isRegularDownload = false
                    isLive = isLiveStream
                }
            )
        } catch (e: Throwable) {
            throw e
        } finally {
            tmpCookieFile?.delete()
        }
    }

    private fun attachProxyToRequest(request: YoutubeDLRequest, currentProxy: Proxy) {
        val user = proxyController.getProxyCredentials().first
        val password = proxyController.getProxyCredentials().second
        if (user.isNotEmpty() && password.isNotEmpty()) {
            request.addOption(
                "--proxy", "http://${user}:${password}@${currentProxy.host}:${currentProxy.port}"
            )
        } else {
            request.addOption(
                "--proxy", "${currentProxy.host}:${currentProxy.port}"
            )
        }
    }
}
