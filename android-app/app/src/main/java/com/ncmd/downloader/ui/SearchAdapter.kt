package com.ncmd.downloader.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.ncmd.downloader.R
import com.ncmd.downloader.core.ImageLoader
import com.ncmd.downloader.core.Ui
import com.ncmd.downloader.databinding.ItemSearchTrackBinding
import com.ncmd.downloader.model.SongSummary

/** 搜索结果列表：封面播放按钮 + 歌曲信息 + 加入下载列表复选框。 */
class SearchAdapter(
    private val onPlayClick: (SongSummary) -> Unit,
    private val onAddChanged: (SongSummary, Boolean) -> Unit,
) : ListAdapter<SongSummary, SearchAdapter.VH>(DIFF) {

    private var selectedIds: Set<Long> = emptySet()
    private var activeId: Long? = null
    private var playingId: Long? = null
    private var loadingId: Long? = null

    fun setSelectedIds(ids: Set<Long>) {
        if (selectedIds == ids) return
        selectedIds = ids
        notifyDataSetChanged()
    }

    fun setPlaybackState(activeId: Long?, playingId: Long?, loadingId: Long?) {
        if (this.activeId == activeId && this.playingId == playingId && this.loadingId == loadingId) return
        this.activeId = activeId
        this.playingId = playingId
        this.loadingId = loadingId
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemSearchTrackBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    inner class VH(private val binding: ItemSearchTrackBinding) : RecyclerView.ViewHolder(binding.root) {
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

            val loading = loadingId == track.id
            val active = activeId == track.id
            val playing = active && playingId == track.id
            binding.progressPlay.visibility = if (loading) View.VISIBLE else View.GONE
            binding.btnPlay.visibility = if (loading) View.INVISIBLE else View.VISIBLE
            binding.btnPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            binding.btnPlay.contentDescription = if (playing) {
                binding.root.context.getString(R.string.home_pause)
            } else {
                binding.root.context.getString(R.string.search_play_button)
            }
            binding.btnPlay.setOnClickListener { onPlayClick(track) }

            binding.cbAdd.setOnCheckedChangeListener(null)
            binding.cbAdd.isChecked = track.id in selectedIds
            binding.cbAdd.setOnCheckedChangeListener { _, checked ->
                onAddChanged(track, checked)
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<SongSummary>() {
            override fun areItemsTheSame(oldItem: SongSummary, newItem: SongSummary) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: SongSummary, newItem: SongSummary) =
                oldItem == newItem
        }
    }
}
