package com.myAllVideoBrowser.util

import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val resolution = Regex(
    """(?i)(?:\d{2,5}\s*[x×]\s*(\d{2,5})(?!\d)|(?<![a-z0-9])(\d{2,4})p(?:\d{2,3})?(?![a-z0-9]))"""
)
private val qualityKeys = setOf("height", "quality", "resolution", "res")
private val commonHeights = setOf(144, 240, 360, 480, 540, 576, 720, 1080, 1440, 2160, 4320)

private fun MatchResult.heightValue() =
    (groups[1] ?: groups[2])?.value?.toIntOrNull()?.takeIf { it > 0 }

fun String?.knownValue(): String? = this?.trim()?.takeUnless {
    it.isEmpty() || it.equals("null", true) || it.equals("unknown", true) || it.equals("none", true)
}

fun VideoFormatEntity.reportedHeight(): Int? {
    if (height > 0) return height
    for (field in listOf(formatNote, format, formatId)) {
        val match = resolution.find(field ?: continue) ?: continue
        match.heightValue()?.let { return it }
    }
    return null
}

private fun VideoFormatEntity.urlHeightHint(): Int? {
    val address = (videoOnlyUrl.knownValue() ?: url)?.toHttpUrlOrNull() ?: return null
    // A numeric stream ID or bitrate alone is not a resolution.
    val hints = mutableSetOf<Int>()
    for (segment in address.pathSegments) {
        resolution.findAll(segment).mapNotNullTo(hints) { it.heightValue() }
    }
    for (key in address.queryParameterNames) {
        if (key.lowercase() !in qualityKeys) continue
        for (value in address.queryParameterValues(key).filterNotNull()) {
            resolution.find(value)?.heightValue()?.let { hints.add(it) }
            value.toIntOrNull()?.takeIf { it in commonHeights }?.let { hints.add(it) }
        }
    }
    return hints.singleOrNull()?.takeIf { it in 72..8640 }
}

// This is a label for the UI only. Never feed an estimated height back into format selection.
fun VideoFormatEntity.estimatedHeight(durationMs: Long, uniqueUrl: Boolean): Int? {
    if (vcodec == "none") return null
    if (uniqueUrl) urlHeightHint()?.let { return it }
    val bytes = fileSize.takeIf { it > 0 } ?: fileSizeApproximate
    val bitsPerSecond = bitrate ?: 0L
    val kbps = when {
        bitsPerSecond > 0 -> bitsPerSecond / 1000.0
        tbr > 0 -> (tbr - abr.coerceAtLeast(0)).toDouble()
        bytes > 0 && durationMs > 0 -> bytes * 8.0 / durationMs
        else -> return null
    }
    // Normalize to a rough H.264, 24–30 fps equivalent before picking a quality tier.
    val efficiency = when (vcodec?.lowercase()?.substringBefore('.')) {
        "av01", "av1" -> 1.6
        "vp9", "vp09", "hevc", "h265", "hev1", "hvc1" -> 1.4
        else -> 1.0
    }
    val rate = kbps * efficiency / if (fps >= 48) 1.5 else 1.0
    return when {
        rate <= 0 -> null
        rate < 190 -> 144
        rate < 420 -> 240
        rate < 800 -> 360
        rate < 1600 -> 480
        rate < 3500 -> 720
        rate < 7500 -> 1080
        rate < 15000 -> 1440
        else -> 2160
    }
}
