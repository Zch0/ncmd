package com.ncmd.downloader.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.ncmd.downloader.R
import com.ncmd.downloader.databinding.ItemLogLineBinding
import java.util.Locale

/** 日志页展示的一行（引擎日志与应用日志合并后的统一结构）。 */
data class LogEntry(
    val time: String,
    val level: String,
    val text: String,
)

/**
 * 日志列表适配器。
 *
 * - 等级着色：DEBUG 灰 / INFO 蓝 / WARNING 橙 / ERROR 红（颜色来自 colors.xml）。
 * - 等宽小字号在 item_log_line.xml 中定义，超长日志由行内 HorizontalScrollView 横向滚动。
 */
class LogAdapter : RecyclerView.Adapter<LogAdapter.VH>() {

    private val items = ArrayList<LogEntry>()

    fun submit(entries: List<LogEntry>) {
        if (items == entries) return
        items.clear()
        items.addAll(entries)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemLogLineBinding.inflate(
            LayoutInflater.from(parent.context), parent, false,
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    class VH(private val binding: ItemLogLineBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: LogEntry) {
            binding.tvLog.text = entry.text
            binding.tvLog.setTextColor(colorFor(binding.root.context, entry.level))
        }

        private fun colorFor(context: Context, level: String): Int {
            val colorRes = when (level.uppercase(Locale.US)) {
                "DEBUG" -> R.color.log_debug
                "WARN", "WARNING" -> R.color.log_warning
                "ERROR" -> R.color.log_error
                else -> R.color.log_info
            }
            return ContextCompat.getColor(context, colorRes)
        }
    }
}
