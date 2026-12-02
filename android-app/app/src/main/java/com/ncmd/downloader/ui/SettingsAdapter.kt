package com.ncmd.downloader.ui

import android.content.Context
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.RecyclerView
import com.ncmd.downloader.R
import com.ncmd.downloader.databinding.ItemSettingsGroupBinding
import com.ncmd.downloader.databinding.ItemSettingsSwitchBinding
import com.ncmd.downloader.databinding.ItemSettingsTextBinding
import com.ncmd.downloader.databinding.ItemSettingsValueBinding

/** 设置页的一个分类（对应一张 MaterialCardView）。 */
data class SettingsGroup(
    val id: String,
    val title: String,
    val rows: List<SettingsRow>,
)

/**
 * 设置行模型。
 *
 * 每种行类型对应一种交互：
 * - [Switch] 开关（整行点击切换）
 * - [Choice] 单选项（点击弹出单选对话框，右侧显示当前值）
 * - [Action] 动作按钮（点击立即执行/跳转）
 * - [TextInput] 文本输入（内联 TextInputLayout）
 * - [Info] 纯信息展示
 *
 * [keywords] 用于搜索：除标题外还可以用别名/英文命中（例如“电池”“battery”“保活”）。
 */
sealed class SettingsRow {
    abstract val id: String
    abstract val title: String
    abstract val subtitle: String
    abstract val keywords: String

    /** 标题 / 描述 / 关键词任一命中即视为匹配。 */
    fun matches(query: String): Boolean {
        if (query.isBlank()) return true
        return title.contains(query, ignoreCase = true) ||
            subtitle.contains(query, ignoreCase = true) ||
            keywords.contains(query, ignoreCase = true)
    }

    data class Info(
        override val id: String,
        override val title: String,
        override val subtitle: String = "",
        override val keywords: String = "",
    ) : SettingsRow()

    data class Switch(
        override val id: String,
        override val title: String,
        override val subtitle: String = "",
        override val keywords: String = "",
        val checked: Boolean,
        val enabled: Boolean = true,
        val onToggle: (Boolean) -> Unit,
    ) : SettingsRow()

    data class Choice(
        override val id: String,
        override val title: String,
        override val subtitle: String = "",
        override val keywords: String = "",
        val valueText: String = "",
        val enabled: Boolean = true,
        val onClick: () -> Unit,
    ) : SettingsRow()

    data class Action(
        override val id: String,
        override val title: String,
        override val subtitle: String = "",
        override val keywords: String = "",
        val enabled: Boolean = true,
        val accent: Boolean = false,
        val onClick: () -> Unit,
    ) : SettingsRow()

    data class TextInput(
        override val id: String,
        override val title: String,
        override val subtitle: String = "",
        override val keywords: String = "",
        val value: String = "",
        val hint: String = "",
        val inputType: Int = InputType.TYPE_CLASS_TEXT,
        val onChanged: (String) -> Unit,
    ) : SettingsRow()
}

/**
 * 设置列表适配器：每个 item 是一张分类卡片，卡片内部的设置行由本适配器动态 inflate。
 *
 * 搜索过滤在 Activity 侧完成（按分组保留分类标题），本适配器只负责渲染。
 */
class SettingsAdapter : RecyclerView.Adapter<SettingsAdapter.GroupViewHolder>() {

    private val groups = mutableListOf<SettingsGroup>()
    private var highlightedGroupId: String? = null

    /** 替换整个列表（搜索、设置变更、账号状态变化后调用）。 */
    fun submit(newGroups: List<SettingsGroup>) {
        groups.clear()
        groups.addAll(newGroups)
        notifyDataSetChanged()
    }

    /** 分类在列表中的位置，用于滚动定位；不存在返回 -1。 */
    fun groupIndexOf(groupId: String): Int = groups.indexOfFirst { it.id == groupId }

    /** 高亮某个分类卡片（用于 EXTRA_FOCUS_KEEPALIVE 定位）。 */
    fun setHighlightedGroup(groupId: String?) {
        if (highlightedGroupId == groupId) return
        highlightedGroupId = groupId
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = groups.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupViewHolder {
        val binding = ItemSettingsGroupBinding.inflate(
            LayoutInflater.from(parent.context), parent, false,
        )
        return GroupViewHolder(binding)
    }

    override fun onBindViewHolder(holder: GroupViewHolder, position: Int) {
        val group = groups[position]
        holder.bind(group, group.id == highlightedGroupId)
    }

    inner class GroupViewHolder(
        private val binding: ItemSettingsGroupBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(group: SettingsGroup, highlighted: Boolean) {
            val context = itemView.context
            binding.tvCategoryTitle.text = group.title
            binding.root.setStrokeColor(ContextCompat.getColor(context, R.color.brand_red))
            binding.root.strokeWidth = if (highlighted) dp(context, 2) else 0

            val container = binding.containerRows
            container.removeAllViews()
            val inflater = LayoutInflater.from(context)
            group.rows.forEachIndexed { index, row ->
                if (index > 0) container.addView(buildDivider(container))
                container.addView(createRowView(inflater, container, row))
            }
        }
    }

    // ---------------------------------------------------------------- 行视图构建

    private fun createRowView(inflater: LayoutInflater, parent: ViewGroup, row: SettingsRow): View =
        when (row) {
            is SettingsRow.Switch -> buildSwitchRow(inflater, parent, row)
            is SettingsRow.TextInput -> buildTextRow(inflater, parent, row)
            is SettingsRow.Choice -> buildValueRow(
                inflater = inflater,
                parent = parent,
                title = row.title,
                subtitle = row.subtitle,
                valueText = row.valueText,
                clickable = true,
                enabled = row.enabled,
                accent = false,
                onClick = row.onClick,
            )
            is SettingsRow.Action -> buildValueRow(
                inflater = inflater,
                parent = parent,
                title = row.title,
                subtitle = row.subtitle,
                valueText = "",
                clickable = true,
                enabled = row.enabled,
                accent = row.accent,
                onClick = row.onClick,
            )
            is SettingsRow.Info -> buildValueRow(
                inflater = inflater,
                parent = parent,
                title = row.title,
                subtitle = row.subtitle,
                valueText = "",
                clickable = false,
                enabled = true,
                accent = false,
                onClick = {},
            )
        }

    private fun buildSwitchRow(
        inflater: LayoutInflater,
        parent: ViewGroup,
        row: SettingsRow.Switch,
    ): View {
        val binding = ItemSettingsSwitchBinding.inflate(inflater, parent, false)
        binding.tvTitle.text = row.title
        setOptionalText(binding.tvSubtitle, row.subtitle)
        binding.swToggle.isChecked = row.checked
        binding.swToggle.isClickable = false
        binding.swToggle.isFocusable = false

        val root = binding.root
        if (row.enabled) {
            root.setOnClickListener {
                val next = !binding.swToggle.isChecked
                binding.swToggle.isChecked = next
                row.onToggle(next)
            }
        } else {
            root.isClickable = false
            root.isFocusable = false
            root.alpha = 0.45f
        }
        return binding.root
    }

    private fun buildTextRow(
        inflater: LayoutInflater,
        parent: ViewGroup,
        row: SettingsRow.TextInput,
    ): View {
        val binding = ItemSettingsTextBinding.inflate(inflater, parent, false)
        binding.tvTitle.text = row.title
        binding.tilInput.hint = row.hint.ifBlank { null }
        if (row.inputType != 0 && binding.etInput.inputType != row.inputType) {
            binding.etInput.inputType = row.inputType
        }
        binding.etInput.setText(row.value)
        binding.etInput.setSelection(binding.etInput.text?.length ?: 0)
        setOptionalText(binding.tvHelper, row.subtitle)
        binding.etInput.doAfterTextChanged { editable ->
            row.onChanged(editable?.toString().orEmpty())
        }
        return binding.root
    }

    private fun buildValueRow(
        inflater: LayoutInflater,
        parent: ViewGroup,
        title: String,
        subtitle: String,
        valueText: String,
        clickable: Boolean,
        enabled: Boolean,
        accent: Boolean,
        onClick: () -> Unit,
    ): View {
        val binding = ItemSettingsValueBinding.inflate(inflater, parent, false)
        val context = binding.root.context
        binding.tvTitle.text = title
        if (accent) {
            binding.tvTitle.setTextColor(ContextCompat.getColor(context, R.color.error))
        }
        setOptionalText(binding.tvSubtitle, subtitle)
        setOptionalText(binding.tvValue, valueText)
        binding.ivChevron.visibility = if (clickable) View.VISIBLE else View.GONE

        val root = binding.root
        if (clickable && enabled) {
            root.setOnClickListener { onClick() }
        } else {
            root.isClickable = false
            root.isFocusable = false
            root.background = null
            if (!enabled) root.alpha = 0.45f
        }
        return binding.root
    }

    private fun buildDivider(parent: ViewGroup): View =
        LayoutInflater.from(parent.context).inflate(R.layout.item_settings_divider, parent, false)

    private fun setOptionalText(view: android.widget.TextView, text: String) {
        if (text.isBlank()) {
            view.visibility = View.GONE
        } else {
            view.visibility = View.VISIBLE
            view.text = text
        }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
