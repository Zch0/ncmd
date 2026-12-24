package com.ncmd.downloader.ui

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.ncmd.downloader.R
import com.ncmd.downloader.core.ImageLoader
import com.ncmd.downloader.core.Ui
import com.ncmd.downloader.databinding.ItemDownloadListBinding
import com.ncmd.downloader.model.SongSummary

/** 统一下载列表（可查看、移出、拖动排序）。 */
class DownloadListAdapter(
    private val onRemove: (SongSummary) -> Unit,
) : RecyclerView.Adapter<DownloadListAdapter.VH>() {

    var onStartDrag: ((RecyclerView.ViewHolder) -> Unit)? = null

    private var items: List<SongSummary> = emptyList()

    val currentItems: List<SongSummary> get() = items

    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<SongSummary>) {
        if (items.map { it.id } == list.map { it.id } && items == list) return
        items = list
        notifyDataSetChanged()
    }

    fun move(from: Int, to: Int) {
        if (from !in items.indices || to !in items.indices || from == to) return
        val mutable = items.toMutableList()
        val item = mutable.removeAt(from)
        mutable.add(to, item)
        items = mutable
        notifyItemMoved(from, to)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemDownloadListBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

    inner class VH(private val binding: ItemDownloadListBinding) : RecyclerView.ViewHolder(binding.root) {
        @SuppressLint("ClickableViewAccessibility")
        fun bind(track: SongSummary) {
            ImageLoader.load(binding.ivCover, track.cover, R.drawable.ic_music_note)
            binding.ivCover.contentDescription = track.title
            binding.tvTitle.text = track.title
            val artistAlbum = listOf(track.artists, track.album)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
                .ifBlank { "未知歌手" }
            binding.tvArtist.text = artistAlbum
            val meta = buildList {
                if (track.durationMs > 0) add(Ui.formatDuration(track.durationMs))
                if (track.feeLabel.isNotBlank()) add(track.feeLabel)
            }.joinToString(" · ")
            binding.tvMeta.text = meta
            binding.tvMeta.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
            binding.btnRemove.setOnClickListener { onRemove(track) }
            binding.ivDrag.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag?.invoke(this)
                }
                false
            }
        }
    }
}
