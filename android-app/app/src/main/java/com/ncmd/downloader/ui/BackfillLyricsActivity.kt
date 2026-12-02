package com.ncmd.downloader.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ncmd.downloader.R
import com.ncmd.downloader.core.AppLog
import com.ncmd.downloader.core.LyricsBackfillController
import com.ncmd.downloader.core.SafStore
import com.ncmd.downloader.databinding.ActivityBackfillLyricsBinding
import com.ncmd.downloader.model.BackfillOptions
import com.ncmd.downloader.model.BackfillProgress
import com.ncmd.downloader.model.BackfillStatus
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 补充缺失歌词（修复早期构建在 SAF 模式下丢失 .lrc 的问题）。
 */
class BackfillLyricsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityBackfillLyricsBinding
    private lateinit var adapter: BackfillAdapter
    private var optionsInitialized = false
    private var lastState: BackfillProgress = BackfillProgress()

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val label = SafStore.persistBackfillTree(this, uri)
            LyricsBackfillController.refreshTargetLabel()
            renderTarget()
            Snackbar.make(binding.root, "扫描目录已设置为：$label", Snackbar.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBackfillLyricsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        LyricsBackfillController.init(applicationContext)

        adapter = BackfillAdapter()
        binding.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.rvFiles.adapter = adapter

        binding.toolbar.setNavigationOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        binding.btnTargetChange.setOnClickListener { folderPicker.launch(null) }
        binding.btnTargetReset.setOnClickListener {
            SafStore.clearBackfillTree()
            LyricsBackfillController.refreshTargetLabel()
            renderTarget()
            Snackbar.make(binding.root, getString(R.string.bf_target_reset), Snackbar.LENGTH_SHORT).show()
        }
        binding.btnStart.setOnClickListener { startBackfill() }
        binding.btnStop.setOnClickListener { LyricsBackfillController.cancel() }
        binding.btnShareReport.setOnClickListener { shareReport() }
        binding.btnOpenLogs.setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }

        renderTarget()
        observeState()
    }

    override fun onResume() {
        super.onResume()
        LyricsBackfillController.refreshTargetLabel()
        renderTarget()
        val state = LyricsBackfillController.state.value
        if (state.isBusy) {
            binding.btnStart.isEnabled = false
            binding.btnStop.visibility = View.VISIBLE
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LyricsBackfillController.state.collect { state ->
                    lastState = state
                    render(state)
                }
            }
        }
    }

    private fun renderTarget() {
        val target = SafStore.currentBackfillTarget(this)
        binding.tvTarget.text = "${getString(R.string.bf_target_title)}：${target.label}"
        binding.btnTargetReset.isEnabled = com.ncmd.downloader.core.SettingsStore.backfillTreeUri.isNotBlank()
    }

    private fun render(state: BackfillProgress) {
        if (!optionsInitialized && state.status == BackfillStatus.IDLE) {
            optionsInitialized = true
        }
        val busy = state.isBusy
        binding.btnStart.isEnabled = !busy
        binding.btnStop.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnStart.text = if (busy) getString(R.string.bf_running_hint) else getString(R.string.bf_start)

        binding.cardProgress.visibility = if (state.status == BackfillStatus.IDLE) View.GONE else View.VISIBLE
        binding.layoutList.visibility = if (state.items.isNotEmpty()) View.VISIBLE else View.GONE

        if (state.status != BackfillStatus.IDLE) {
            binding.tvProgressTitle.text = state.message.ifBlank {
                when (state.status) {
                    BackfillStatus.SCANNING -> getString(R.string.bf_scanning)
                    else -> getString(R.string.bf_running_hint)
                }
            }
            if (state.status == BackfillStatus.SCANNING || state.total <= 0) {
                binding.progress.isIndeterminate = true
            } else {
                binding.progress.isIndeterminate = false
                binding.progress.setProgressCompat(state.progressPercent, true)
            }
            binding.tvCounts.text = getString(
                R.string.bf_progress_counts,
                state.processed, state.total, state.exactCount, state.searchCount,
                state.convertedCount, state.skippedCount, state.unmatchedCount, state.failedCount,
            )
            binding.tvCurrent.text = if (state.currentFile.isNotBlank()) {
                getString(R.string.bf_current_file, state.currentFile)
            } else {
                ""
            }
            val shown = state.items.take(MAX_LIST_ITEMS)
            adapter.submitList(shown)
            binding.tvListCapped.visibility = if (state.items.size > MAX_LIST_ITEMS) View.VISIBLE else View.GONE
        }

        val showResult = state.status == BackfillStatus.FINISHED ||
            state.status == BackfillStatus.CANCELLED || state.status == BackfillStatus.FAILED
        binding.cardResult.visibility = if (showResult) View.VISIBLE else View.GONE
        if (showResult) {
            binding.tvSummary.text = buildSummary(state)
        }

        // 运行中保持屏幕常亮
        if (busy) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun buildSummary(state: BackfillProgress): String {
        if (state.status == BackfillStatus.FAILED) {
            return state.message.ifBlank { "任务失败，请查看日志" }
        }
        if (state.status == BackfillStatus.CANCELLED) {
            return "已停止。已写入 ${state.writtenCount} 首歌词（精确保留了已完成的部分）。"
        }
        if (state.total == 0) {
            return getString(R.string.bf_no_files)
        }
        val sb = StringBuilder()
        sb.append(state.message.ifBlank { "处理完成" }).append('\n')
        sb.append("共扫描到 ${state.total} 首缺少歌词的歌曲。\n")
        sb.append("精确恢复 ${state.exactCount} 首，搜索匹配 ${state.searchCount} 首，")
        sb.append("转换 ${state.convertedCount} 首。\n")
        if (state.unmatchedCount > 0) {
            sb.append("有 ${state.unmatchedCount} 首未能匹配，可在下方列表查看原因，或导出报告。")
        }
        return sb.toString()
    }

    private fun startBackfill() {
        if (LyricsBackfillController.state.value.isBusy) {
            Snackbar.make(binding.root, getString(R.string.bf_already_running), Snackbar.LENGTH_SHORT).show()
            return
        }
        val options = BackfillOptions(
            recursive = binding.cbRecursive.isChecked,
            useSearch = binding.cbSearch.isChecked,
            convertLrcTxt = binding.cbConvert.isChecked,
            overwriteLrc = binding.cbOverwrite.isChecked,
        )
        LyricsBackfillController.start(options)
    }

    private fun shareReport() {
        val report = LyricsBackfillController.state.value.report
        if (report.isBlank()) {
            Snackbar.make(binding.root, "暂无报告内容", Snackbar.LENGTH_SHORT).show()
            return
        }
        try {
            val dir = File(cacheDir, "reports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
            val file = File(dir, "ncmd-backfill-report-$stamp.txt")
            file.writeText(report, Charsets.UTF_8)
            val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "补充缺失歌词报告")
                putExtra(Intent.EXTRA_TEXT, report.take(2000))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.bf_report_chooser)))
        } catch (t: Throwable) {
            AppLog.e("Backfill", "分享报告失败", t)
            Snackbar.make(binding.root, getString(R.string.bf_report_failed, t.message ?: t.toString()), Snackbar.LENGTH_LONG).show()
        }
    }

    private fun handleBack() {
        if (LyricsBackfillController.state.value.isBusy) {
            MaterialAlertDialogBuilder(this)
                .setTitle("任务进行中")
                .setMessage("补充歌词任务正在运行，退出将停止任务。已完成的部分会保留。")
                .setPositiveButton("停止并退出") { _, _ ->
                    LyricsBackfillController.cancel()
                    finish()
                }
                .setNegativeButton("继续等待", null)
                .show()
        } else {
            finish()
        }
    }

    companion object {
        private const val MAX_LIST_ITEMS = 300
    }
}
