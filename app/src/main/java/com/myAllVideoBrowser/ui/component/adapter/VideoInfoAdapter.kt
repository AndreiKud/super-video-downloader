package com.myAllVideoBrowser.ui.component.adapter

import android.annotation.SuppressLint
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.databinding.DataBindingUtil
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.databinding.ItemVideoInfoBinding
import com.myAllVideoBrowser.ui.main.home.browser.detectedVideos.VideoDetectionTabViewModel
import com.myAllVideoBrowser.util.AppUtil
import com.myAllVideoBrowser.util.get

class VideoInfoAdapter(
    videoInfoList: List<VideoInfo>,
    private val model: VideoDetectionTabViewModel,
    private val downloadVideoListener: DownloadTabListener,
    private val appUtil: AppUtil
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
        private val candidateFormatListener: DownloadTabListener,
        private val appUtil: AppUtil
    ) :
        RecyclerView.ViewHolder(binding.root) {
        private var picker: VideoFormatPicker? = null

        private val textWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val title = s.toString()
                binding.videoInfo?.id?.let { videoId ->
                    val titlesF = model.formatsTitles.get()?.toMutableMap() ?: mutableMapOf()
                    titlesF[videoId] = title
                    model.setFormatsTitles(titlesF)
                }
            }

            override fun afterTextChanged(s: Editable?) {}
        }

        @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
        fun bind(info: VideoInfo) {
            with(binding) {
                videoTitleEdit.removeTextChangedListener(textWatcher)

                val titles = model.formatsTitles.get()?.toMutableMap() ?: mutableMapOf()
                titles[info.id] = titles[info.id] ?: info.title
                model.setFormatsTitles(titles)

                videoInfo = info
                picker?.stop()
                picker = VideoFormatPicker(binding, info, model, candidateFormatListener).also {
                    it.bind()
                    if (itemView.isAttachedToWindow) it.start()
                }
                videoTitleRenameButton.setOnClickListener {
                    videoTitleEdit.requestFocus()
                    this.videoTitleEdit.selectAll()
                    appUtil.showSoftKeyboard(videoTitleEdit)
                }

                this.videoTitleEdit.setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_DONE) {
                        this.videoTitleEdit.clearFocus()
                        appUtil.hideSoftKeyboard(videoTitleEdit)
                        false
                    } else false
                }

                videoTitleEdit.setText(titles[info.id])

                viewModel = model

                audioOnlyCheckbox.setOnCheckedChangeListener(null)
                audioOnlyCheckbox.isChecked = info.isAudioOnlyExtract
                audioOnlyCheckbox.setOnCheckedChangeListener { _, isChecked ->
                    info.isAudioOnlyExtract = isChecked
                }

                dialogListener = object : DownloadTabListener {
                    override fun onCancel() {
                        candidateFormatListener.onCancel()
                    }

                    override fun onPreviewVideo(
                        videoInfo: VideoInfo,
                        format: String,
                        isForce: Boolean
                    ) {
                        candidateFormatListener.onPreviewVideo(videoInfo, format, isForce)
                    }

                    override fun onFormatUrlShare(videoInfo: VideoInfo, format: String): Boolean {
                        return candidateFormatListener.onFormatUrlShare(videoInfo, format)
                    }

                    override fun onDownloadVideo(
                        videoInfo: VideoInfo,
                        format: String,
                        videoTitle: String
                    ) {
                        val text = model.formatsTitles.get()?.get(videoInfo.id)
                        if (text != null) {
                            candidateFormatListener.onDownloadVideo(videoInfo, format, text)
                        }
                    }

                    override fun onSelectFormat(videoInfo: VideoInfo, format: String) {
                        candidateFormatListener.onSelectFormat(videoInfo, format)
                    }
                }

                videoTitleEdit.addTextChangedListener(textWatcher)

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

        return VideoInfoViewHolder(binding, model, downloadVideoListener, appUtil)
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
