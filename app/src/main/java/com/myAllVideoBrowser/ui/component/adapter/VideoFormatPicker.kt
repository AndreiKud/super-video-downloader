package com.myAllVideoBrowser.ui.component.adapter

import android.net.Uri
import android.text.format.DateUtils
import android.view.View
import android.widget.ArrayAdapter
import androidx.core.view.isVisible
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.databinding.ItemVideoInfoBinding
import com.myAllVideoBrowser.ui.main.home.browser.detectedVideos.VideoDetectionTabViewModel
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.estimatedHeight
import com.myAllVideoBrowser.util.knownValue
import com.myAllVideoBrowser.util.reportedHeight
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

interface DownloadVideoListener {
    fun onPreviewVideo(
        videoInfo: VideoInfo, dialog: BottomSheetDialog?, format: String, isForce: Boolean
    )

    fun onDownloadVideo(
        videoInfo: VideoInfo, dialog: BottomSheetDialog?, format: String, videoTitle: String
    )
}

interface DownloadTabVideoListener {
    fun onPreviewVideo(
        videoInfo: VideoInfo, format: String, isForce: Boolean
    )

    fun onDownloadVideo(
        videoInfo: VideoInfo, format: String, videoTitle: String
    )
}

interface DownloadDialogListener : DownloadVideoListener, CandidateFormatListener {
    fun onCancel(dialog: BottomSheetDialog?)
}

interface DownloadTabListener : DownloadTabVideoListener, CandidateFormatListener {
    fun onCancel()
}

interface CandidateFormatListener {
    fun onSelectFormat(videoInfo: VideoInfo, format: String)

    fun onFormatUrlShare(videoInfo: VideoInfo, format: String): Boolean
}

internal class VideoFormatPicker(
    private val binding: ItemVideoInfoBinding,
    private val video: VideoInfo,
    private val model: VideoDetectionTabViewModel,
    private val listener: CandidateFormatListener
) {
    private val context = binding.root.context
    private val formats = video.formats.allFormats().distinctBy { it.id }
    private val addressCounts = formats.groupingBy { it.videoOnlyUrl.knownValue() ?: it.url }.eachCount()
    private val inspected = mutableMapOf<String, VideoFormatEntity>()
    private var inspection: Job? = null
    private var expanded = false

    private class Option(
        val format: VideoFormatEntity, val height: Int?, val label: String, val details: String
    ) {
        override fun toString() = listOf(label, details).filter { it.isNotBlank() }.joinToString(" · ")
    }

    fun bind() {
        binding.formatPicker.setOnItemClickListener { parent, _, position, _ ->
            val option = parent.getItemAtPosition(position) as Option
            listener.onSelectFormat(video, option.format.id)
            showSelection(option)
        }
        refresh()
    }

    fun start() {
        val owner = binding.root.findViewTreeLifecycleOwner() ?: return
        inspection?.cancel()
        inspection = owner.lifecycleScope.launch {
            val unknown = formats.filter {
                it.vcodec != "none" && it.reportedHeight() == null && it.id !in inspected
            }
            // Bound concurrent probes and keep the open menu stable under the user's finger.
            unknown.chunked(2).forEach { batch ->
                coroutineScope {
                    for (format in batch) launch inspect@{
                        val result = model.resolveTrack(video, format) ?: return@inspect
                        inspected[format.id] = result
                        while (binding.formatPicker.isPopupShowing) delay(150)
                        refresh()
                    }
                }
            }
        }
    }

    fun stop() {
        inspection?.cancel()
        binding.formatPicker.dismissDropDown()
    }

    private fun option(format: VideoFormatEntity, index: Int): Option {
        val duration = format.duration?.takeIf { it > 0 } ?: video.duration
        val address = format.videoOnlyUrl.knownValue() ?: format.url
        val height = if (format.vcodec == "none") null else {
            format.reportedHeight() ?: format.estimatedHeight(duration, uniqueUrl = addressCounts[address] == 1)
        }
        val label = when {
            format.vcodec == "none" -> context.getString(R.string.quality_audio)
            height != null -> "${height}p"
            format.width > 0 -> "${format.width}×?"
            else -> context.getString(R.string.quality_variant, index + 1)
        }
        val details = listOfNotNull(
            format.vcodec.knownValue()?.substringBefore('.'),
            format.acodec.knownValue()?.substringBefore('.'),
            format.fps.takeIf { it > 0 }?.let { "$it fps" },
            protocol(format),
            size(format),
            format.formatNote.knownValue()?.takeUnless {
                it.equals(label, true) || it.startsWith("DASH ", true)
            }
        ).joinToString(" · ")
        return Option(format, height, label, details)
    }

    private fun refresh() {
        val options = formats.mapIndexed { index, original ->
            option(inspected[original.id] ?: original, index)
        }.sortedWith(compareByDescending<Option> { it.height ?: 0 }
            .thenBy { it.format.vcodec == "none" }
            .thenBy { it.height != null && it.format.isMpd })
        val selected = model.manualSelection(video.id)
        val active = options.firstOrNull { it.format.id == selected } ?: options.firstOrNull() ?: return
        model.selectFormat(video.id, active.format.id)
        binding.formatPicker.setAdapter(ArrayAdapter(context, R.layout.download_candidate_item, options))
        showSelection(active)
    }

    private fun protocol(format: VideoFormatEntity) = when {
        format.isMpd -> "DASH"
        format.isM3u8 -> "HLS"
        else -> format.ext.knownValue()?.uppercase()
    }

    private fun size(format: VideoFormatEntity) = when {
        format.fileSize > 0 -> FileUtil.getFileSizeReadable(format.fileSize.toDouble())
        format.fileSizeApproximate > 0 ->
            "≈${FileUtil.getFileSizeReadable(format.fileSizeApproximate.toDouble())}"
        else -> null
    }

    private fun showSelection(option: Option) = with(binding) {
        val format = option.format
        val codec = format.vcodec.knownValue()?.substringBefore('.')
        formatPicker.setText(listOfNotNull(option.label, codec).joinToString(" · "), false)
        val address = format.playbackUrl.knownValue()
        urlTextView.isVisible = address != null
        if (address != null) {
            val host = Uri.parse(address).host
            fun updateUrl() {
                urlTextView.text = if (expanded || host == null) address
                    else context.getString(R.string.show_stream_url, host)
            }
            updateUrl()
            urlTextView.setOnClickListener {
                expanded = !expanded
                updateUrl()
            }
        }
        val duration = format.duration?.takeIf { it > 0 } ?: video.duration
        val details = listOfNotNull(
            protocol(format), size(format),
            duration.takeIf { it > 0 }?.let { DateUtils.formatElapsedTime(it / 1000) }
        ).joinToString(" · ")
        typeTextView.text = details
        typeTextView.isVisible = details.isNotEmpty()
    }
}
