package com.myAllVideoBrowser.ui.component.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.databinding.DataBindingUtil
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.databinding.ItemVideoInfoBinding
import com.myAllVideoBrowser.ui.main.home.browser.detectedVideos.VideoDetectionTabViewModel

class VideoInfoAdapter(
    videoInfoList: List<VideoInfo>,
    private val model: VideoDetectionTabViewModel,
    private val downloadVideoListener: DownloadTabListener
) :
    RecyclerView.Adapter<VideoInfoAdapter.VideoInfoViewHolder>() {

    private var videoInfoList = videoInfoList.bySize()

    private fun List<VideoInfo>.bySize() = sortedByDescending { video ->
        video.formats.allFormats().maxOfOrNull { format ->
            val duration = format.duration?.takeIf { it > 0 } ?: video.duration
            val bps = format.bitrate?.takeIf { it > 0 } ?: (format.tbr * 1000L)
            when {
                format.fileSize > 0 -> format.fileSize
                format.fileSizeApproximate > 0 -> format.fileSizeApproximate
                duration > 0 && bps > 0 -> (bps * (duration / 8000.0)).toLong()
                else -> 0L
            }
        } ?: 0L
    }

    class VideoInfoViewHolder(
        val binding: ItemVideoInfoBinding,
        val model: VideoDetectionTabViewModel,
        private val candidateFormatListener: DownloadTabListener
    ) :
        RecyclerView.ViewHolder(binding.root) {
        private var picker: VideoFormatPicker? = null

        fun bind(info: VideoInfo) {
            with(binding) {
                videoInfo = info
                picker?.stop()
                picker = VideoFormatPicker(binding, info, model, candidateFormatListener).also {
                    it.bind()
                    if (itemView.isAttachedToWindow) it.start()
                }
                viewModel = model

                audioOnlyCheckbox.setOnCheckedChangeListener(null)
                audioOnlyCheckbox.isChecked = info.isAudioOnlyExtract
                audioOnlyCheckbox.setOnCheckedChangeListener { _, isChecked ->
                    info.isAudioOnlyExtract = isChecked
                }

                dialogListener = candidateFormatListener

                executePendingBindings()
            }
        }

        fun startInspection() = picker?.start()
        fun stopInspection() = picker?.stop()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoInfoViewHolder {
        val binding = DataBindingUtil.inflate<ItemVideoInfoBinding>(
            LayoutInflater.from(parent.context),
            R.layout.item_video_info,
            parent,
            false
        )

        return VideoInfoViewHolder(binding, model, downloadVideoListener)
    }

    override fun onBindViewHolder(holder: VideoInfoViewHolder, position: Int) {
        val videoInfo = videoInfoList[position]
        holder.bind(videoInfo)
    }

    override fun onViewAttachedToWindow(holder: VideoInfoViewHolder) {
        super.onViewAttachedToWindow(holder)
        holder.startInspection()
    }

    override fun onViewDetachedFromWindow(holder: VideoInfoViewHolder) {
        super.onViewDetachedFromWindow(holder)
        holder.stopInspection()
    }


    override fun getItemCount(): Int = videoInfoList.size

    fun setData(localVideos: List<VideoInfo>) {
        val newList = localVideos.bySize()
        val oldList = this.videoInfoList
        val diffCallback = object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldList.size
            override fun getNewListSize(): Int = newList.size

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return oldList[oldItemPosition].id == newList[newItemPosition].id
            }

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return oldList[oldItemPosition] == newList[newItemPosition]
            }
        }
        val diffResult = DiffUtil.calculateDiff(diffCallback)
        this.videoInfoList = newList
        diffResult.dispatchUpdatesTo(this)
    }
}
