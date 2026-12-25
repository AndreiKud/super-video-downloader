package com.myAllVideoBrowser.util.downloaders

import okhttp3.Request
import okhttp3.Response
import java.io.IOException

private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

internal fun Request.Builder.mediaRange(range: LongRange? = null): Request.Builder = apply {
    // WebView may have requested an unrelated offset or a cached copy.
    for (name in listOf("Range", "If-Range", "If-None-Match", "If-Modified-Since", "Content-Length")) {
        removeHeader(name)
    }
    header("Accept-Encoding", "identity")
    if (range != null) header("Range", "bytes=${range.first}-${range.last}")
}

internal fun Response.requireMedia(range: LongRange? = null, total: Long? = null) {
    val mime = header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
    if (!isSuccessful || mime in setOf("text/html", "application/json", "application/xhtml+xml")) {
        throw IOException("Unexpected media response: HTTP $code $mime")
    }
    if (range == null || range.first == 0L) {
        val prefix = peekBody(128).bytes().decodeToString().trimStart { it.isWhitespace() || it == '\uFEFF' }
        if (prefix.startsWith("<html", true) || prefix.startsWith("<!doctype html", true) ||
            prefix.startsWith("#EXTM3U") || prefix.startsWith("<MPD", true)) {
            throw IOException("Expected media bytes, received a page or a manifest")
        }
    }
    if (code != 206) {
        if (range != null) throw IOException("Server ignored the requested byte range")
        return
    }
    val parts = contentRange.matchEntire(header("Content-Range").orEmpty())?.groupValues
        ?: throw IOException("Missing or invalid Content-Range")
    val start = parts[1].toLongOrNull()
    val end = parts[2].toLongOrNull()
    val size = parts[3].toLongOrNull()
    val expected = range ?: size?.takeIf { it > 0 }?.let { 0L until it }
    if (expected == null || start != expected.first || end != expected.last ||
        (total != null && size != null && size != total) || (size != null && end >= size)) {
        throw IOException("Unexpected Content-Range")
    }
}
