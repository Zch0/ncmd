package com.ncmd.downloader.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.ncmd.downloader.R
import com.ncmd.downloader.databinding.ItemBackfillFileBinding
import com.ncmd.downloader.model.BackfillItem
import com.ncmd.downloader.model.BackfillItemState

/** 补充歌词进度列表。 */
class BackfillAdapter : ListAdapter<BackfillItem, BackfillAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemBackfillFileBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    class VH(private val binding: ItemBackfillFileBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: BackfillItem) {
            binding.tvFileName.text = item.fileName
            binding.tvState.text = item.stateLabel
            val color = ContextCompat.getColor(
                binding.root.context,
                when (item.state) {
                    BackfillItemState.EXACT, BackfillItemState.SEARCH, BackfillItemState.CONVERTED ->
                        R.color.success
                    BackfillItemState.UNMATCHED -> R.color.warning
                    BackfillItemState.FAILED -> R.color.error
                    BackfillItemState.PROBING, BackfillItemState.MATCHING, BackfillItemState.WRITING ->
                        R.color.brand_red
                    else -> R.color.on_surface_secondary
                }
            )
            binding.tvState.setTextColor(color)
            binding.tvDetail.text = item.detail.ifBlank {
                when (item.state) {
                    BackfillItemState.PENDING -> "等待处理"
                    else -> ""
                }
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<BackfillItem>() {
            override fun areItemsTheSame(oldItem: BackfillItem, newItem: BackfillItem) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: BackfillItem, newItem: BackfillItem) =
                oldItem == newItem
        }
    }
}
