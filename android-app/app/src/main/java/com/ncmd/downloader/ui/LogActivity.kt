package com.ncmd.downloader.ui

import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ncmd.downloader.R
import com.ncmd.downloader.core.AppLog
import com.ncmd.downloader.core.EngineBridge
import com.ncmd.downloader.databinding.ActivityLogBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 日志页：合并展示 Python 引擎日志与 Kotlin 应用日志。
 *
 * - 引擎日志通过 [EngineBridge.logs] 增量拉取（sinceSeq），应用日志取 [AppLog.snapshot]。
 * - 页面在前台（RESUMED）时每 1.5 秒刷新一次，onPause 后自动停止（repeatOnLifecycle）。
 * - 分享 / 导出优先使用完整文本（[EngineBridge.exportLogText] + [AppLog.text]）。
 */
class LogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLogBinding
    private lateinit var adapter: LogAdapter

    private val engineEntries = mutableListOf<LogEntry>()
    private var engineSeq = 0L
    private var refreshing = false
    private var autoSharePending = false

    /** 导出时在用户选择位置之前先收集好的完整日志文本。 */
    private var pendingExportText = ""
    private var pendingExportName = ""

    private val appLineRegex = Regex(
        """^(\d{2}:\d{2}:\d{2}) \[(DEBUG|INFO|WARN|WARNING|ERROR)\] (.*)""",
        RegexOption.DOT_MATCHES_ALL,
    )

    private val createDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@registerForActivityResult
            val text = pendingExportText
            lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(text.toByteArray(Charsets.UTF_8))
                        } ?: error("openOutputStream returned null")
                    }.exceptionOrNull()?.let { it.message ?: it.toString() }
                }
                if (error == null) {
                    snackbar(getString(R.string.ui_log_saved))
                } else {
                    snackbar(getString(R.string.ui_log_save_failed, error))
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLogBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = LogAdapter()
        binding.rvLogs.layoutManager = LinearLayoutManager(this)
        binding.rvLogs.adapter = adapter
        binding.rvLogs.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateFollowState()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                updateFollowState()
            }
        })
        binding.fabScrollBottom.setOnClickListener {
            scrollToBottom()
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        setupMenu()

        autoSharePending = intent.getBooleanExtra(EXTRA_AUTO_SHARE, false)
        startRefreshLoop()
    }

    /** 仅在前台（RESUMED）时轮询，onPause 自动停止。 */
    private fun startRefreshLoop() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    refreshLogs()
                    delay(REFRESH_INTERVAL_MS)
                }
            }
        }
    }

    private suspend fun refreshLogs() {
        if (refreshing) return
        refreshing = true
        try {
            val page = runCatching { EngineBridge.logs(engineSeq) }.getOrNull()
            if (page != null && page.lines.isNotEmpty()) {
                engineSeq = page.next
                page.lines.forEach { line ->
                    engineEntries.add(
                        LogEntry(
                            time = line.ts,
                            level = line.level,
                            text = "[${line.ts}] [${line.level}] ${line.msg}",
                        ),
                    )
                }
                // 长时间停留在日志页时限制内存占用（引擎侧本身是 2000 行环形缓冲）
                while (engineEntries.size > MAX_ENGINE_ENTRIES) engineEntries.removeAt(0)
            }
            val appEntries = parseAppLogEntries(AppLog.snapshot())
            val merged = (engineEntries + appEntries).sortedBy { it.time }
            val wasAtBottom = adapter.itemCount == 0 || !binding.rvLogs.canScrollVertically(1)
            adapter.submit(merged)
            binding.tvEmpty.visibility = if (merged.isEmpty()) View.VISIBLE else View.GONE
            if (wasAtBottom) {
                scrollToBottom()
            } else {
                updateFollowState()
            }
            if (autoSharePending) {
                autoSharePending = false
                shareLogs()
            }
        } finally {
            refreshing = false
        }
    }

    private fun parseAppLogEntries(lines: List<String>): List<LogEntry> = lines.map { line ->
        val match = appLineRegex.find(line)
        if (match != null) {
            LogEntry(
                time = match.groupValues[1],
                level = match.groupValues[2],
                text = line,
            )
        } else {
            LogEntry(time = "", level = "INFO", text = line)
        }
    }

    private fun scrollToBottom() {
        binding.rvLogs.post {
            val count = adapter.itemCount
            if (count > 0) binding.rvLogs.scrollToPosition(count - 1)
            binding.rvLogs.post { updateFollowState() }
        }
    }

    /** 根据当前位置只在未处于底部时显示“回到底部”箭头。 */
    private fun updateFollowState() {
        val atBottom = !binding.rvLogs.canScrollVertically(1)
        val showButton = !atBottom && adapter.itemCount > 0
        binding.fabScrollBottom.visibility = if (showButton) View.VISIBLE else View.GONE
    }

    // ---------------------------------------------------------------- 工具栏

    private fun setupMenu() {
        val menu = binding.toolbar.menu
        menu.clear()
        menu.add(Menu.NONE, MENU_REFRESH, MENU_ORDER_REFRESH, getString(R.string.ui_log_refresh)).apply {
            setIcon(R.drawable.ic_refresh)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
        menu.add(Menu.NONE, MENU_SHARE, MENU_ORDER_SHARE, getString(R.string.ui_log_share)).apply {
            setIcon(R.drawable.ic_share)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
        menu.add(Menu.NONE, MENU_SAVE, MENU_ORDER_SAVE, getString(R.string.ui_log_save)).apply {
            setIcon(R.drawable.ic_ui_save)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
        menu.add(Menu.NONE, MENU_CLEAR, MENU_ORDER_CLEAR, getString(R.string.ui_log_clear)).apply {
            setIcon(R.drawable.ic_delete)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_REFRESH -> {
                    lifecycleScope.launch { refreshLogs() }
                    true
                }
                MENU_SHARE -> {
                    shareLogs()
                    true
                }
                MENU_SAVE -> {
                    startSaveLog()
                    true
                }
                MENU_CLEAR -> {
                    confirmClearLogs()
                    true
                }
                else -> false
            }
        }
    }

    // ---------------------------------------------------------------- 分享 / 导出 / 清空

    /** 收集完整日志文本：引擎导出文本 + 应用日志文本。 */
    private suspend fun collectLogText(): String {
        val engineText = runCatching { EngineBridge.exportLogText() }.getOrElse { "" }
        val appText = AppLog.text()
        return buildString {
            append(getString(R.string.ui_log_export_header_engine)).append('\n')
            append(if (engineText.isBlank()) getString(R.string.ui_log_export_none) else engineText)
            if (!endsWith('\n')) append('\n')
            append(getString(R.string.ui_log_export_header_app)).append('\n')
            append(appText)
        }
    }

    /** 写入 cacheDir/logs 并通过 FileProvider 分享。 */
    private fun shareLogs() {
        lifecycleScope.launch {
            snackbar(getString(R.string.ui_log_collecting))
            val text = collectLogText()
            val file = withContext(Dispatchers.IO) { writeCacheFile(text) }
            if (file == null) {
                snackbar(getString(R.string.ui_log_create_file_failed))
                return@launch
            }
            val uri = runCatching {
                FileProvider.getUriForFile(this@LogActivity, "$packageName.fileprovider", file)
            }.getOrNull()
            if (uri == null) {
                snackbar(getString(R.string.ui_log_create_file_failed))
                return@launch
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.ui_log_share_subject))
                putExtra(Intent.EXTRA_TEXT, getString(R.string.ui_log_share_text))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                startActivity(Intent.createChooser(send, getString(R.string.ui_log_share_chooser)))
            }.onFailure {
                snackbar(getString(R.string.ui_log_share_failed, it.message ?: it.toString()))
            }
        }
    }

    /** 使用 CreateDocument 让用户选择保存位置。 */
    private fun startSaveLog() {
        lifecycleScope.launch {
            pendingExportText = collectLogText()
            pendingExportName = getString(
                R.string.ui_log_save_name,
                SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()),
            )
            createDocument.launch(pendingExportName)
        }
    }

    private fun confirmClearLogs() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ui_log_clear_title)
            .setMessage(R.string.ui_log_clear_message)
            .setPositiveButton(R.string.ui_log_clear_confirm) { _, _ ->
                lifecycleScope.launch {
                    runCatching { EngineBridge.clearLogs() }
                    AppLog.clear()
                    engineEntries.clear()
                    engineSeq = 0L
                    adapter.submit(emptyList())
                    binding.tvEmpty.visibility = View.VISIBLE
                    binding.fabScrollBottom.visibility = View.GONE
                    snackbar(getString(R.string.ui_log_cleared))
                }
            }
            .setNegativeButton(R.string.ui_action_cancel, null)
            .show()
    }

    private fun writeCacheFile(text: String): File? = try {
        val dir = File(cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        File(dir, "ncmd-log-$stamp.txt").apply { writeText(text) }
    } catch (_: Throwable) {
        null
    }

    private fun snackbar(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        /** 由设置页“导出日志”跳转时带上，进入页面首次刷新后自动发起分享。 */
        const val EXTRA_AUTO_SHARE = "auto_share"

        private const val REFRESH_INTERVAL_MS = 1500L
        private const val MAX_ENGINE_ENTRIES = 2000
        private const val MENU_REFRESH = 1
        private const val MENU_SHARE = 2
        private const val MENU_SAVE = 3
        private const val MENU_CLEAR = 4
        private const val MENU_ORDER_REFRESH = 1
        private const val MENU_ORDER_SHARE = 2
        private const val MENU_ORDER_SAVE = 3
        private const val MENU_ORDER_CLEAR = 4
    }
}
