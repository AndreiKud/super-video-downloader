package com.myAllVideoBrowser.data.local.room.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.google.gson.annotations.Expose
import com.google.gson.annotations.SerializedName
import java.util.*

@Entity(tableName = "VideoFormat")
data class VideoFormatEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    var id: String = UUID.randomUUID().toString(),

    @ColumnInfo(name = "asr")
    @SerializedName("asr")
    @Expose
    val asr: Int = 0,

    @ColumnInfo(name = "tbr")
    @SerializedName("tbr")
    @Expose
    val tbr: Int = 0,

    @ColumnInfo(name = "abr")
    @SerializedName("abr")
    @Expose
    val abr: Int = 0,

    @ColumnInfo(name = "format")
    @SerializedName("format")
    @Expose
    val format: String? = null,

    @ColumnInfo(name = "formatId")
    @SerializedName("formatId")
    @Expose
    val formatId: String? = null,

    @ColumnInfo(name = "formatNote")
    @SerializedName("formatNote")
    @Expose
    val formatNote: String? = null,

    @ColumnInfo(name = "ext")
    @SerializedName("ext")
    @Expose
    val ext: String? = null,

    @ColumnInfo(name = "preference")
    @SerializedName("preference")
    @Expose
    val preference: Int = 0,

    @ColumnInfo(name = "vcodec")
    @SerializedName("vcodec")
    @Expose
    val vcodec: String? = null,

    @ColumnInfo(name = "acodec")
    @SerializedName("acodec")
    @Expose
    val acodec: String? = null,

    @ColumnInfo(name = "width")
    @SerializedName("width")
    @Expose
    val width: Int = 0,

    @ColumnInfo(name = "height")
    @SerializedName("height")
    @Expose
    val height: Int = 0,

    @ColumnInfo(name = "fileSize")
    @SerializedName("fileSize")
    @Expose
    val fileSize: Long = 0,

    @ColumnInfo(name = "fileSizeApproximate")
    @SerializedName("fileSizeApproximate")
    @Expose
    val fileSizeApproximate: Long = 0,

    @ColumnInfo(name = "fps")
    @SerializedName("fps")
    @Expose
    val fps: Int = 0,

    @ColumnInfo(name = "url")
    @SerializedName("url")
    @Expose
    val url: String? = null,

    @SerializedName("protocol")
    @Expose
    val protocol: String? = null,

    @ColumnInfo(name = "manifestUrl")
    @SerializedName("manifestUrl")
    @Expose
    val manifestUrl: String? = null,

    @ColumnInfo(name = "httpHeaders")
    @SerializedName("httpHeaders")
    @Expose
    val httpHeaders: Map<String, String>? = null,

    @ColumnInfo(name = "bitrate")
    @SerializedName("bitrate")
    @Expose
    val bitrate: Long? = null,

    @ColumnInfo(name = "duration")
    @SerializedName("duration")
    @Expose
    val duration: Long? = null,

    @ColumnInfo(name = "videoOnlyUrl")
    @SerializedName("videoOnlyUrl")
    @Expose
    val videoOnlyUrl: String? = null,

    @ColumnInfo(name = "audioOnlyUrl")
    @SerializedName("audioOnlyUrl")
    @Expose
    val audioOnlyUrl: String? = null
) {
    private val manifest: String?
        get() = manifestUrl?.takeIf {
            it.startsWith("https://", true) || it.startsWith("http://", true)
        }

    private fun hasExtension(extension: String) = listOfNotNull(manifest, url).any {
        it.substringBefore('?').substringBefore('#').endsWith(extension, true)
    }

    val playbackUrl: String?
        get() = if (isMpd || (isM3u8 && vcodec != "none")) manifest ?: url else url

    val isM3u8: Boolean
        get() = protocol?.startsWith("m3u8", true) == true || hasExtension(".m3u8") ||
            (protocol.isNullOrBlank() && formatId?.startsWith("hls", true) == true)

    val isMpd: Boolean
        get() = protocol?.startsWith("http_dash_segments", true) == true || hasExtension(".mpd") ||
            formatId?.startsWith("mpd", true) == true ||
            formatNote?.startsWith("DASH ", ignoreCase = true) == true ||
            formatId?.startsWith("dash-", ignoreCase = true) == true

    val useDashManifest: Boolean
        get() = isMpd && (manifest != null || hasExtension(".mpd"))
}

data class VideFormatEntityList(
    @SerializedName("formats")
    @Expose
    var formats: List<VideoFormatEntity> = emptyList()
) {
    fun fixNulls(): VideFormatEntityList {
        @Suppress("SENSELESS_COMPARISON")
        if (formats == null) {
            formats = emptyList()
        }
        return this
    }

    /**
     * Ensured getter to prevent null bypass by GSON/Room reflection.
     */
    fun allFormats(): List<VideoFormatEntity> {
        @Suppress("SENSELESS_COMPARISON")
        if (formats == null) return emptyList()
        return formats
    }
}
