package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

enum class MediaKind { HLS, DASH, VIDEO, AUDIO }

data class MediaResource(
    val request: Request,
    val kind: MediaKind,
    val length: Long = -1,
    val manifest: String? = null
) {
    val playlist get() = kind == MediaKind.HLS || kind == MediaKind.DASH
}

class MediaProbe @Inject constructor(private val proxy: OkHttpProxyClient) {
    companion object {
        const val MAX_MANIFEST_BYTES = 4L * 1024 * 1024
        private val staticFiles = setOf(
            "js", "mjs", "css", "png", "jpg", "jpeg", "webp", "svg", "avif", "gif", "ico",
            "woff", "woff2", "ttf", "otf", "eot", "vtt", "srt", "pdf", "map", "wasm",
            "ts", "m4s", "cmfv", "cmfa"
        )
        private val staticDestinations = setOf("font", "style", "image", "script", "worker", "track")
        private val mpdStart = Regex("""<MPD(?:\s|>)""", RegexOption.IGNORE_CASE)

        fun hint(url: HttpUrl): MediaKind? =
            when (url.pathSegments.last().substringAfterLast('.', "").lowercase()) {
                "m3u8", "m3u" -> MediaKind.HLS
                "mpd" -> MediaKind.DASH
                "mp4", "webm", "mov", "mkv", "m4v" -> MediaKind.VIDEO
                "mp3", "m4a", "aac", "wav", "flac", "ogg" -> MediaKind.AUDIO
                else -> null
            }

        fun shouldProbe(request: Request): Boolean {
            if (request.method != "GET") return false
            if (hint(request.url) != null) return true
            val extension = request.url.pathSegments.last().substringAfterLast('.', "").lowercase()
            if (extension in staticFiles) return false
            return request.header("Sec-Fetch-Dest")?.lowercase() !in staticDestinations
        }

        fun manifestKind(prefix: String): MediaKind? {
            val text = prefix.take(2048).trimStart { it.isWhitespace() || it == '\uFEFF' }
            return when {
                text.startsWith("#EXTM3U") -> MediaKind.HLS
                text.startsWith("<") && mpdStart.containsMatchIn(text) -> MediaKind.DASH
                else -> null
            }
        }

        fun totalLength(range: String?, length: Long): Long =
            range?.substringAfterLast('/')?.toLongOrNull() ?: length
    }

    suspend fun fetchAsync(request: Request): MediaResource? =
        suspendCancellableCoroutine { continuation ->
            val active = AtomicReference<Call>()
            continuation.invokeOnCancellation { active.get()?.cancel() }
            continuation.resumeWith(runCatching {
                fetch(request) { call ->
                    active.set(call)
                    if (!continuation.isActive) call.cancel()
                }
            })
        }

    fun fetch(request: Request, onCall: (Call) -> Unit = {}): MediaResource? {
        newCall(request).also(onCall).execute().use { response ->
            if (response.code != 401 && response.code != 403) return inspect(response)
        }
        // Some CDNs reject page-specific headers even for public media.
        if (hint(request.url) == null || request.headers.size == 0) return null
        return newCall(Request.Builder().url(request.url).build())
            .also(onCall).execute().use(::inspect)
    }

    internal fun newCall(request: Request, range: String? = null): Call {
        // Never forward a WebView cookie to a different origin on a redirect.
        val client = proxy.getProxyOkHttpClient().newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .callTimeout(12, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val next = chain.request()
                val original = request.url
                val sameOrigin = next.url.host == original.host && next.url.port == original.port &&
                    next.url.scheme == original.scheme
                chain.proceed(if (sameOrigin) next else next.newBuilder()
                    .removeHeader("Cookie").removeHeader("Authorization").build())
            }.build()
        return client.newCall(request.newBuilder()
            .removeHeader("If-None-Match").removeHeader("If-Modified-Since")
            .removeHeader("If-Range")
            .apply {
                // A range copied from a seek can start in the middle of a file.
                if (range != null) header("Range", range)
                else if (request.header("Range") != null) header("Range", "bytes=0-")
            }
            .removeHeader("Accept-Encoding").build())
    }

    private fun inspect(response: Response): MediaResource? {
        if (!response.isSuccessful) return null
        val request = response.networkResponse?.request ?: response.request
        val clean = request.newBuilder().removeHeader("Host").removeHeader("Connection")
            .removeHeader("Range").removeHeader("If-Range")
            .removeHeader("Accept-Encoding").removeHeader("Proxy-Authorization").build()
        val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
        val hint = hint(clean.url) ?: response.priorResponse?.let { hint(it.request.url) }
        val kind = when {
            "mpegurl" in type -> MediaKind.HLS
            "dash+xml" in type -> MediaKind.DASH
            type == "video/mp2t" || type.endsWith("/iso.segment") -> return null
            hint == MediaKind.HLS || hint == MediaKind.DASH -> {
                manifestKind(response.peekBody(2048).string()) ?: return null
            }
            type.startsWith("video/") -> MediaKind.VIDEO
            type.startsWith("audio/") -> MediaKind.AUDIO
            type.isEmpty() || "octet-stream" in type || type == "text/plain" ||
                type == "application/xml" || type == "text/xml" -> {
                // Peek without consuming the bytes needed by the playlist parser.
                val prefix = response.peekBody(2048).string()
                manifestKind(prefix) ?: when {
                    prefix.startsWith("ftyp", 4) ->
                        if (hint == MediaKind.AUDIO) MediaKind.AUDIO else MediaKind.VIDEO
                    type.contains("octet-stream") && hint != null &&
                        !prefix.trimStart().startsWith("<") -> hint
                    else -> return null
                }
            }
            else -> return null
        }
        val length = totalLength(response.header("Content-Range"), response.body.contentLength())
        if (kind == MediaKind.VIDEO || kind == MediaKind.AUDIO) {
            return MediaResource(clean, kind, length)
        }
        // A server can label arbitrary or unbounded data as a manifest.
        val body = if (length <= MAX_MANIFEST_BYTES) {
            response.peekBody(MAX_MANIFEST_BYTES + 1).use {
                if (it.contentLength() <= MAX_MANIFEST_BYTES) it.string() else null
            }
        } else null
        return MediaResource(clean, kind, length, body)
    }
}
