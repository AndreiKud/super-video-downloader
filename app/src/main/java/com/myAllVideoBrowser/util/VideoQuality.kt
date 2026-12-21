package com.myAllVideoBrowser.util

import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity

private val resolution = Regex("""(?i)(?:\d{2,5}\s*[x×]\s*(\d{2,5})\b|\b(\d{2,4})p(?:\d{2,3})?\b)""")

fun String?.knownValue(): String? = this?.trim()?.takeUnless {
    it.isEmpty() || it.equals("null", true) || it.equals("unknown", true) || it.equals("none", true)
}

fun VideoFormatEntity.reportedHeight(): Int? {
    if (height > 0) return height
    for (field in listOf(formatNote, format, formatId)) {
        val match = resolution.find(field ?: continue) ?: continue
        val pixels = (match.groups[1] ?: match.groups[2])?.value?.toIntOrNull()
        if (pixels != null && pixels > 0) return pixels
    }
    return null
}

// This is a label for the UI only. Never feed an estimated height back into format selection.
fun VideoFormatEntity.estimatedHeight(durationMs: Long): Int? {
    if (vcodec == "none") return null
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
