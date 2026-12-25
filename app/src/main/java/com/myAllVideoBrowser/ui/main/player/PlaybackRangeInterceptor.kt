package com.myAllVideoBrowser.ui.main.player

import okhttp3.Interceptor
import okhttp3.Response

/** Media3 skips the requested offset again when a CDN labels a partial response as HTTP 200. */
internal class PlaybackRangeInterceptor : Interceptor {
    private val range = Regex("""bytes=(\d+)-(\d*)""")
    private val contentRange = Regex("""bytes (\d+)-(\d+)/(?:\d+|\*)""", RegexOption.IGNORE_CASE)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (request.method != "GET" || (response.code != 200 && response.code != 416)) return response
        val match = range.matchEntire(request.header("Range") ?: return response) ?: return response
        val start = match.groupValues[1].toLongOrNull() ?: return response
        if (start == 0L) return response

        val returned = response.header("Content-Range").orEmpty()
        if (response.code == 200) {
            val partial = contentRange.matchEntire(returned)
            if (partial?.groupValues?.get(1)?.toLongOrNull() == start) {
                return response.newBuilder().code(206).message("Partial Content").build()
            }
            val bytes = response.body.contentLength()
            if (bytes < 0 || bytes > start) return response
        }

        // Preserve Media3's end-of-file handling and never skip an unbounded prefix on retry.
        val total = returned.substringAfterLast('/').toLongOrNull()
        if (total != null && start >= total) return response
        val retry = request.newBuilder().removeHeader("If-Range")
        when {
            start <= 16L * 1024 * 1024 -> retry.removeHeader("Range")
            total != null && match.groupValues[2].isEmpty() ->
                retry.header("Range", "bytes=$start-${total - 1}")
            else -> return response
        }
        response.close()
        return chain.proceed(retry.build())
    }
}
