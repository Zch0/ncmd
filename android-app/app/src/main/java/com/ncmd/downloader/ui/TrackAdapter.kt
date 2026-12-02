package com.ncmd.downloader.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.ncmd.downloader.core.Ui
import com.ncmd.downloader.databinding.ItemDownloadTrackBinding
import com.ncmd.downloader.model.DownloadItem

/** 单曲下载进度列表。 */
class TrackAdapter : ListAdapter<DownloadItem, TrackAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemDownloadTrackBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    class VH(private val binding: ItemDownloadTrackBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: DownloadItem) {
            val prefix = if (item.no > 0) "${item.no}. " else ""
            val title = if (item.artists.isBlank()) {
                "$prefix${item.title}"
            } else {
                "$prefix${item.title} - ${item.artists}"
            }
            binding.tvTrackTitle.text = title

            val progress = when {
                item.state == "done" || item.state == "skipped" -> 100
                item.progress in 0..100 -> item.progress
                else -> 0
            }
            if (item.isFailed) {
                binding.progressTrack.visibility = View.GONE
                binding.tvTrackState.text = "失败"
            } else if (item.isActive) {
                binding.progressTrack.visibility = View.VISIBLE
                binding.progressTrack.isIndeterminate = progress <= 0
                binding.progressTrack.setProgressCompat(progress.coerceAtLeast(0), true)
                val sizeText = if (item.bytesTotal > 0) {
                    "${Ui.formatBytes(item.bytesDone)} / ${Ui.formatBytes(item.bytesTotal)}"
                } else {
                    Ui.formatBytes(item.bytesDone)
                }
                binding.tvTrackState.text = "${item.stateLabel} $progress% · $sizeText"
            } else {
                binding.progressTrack.visibility = View.GONE
                binding.tvTrackState.text = item.stateLabel
            }

            if (item.isFailed && item.error.isNotBlank()) {
                binding.tvTrackError.visibility = View.VISIBLE
                binding.tvTrackError.text = item.error
            } else {
                binding.tvTrackError.visibility = View.GONE
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<DownloadItem>() {
            override fun areItemsTheSame(oldItem: DownloadItem, newItem: DownloadItem) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: DownloadItem, newItem: DownloadItem) =
                oldItem == newItem
        }
    }
}
