package com.myAllVideoBrowser.ui.component.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.myAllVideoBrowser.data.local.room.entity.VideoFormatEntity
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.databinding.DownloadCandidateItemBinding
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.util.FileUtil
import com.myAllVideoBrowser.util.estimatedHeight
import com.myAllVideoBrowser.util.knownValue
import com.myAllVideoBrowser.util.reportedHeight
import com.myAllVideoBrowser.util.get
import kotlinx.coroutines.Job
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

class CandidatesListRecyclerViewAdapter(
    private val downloadCandidates: VideoInfo,
    private val selectedFormat: androidx.lifecycle.LiveData<Map<String, String>>,
    private val downloadDialogListener: CandidateFormatListener,
    private val resolveTrack: suspend (VideoInfo, VideoFormatEntity) -> VideoFormatEntity?
) : RecyclerView.Adapter<CandidatesListRecyclerViewAdapter.CandidatesViewHolder>() {

    private val formats = downloadCandidates.formats.allFormats().distinctBy { it.id }

    private fun VideoFormatEntity.streamAddress() = videoOnlyUrl.knownValue() ?: url
    private val addressCounts = formats.groupingBy { it.streamAddress() }.eachCount()

    class CandidatesViewHolder(val binding: DownloadCandidateItemBinding) :
        RecyclerView.ViewHolder(binding.root) {
        var inspection: Job? = null
    }

    override fun onViewAttachedToWindow(holder: CandidatesViewHolder) {
        super.onViewAttachedToWindow(holder)
        inspectVisibleFormat(holder)
    }

    override fun onViewDetachedFromWindow(holder: CandidatesViewHolder) {
        holder.inspection?.cancel()
        super.onViewDetachedFromWindow(holder)
    }

    private fun inspectVisibleFormat(holder: CandidatesViewHolder) {
        holder.inspection?.cancel()
        val position = holder.bindingAdapterPosition
        val format = formats.getOrNull(position) ?: return
        if (format.vcodec == "none" || format.reportedHeight() != null) return
        val owner = holder.itemView.findViewTreeLifecycleOwner() ?: return
        holder.inspection = owner.lifecycleScope.launch {
            val result = resolveTrack(downloadCandidates, format) ?: return@launch
            if (formats.getOrNull(holder.bindingAdapterPosition)?.id != format.id) return@launch
            holder.binding.showQuality(result, position)
            holder.binding.executePendingBindings()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CandidatesViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val binding = DownloadCandidateItemBinding.inflate(inflater, parent, false)
        return CandidatesViewHolder(binding)
    }

    override fun onBindViewHolder(holder: CandidatesViewHolder, position: Int) {
        val formatEntity = formats[position]

        with(holder.binding) {
            val selected = selectedFormat.get()?.get(downloadCandidates.id)

            this.videoInfo = downloadCandidates
            this.isCandidateSelected = formatEntity.id == selected
            showQuality(formatEntity, position)

            this.listener = object : CandidateFormatListener {
                override fun onSelectFormat(videoInfo: VideoInfo, format: String) {
                    val currentPosition = holder.bindingAdapterPosition
                    if (currentPosition != RecyclerView.NO_POSITION) {
                        downloadDialogListener.onSelectFormat(videoInfo, formatEntity.id)
                        notifyDataSetChanged()
                    }
                }

                override fun onFormatUrlShare(videoInfo: VideoInfo, format: String): Boolean {
                    val currentPosition = holder.bindingAdapterPosition
                    return if (currentPosition != RecyclerView.NO_POSITION) {
                        downloadDialogListener.onFormatUrlShare(videoInfo, formatEntity.id)
                    } else {
                        false
                    }
                }
            }

            this.executePendingBindings()
        }
        if (holder.itemView.isAttachedToWindow) inspectVisibleFormat(holder)
    }

    override fun getItemCount(): Int = formats.size

    private fun DownloadCandidateItemBinding.showQuality(format: VideoFormatEntity, position: Int) {
        val context = root.context
        val duration = format.duration?.takeIf { it > 0 } ?: downloadCandidates.duration
        val height = format.reportedHeight()
        val estimate = if (height == null) {
            format.estimatedHeight(duration, uniqueUrl = addressCounts[format.streamAddress()] == 1)
        } else null
        val label = when {
            format.vcodec == "none" -> context.getString(R.string.quality_audio)
            height != null -> "${height}p"
            estimate != null -> "≈${estimate}p"
            format.width > 0 -> "${format.width}×?"
            else -> context.getString(R.string.quality_variant, position + 1)
        }
        tvTitle.text = label
        downloadCandidate = label
        val details = listOfNotNull(
            if (estimate != null && formats.size > 1) {
                context.getString(R.string.quality_variant, position + 1)
            } else null,
            format.vcodec.knownValue(),
            format.acodec.knownValue(),
            when {
                format.fileSize > 0 -> FileUtil.getFileSizeReadable(format.fileSize.toDouble())
                format.fileSizeApproximate > 0 ->
                    "≈" + FileUtil.getFileSizeReadable(format.fileSizeApproximate.toDouble())
                else -> null
            },
            format.formatNote.knownValue()?.takeUnless { it.equals(label, true) },
            formatDuration(duration).ifBlank { null }
        )
        tvData.text = details.joinToString("\n")
        tvData.visibility = if (details.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun formatDuration(milliseconds: Long): String {
        if (milliseconds <= 0) {
            return ""
        }

        val totalSeconds = milliseconds / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60

        return if (hours > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
