package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import androidx.webkit.WebViewFeature
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.remote.service.DetectionProcess
import com.myAllVideoBrowser.data.repository.VideoRepository
import com.myAllVideoBrowser.ui.main.base.BaseViewModel
import com.myAllVideoBrowser.ui.main.home.browser.BrowserFragment
import com.myAllVideoBrowser.ui.main.home.browser.CustomWebViewClient
import com.myAllVideoBrowser.ui.main.home.browser.webTab.WebTabViewModel
import com.myAllVideoBrowser.ui.main.settings.SettingsViewModel
import com.myAllVideoBrowser.util.DetectionLogger
import com.myAllVideoBrowser.util.SingleLiveEvent
import com.myAllVideoBrowser.util.get
import com.myAllVideoBrowser.util.knownValue
import com.myAllVideoBrowser.util.reportedHeight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import javax.inject.Inject

class VideoDetectionTabViewModel @Inject constructor(
    private val videoRepository: VideoRepository,
    private val trackProbe: VideoTrackProbe,
    private val probe: MediaProbe
) : BaseViewModel() {
    companion object {
        private const val MAX_DETECTED_COUNT = 10
        // Page extraction must not queue behind a site's media segments.
        private val pages = Dispatchers.IO.limitedParallelism(2)
        private val playlists = Dispatchers.IO.limitedParallelism(2)
        private val resources = Dispatchers.IO.limitedParallelism(4)
        private val media = Dispatchers.IO.limitedParallelism(4)
        private val metadata = Dispatchers.IO.limitedParallelism(2)
    }

    var webTabModel: WebTabViewModel? = null
    lateinit var settingsModel: SettingsViewModel
    val showDetectedVideosEvent = SingleLiveEvent<Void?>()
    private val _autoOpenReady = MutableLiveData(false)
    val autoOpenReady: LiveData<Boolean> = _autoOpenReady
    private var opened = false
    private var openJob: Job? = null
    private val _detectedVideosList = MutableLiveData(emptySet<VideoInfo>())
    val detectedVideosList: LiveData<Set<VideoInfo>> = _detectedVideosList
    private val icon = MutableLiveData(R.drawable.refresh_24px)
    val checking = MutableLiveData(false)
    fun getDownloadBtnIcon(): LiveData<Int> = icon

    private val _selectedFormats = MutableLiveData<Map<String, String>>(emptyMap())
    val selectedFormats: LiveData<Map<String, String>> = _selectedFormats
    private val _formatsTitles = MutableLiveData<Map<String, String>>(emptyMap())
    val formatsTitles: LiveData<Map<String, String>> = _formatsTitles
    private val manualSelections = mutableSetOf<String>()

    fun selectFormat(videoId: String, formatId: String, manual: Boolean = false) {
        if (manual) manualSelections.add(videoId)
        if (_selectedFormats.value?.get(videoId) != formatId) {
            _selectedFormats.value = _selectedFormats.value.orEmpty() + (videoId to formatId)
        }
    }

    fun manualSelection(videoId: String): String? =
        _selectedFormats.value?.get(videoId)?.takeIf { videoId in manualSelections }

    fun setFormatsTitles(titles: Map<String, String>) { _formatsTitles.value = titles }

    private data class Check(val job: Job, val visible: Boolean)
    private val checks = mutableMapOf<String, Check>()
    private val trackDetails = mutableMapOf<String, Deferred<VideoFormatEntity?>>()
    private val resolved = linkedSetOf<String>()
    @Volatile private var generation = 0L
    @Volatile private var pageUrl = ""

    override fun start() = updateButton()
    override fun stop() = cancelAllCheckJobs()

    fun markResultsOpened() {
        opened = true
        openJob?.cancel()
        openJob = null
        _autoOpenReady.value = false
    }

    fun cancelAllCheckJobs() {
        generation++
        markResultsOpened()
        val pending = checks.values.toList()
        checks.clear()
        resolved.clear()
        pending.forEach { it.job.cancel() }
        trackDetails.values.forEach { it.cancel() }
        trackDetails.clear()
        updateButton()
    }

    suspend fun resolveTrack(video: VideoInfo, format: VideoFormatEntity): VideoFormatEntity? {
        if (_detectedVideosList.value.orEmpty().none { it.id == video.id }) return null
        val pending = trackDetails.getOrPut(format.id) {
            viewModelScope.async(metadata) {
                try {
                    withTimeoutOrNull(6_000) { trackProbe.inspect(format, video.originalUrl) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A partial or inaccessible stream still has a useful bitrate estimate.
                    null
                }
            }
        }
        val result = pending.await()
        // A transient failure should not disable detection when the card is opened again.
        if (result == null && trackDetails[format.id] === pending) {
            trackDetails.remove(format.id)
        }
        return result
    }

    private fun updateButton() {
        val busy = checks.values.any { it.visible }
        val next = when {
            !_detectedVideosList.value.isNullOrEmpty() -> R.drawable.ic_download_24dp
            busy -> R.drawable.invisible_24px
            else -> R.drawable.refresh_24px
        }
        if (checking.value != busy) checking.value = busy
        if (icon.value != next) icon.value = next
        if (busy) {
            openJob?.cancel()
            openJob = null
            if (_autoOpenReady.value == true) _autoOpenReady.value = false
        } else if (!opened && openJob == null && !_detectedVideosList.value.isNullOrEmpty() &&
            settingsModel.autoOpenResults.value == true
        ) {
            // Let related requests settle without waiting for unrelated background probes.
            openJob = viewModelScope.launch {
                delay(300)
                _autoOpenReady.value = true
            }
        }
    }

    // Only the main dispatcher mutates jobs, results and the associated button state.
    private fun schedule(
        key: String, visible: Boolean = true, page: Long = generation,
        action: suspend () -> Boolean
    ) {
        viewModelScope.launch {
            if (page != generation || key in checks || key in resolved) return@launch
            val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (action() && generation == page) {
                        resolved.add(key)
                        if (resolved.size > 128) resolved.remove(resolved.first())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val host = key.substringAfter(':').toHttpUrlOrNull()?.host.orEmpty()
                    DetectionLogger.log("DETECTION", "ERROR", host, e.javaClass.simpleName)
                } finally {
                    if (generation == page) {
                        checks.remove(key)
                        updateButton()
                    }
                }
            }
            checks[key] = Check(job, visible)
            updateButton()
            job.start()
        }
    }

    fun showVideoInfo() {
        if (!_detectedVideosList.value.isNullOrEmpty()) {
            showDetectedVideosEvent.call()
        } else if (checking.value != true) {
            val url = webTabModel?.tabUrlInput?.get() ?: return
            onReloadPage(url, webTabModel?.userAgent?.get() ?: BrowserFragment.MOBILE_USER_AGENT)
        }
    }

    fun onStartPage(url: String, userAgent: String) {
        if (url != pageUrl) onReloadPage(url, userAgent)
    }

    fun onReloadPage(url: String, userAgent: String) {
        cancelAllCheckJobs()
        opened = false
        pageUrl = url
        _detectedVideosList.value = emptySet()
        _selectedFormats.value = emptyMap()
        _formatsTitles.value = emptyMap()
        manualSelections.clear()
        updateButton()
        val address = url.toHttpUrlOrNull() ?: return
        if (!settingsModel.getIsFindVideoByUrl().get() ||
            CustomWebViewClient.isBotChallengeOrCaptcha(url)) return
        val request = Request.Builder().url(address)
            .header("Referer", address.newBuilder().encodedPath("/").query(null).fragment(null).build().toString())
            .header("User-Agent", userAgent).build()
        if (MediaProbe.hint(address) != null) {
            schedule("resource:$address") {
                val direct = try {
                    withContext(media) { probe.fetchAsync(request.withCookies()) }
                } catch (_: java.io.IOException) {
                    null
                }
                if (direct != null && process(direct)) true
                else extract(request, false)
            }
        } else {
            schedule("page:$address") { extract(request, false) }
        }
    }

    private fun Request.withCookies(): Request {
        if (header("Cookie") != null) return this
        val cookie = runCatching { CookieManager.getInstance().getCookie(url.toString()) }.getOrNull()
        return if (cookie.isNullOrBlank()) this else newBuilder().header("Cookie", cookie).build()
    }

    private suspend fun extract(request: Request, playlist: Boolean): Boolean {
        val info = withContext(if (playlist) playlists else pages) {
            val process = DetectionProcess()
            val tagged = request.withCookies().newBuilder()
                .tag(DetectionProcess::class.java, process).build()
            withTimeoutOrNull(45_000L) {
                suspendCancellableCoroutine<VideoInfo?> { continuation ->
                    continuation.invokeOnCancellation { process.cancel() }
                    continuation.resumeWith(runCatching {
                        videoRepository.getVideoInfo(tagged, playlist, settingsModel.isCheckOnAudio.get())
                    })
                }
            }
        }
        return publish(info)
    }

    fun intercept(resource: WebResourceRequest, worker: Boolean = false): Boolean {
        val page = generation
        if (resource.method != "GET") return false
        val scheme = resource.url.scheme
        if (scheme != "https" && scheme != "http") return false
        if (worker && CustomWebViewClient.isBotChallengeOrCaptcha(resource.url.toString())) return false
        if (!worker && settingsModel.isUseExperimentalDetection.get()) return false
        val streams = settingsModel.isCheckIfEveryRequestOnM3u8.get()
        val video = settingsModel.getIsCheckEveryRequestOnMp4Video().get()
        val audio = settingsModel.isCheckOnAudio.get()
        if (!streams && !video && !audio) return false
        val request = runCatching {
            Request.Builder().url(resource.url.toString())
                .headers(resource.requestHeaders.toHeaders()).build()
        }.getOrNull() ?: return false
        if (!MediaProbe.shouldProbe(request)) return false
        val hint = MediaProbe.hint(request.url)
        if (!streams && (hint == MediaKind.HLS || hint == MediaKind.DASH)) return false
        if ((!video && hint == MediaKind.VIDEO) || (!audio && hint == MediaKind.AUDIO)) return false
        val key = "resource:" + request.url
        val interrupt = !worker && settingsModel.isInterruptIntreceptedResources.get()
        fun withBrowserCookies() = if (WebViewFeature.isFeatureSupported(WebViewFeature.COOKIE_INTERCEPT)) {
            request
        } else request.withCookies()

        fun enabled(result: MediaResource) = when (result.kind) {
            MediaKind.HLS, MediaKind.DASH -> streams
            MediaKind.VIDEO -> video
            MediaKind.AUDIO -> audio
        }

        // Only explicit blocking mode requires a decision before WebView gets the resource.
        if (interrupt) {
            val result = runCatching { probe.fetch(withBrowserCookies()) }.getOrNull() ?: return false
            if (!enabled(result)) return false
            schedule(key, page = page) { process(result) }
            return true
        }
        schedule(key, hint != null, page) {
            val result = withContext(if (hint == null) resources else media) {
                probe.fetchAsync(withBrowserCookies())
            } ?: return@schedule false
            enabled(result) && process(result)
        }
        return false
    }

    fun getOfflineVideoInfo(url: String, content: String, headers: Map<String, String>) {
        if (content.isBlank() || content.length > MediaProbe.MAX_MANIFEST_BYTES) return
        val kind = MediaProbe.manifestKind(content) ?: return
        val address = url.toHttpUrlOrNull() ?: return
        schedule("resource:$address") {
            val request = Request.Builder().url(address).headers(headers.toHeaders()).build()
            process(MediaResource(request, kind, manifest = content))
        }
    }

    fun getVideoAudioInfoLocal(
        url: String, headers: Map<String, String>, contentType: String, contentLength: Long
    ) {
        val address = url.toHttpUrlOrNull() ?: return
        val kind = if (contentType.startsWith("audio", true)) MediaKind.AUDIO else MediaKind.VIDEO
        schedule("resource:$address") {
            val request = Request.Builder().url(address).headers(headers.toHeaders())
                .removeHeader("Range").removeHeader("If-Range").build()
            process(MediaResource(request, kind, contentLength))
        }
    }

    private suspend fun process(resource: MediaResource): Boolean {
        val request = resource.request
        val url = request.url.toString()
        val title = webTabModel?.currentTitle?.get()?.takeIf { it.isNotBlank() && it != "no title" }
        if (!resource.playlist) {
            val largeEnough = resource.length >= settingsModel.videoDetectionTreshold.get() ||
                (request.url.host.endsWith(".tiktok.com") && resource.length > 1024 * 1024 / 3)
            if (!largeEnough && !settingsModel.isForceStreamDetection.get()) return false
            val type = if (resource.kind == MediaKind.AUDIO) "audio/" else "video/"
            val info = withContext(Dispatchers.Default) {
                videoRepository.getVideoAudioInfoLocal(
                    url, request.headers.toMap(), type, resource.length, title ?: "no_title", pageUrl
                )
            }
            return publish(info)
        }

        val hls = resource.kind == MediaKind.HLS
        val body = resource.manifest
        val local = if (body.isNullOrBlank()) null else withContext(Dispatchers.Default) {
            videoRepository.getVideoInfoOffline(url, body, hls, !hls, request.headers.toMap())
        }
        if (local != null && title != null) local.title = title
        val master = _detectedVideosList.value.orEmpty().firstOrNull { video ->
            video.formats.allFormats().any { it.videoOnlyUrl == url || it.audioOnlyUrl == url }
        }
        if (master != null) {
            // The master carries the qualities, but the media playlist carries the live flag.
            if (local != null) publish(master.copy(duration = local.duration, isLive = local.isLive))
            return true
        }
        val found = publish(local)
        if (!settingsModel.isUseLegacyM3u8Detection.get()) return found
        if (!found || !hls || body?.contains("#EXT-X-STREAM-INF") == true) {
            schedule("playlist:$url") { extract(request, true) }
            return true
        }
        return found
    }

    private fun VideoFormatEntity.streamUrl() = videoOnlyUrl.knownValue() ?: url.knownValue()

    private fun enrichFormats(
        original: List<VideoFormatEntity>, extra: List<VideoFormatEntity>
    ): List<VideoFormatEntity> {
        // A shared master URL is ambiguous. Only transfer metadata for a unique rendition.
        val groups = extra.groupBy { it.streamUrl() }
        val occurrences = original.groupingBy { it.streamUrl() }.eachCount()
        return original.map { format ->
            val url = format.streamUrl() ?: return@map format
            if (occurrences[url] != 1) return@map format
            val match = groups[url]?.singleOrNull() ?: return@map format
            if (match.vcodec == "none" || format.vcodec == "none") return@map format
            format.copy(
                height = format.height.takeIf { it > 0 } ?: match.reportedHeight() ?: format.height,
                width = format.width.takeIf { it > 0 } ?: match.width,
                vcodec = format.vcodec.knownValue() ?: match.vcodec.knownValue() ?: format.vcodec,
                acodec = format.acodec ?: match.acodec.knownValue(),
                bitrate = format.bitrate?.takeIf { it > 0 } ?: match.bitrate,
                tbr = format.tbr.takeIf { it > 0 } ?: match.tbr,
                fileSize = format.fileSize.takeIf { it > 0 } ?: match.fileSize,
                fileSizeApproximate = format.fileSizeApproximate.takeIf { it > 0 } ?: match.fileSizeApproximate,
                fps = format.fps.takeIf { it > 0 } ?: match.fps
            )
        }
    }

    private suspend fun publish(info: VideoInfo?): Boolean {
        currentCoroutineContext().ensureActive()
        if (info == null || info.id.isBlank() || info.formats.allFormats().isEmpty()) return false
        val videos = _detectedVideosList.value.orEmpty().toMutableList()
        val incoming = info.formats.allFormats()
        val urls = incoming.mapNotNull { it.streamUrl() }.toSet()
        val children = incoming.flatMap { listOfNotNull(it.videoOnlyUrl, it.audioOnlyUrl) }.toSet()
        val previous = videos.firstOrNull { old ->
            !old.isRegularDownload && !info.isRegularDownload &&
                old.originalUrl.isNotBlank() && old.originalUrl == info.originalUrl
        } ?: videos.firstOrNull { old ->
            old.originalUrl in children || old.formats.allFormats().any { it.streamUrl() in urls }
        }
        if (previous != null) {
            val oldFormats = previous.formats.allFormats()
            val upgrade = incoming.size > oldFormats.size || previous.originalUrl in children
            val betterMetadata = (info.duration > 0 && previous.duration == 0L) ||
                (info.isLive && !previous.isLive)
            // A manifest can arrive after several of its individual renditions.
            val replaced = if (upgrade) videos.filter { old ->
                val single = old.formats.allFormats().singleOrNull() ?: return@filter false
                old.id != previous.id && manualSelection(old.id) == null &&
                    (single.streamUrl() in urls || old.originalUrl in children)
            } else emptyList()
            val merged = if (upgrade) {
                videos.removeAll(replaced.toSet())
                enrichFormats(incoming, oldFormats + replaced.flatMap { it.formats.allFormats() })
            } else {
                enrichFormats(oldFormats, incoming)
            }
            if (!upgrade && !betterMetadata && merged == oldFormats) return true
            val selected = manualSelection(previous.id)
            val chosen = oldFormats.firstOrNull { it.id == selected }?.streamUrl()
            val replacement = chosen?.let { url -> merged.singleOrNull { it.streamUrl() == url } }
            // Keep a manually chosen stream when the extractor cannot map it unambiguously.
            if (upgrade && selected != null && replacement == null) {
                videos.add(info.copy(formats = VideFormatEntityList(merged)))
            } else {
                if (upgrade && replacement != null) {
                    selectFormat(previous.id, replacement.id, manual = true)
                }
                val candidate = if (upgrade) info else previous
                videos[videos.indexOf(previous)] = candidate.copy(
                    id = previous.id, timestamp = previous.timestamp, title = previous.title,
                    formats = VideFormatEntityList(merged),
                    isAudioOnlyExtract = previous.isAudioOnlyExtract,
                    duration = maxOf(previous.duration, info.duration),
                    isLive = previous.isLive || info.isLive
                )
            }
        } else {
            videos.add(info.copy())
        }
        _detectedVideosList.value = videos.takeLast(MAX_DETECTED_COUNT).toSet()
        updateButton()
        return true
    }
}
