package com.ncmd.downloader.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ncmd.downloader.R
import com.ncmd.downloader.core.DownloadController
import com.ncmd.downloader.core.DownloadListStore
import com.ncmd.downloader.core.EngineBridge
import com.ncmd.downloader.core.ImageLoader
import com.ncmd.downloader.core.SafStore
import com.ncmd.downloader.core.SettingsStore
import com.ncmd.downloader.core.Ui
import com.ncmd.downloader.databinding.ActivityMainBinding
import com.ncmd.downloader.databinding.DialogConfirmDownloadBinding
import com.ncmd.downloader.model.ResolveResult
import com.ncmd.downloader.model.SongSummary
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var trackAdapter: TrackAdapter
    private var lastExpandClick = 0L
    private var detailsExpanded = false
    private var pendingResolve: ResolveResult? = null
    private var lastAccountRefresh = 0L

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val label = SafStore.persistTree(this, uri)
            DownloadController.refreshTargetLabel()
            renderStaticLabels()
            Snackbar.make(binding.root, "下载位置已设置为：$label", Snackbar.LENGTH_LONG).show()
        }
    }

    private val loginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val cookie = result.data?.getStringExtra(LoginWebActivity.EXTRA_COOKIE)
        if (!cookie.isNullOrBlank()) {
            lifecycleScope.launch { DownloadController.loginWithCookie(cookie) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        trackAdapter = TrackAdapter()
        binding.rvTracks.layoutManager = LinearLayoutManager(this)
        binding.rvTracks.adapter = trackAdapter

        setupToolbar()
        setupListeners()
        renderStaticLabels()
        observeUi()
        maybeShowFirstRunGuide()
    }

    override fun onResume() {
        super.onResume()
        renderStaticLabels()
        // 在前台尝试自动续传未完成任务（Android 12+ 前台服务启动限制）
        if (DownloadController.ui.value.initialized) DownloadController.autoResumeIfPending()
        // 每 60 秒最多刷新一次账号状态
        if (System.currentTimeMillis() - lastAccountRefresh > 60_000) {
            lastAccountRefresh = System.currentTimeMillis()
            DownloadController.refreshAccount()
        }
    }

    // ---------------------------------------------------------------- UI 初始化

    private fun setupToolbar() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_url_download -> {
                    binding.scroll.smoothScrollTo(0, 0)
                    binding.tilLink.requestFocus()
                    true
                }
                R.id.action_search -> {
                    startActivity(Intent(this, SearchActivity::class.java)); true
                }
                R.id.action_download_list -> {
                    startActivity(Intent(this, DownloadListActivity::class.java)); true
                }
                R.id.action_settings -> {
                    startActivity(Intent(this, SettingsActivity::class.java)); true
                }
                R.id.action_log -> {
                    startActivity(Intent(this, LogActivity::class.java)); true
                }
                R.id.action_help -> {
                    startActivity(Intent(this, HelpActivity::class.java)); true
                }
                else -> false
            }
        }
    }

    private fun setupListeners() {
        binding.btnLogin.setOnClickListener { onLoginClicked() }
        binding.btnStart.setOnClickListener { onStartDownloadClicked() }
        binding.btnOpenHelp.setOnClickListener {
            startActivity(Intent(this, HelpActivity::class.java))
        }
        binding.btnExpand.setOnClickListener { toggleDetails() }
        binding.btnPause.setOnClickListener { DownloadController.pause() }
        binding.btnResume.setOnClickListener { DownloadController.resume() }
        binding.btnCancel.setOnClickListener { confirmCancelTask() }
        binding.tvTarget.setOnClickListener { folderPicker.launch(null) }
        binding.tvQuality.setOnClickListener { openQualityPicker() }

        binding.etLink.setOnEditorActionListener { _, _, _ -> false }
        binding.tilLink.setEndIconOnClickListener { pasteFromClipboard() }
    }

    private fun onLoginClicked() {
        val account = DownloadController.ui.value.account
        if (account?.loggedIn == true) {
            MaterialAlertDialogBuilder(this)
                .setTitle(account.displayName)
                .setMessage("UID：${account.uid}\nVIP 状态：${account.vipLabel}\n\n可以重新登录或退出当前账号。")
                .setPositiveButton("重新登录") { _, _ -> launchWebLogin() }
                .setNeutralButton("退出登录") { _, _ ->
                    lifecycleScope.launch { DownloadController.logout() }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        } else {
            launchWebLogin()
        }
    }

    private fun launchWebLogin() {
        loginLauncher.launch(Intent(this, LoginWebActivity::class.java))
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        if (text.isNullOrBlank()) {
            Snackbar.make(binding.root, "剪贴板为空", Snackbar.LENGTH_SHORT).show()
            return
        }
        binding.etLink.setText(text)
        binding.etLink.setSelection(text.length)
        Snackbar.make(binding.root, "已粘贴剪贴板内容", Snackbar.LENGTH_SHORT).show()
    }

    private fun openQualityPicker() {
        val labels = arrayOf(
            "标准 (128k)", "较高 (192k)", "极高 (320k)", "无损 (FLAC)", "Hi-Res", "母带"
        )
        val values = arrayOf(
            SettingsStore.QUALITY_STANDARD, SettingsStore.QUALITY_HIGHER, SettingsStore.QUALITY_EXHIGH,
            SettingsStore.QUALITY_LOSSLESS, SettingsStore.QUALITY_HIRES, SettingsStore.QUALITY_JYMASTER
        )
        val checked = values.indexOf(SettingsStore.quality).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("选择音质")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                SettingsStore.quality = values[which]
                dialog.dismiss()
                renderStaticLabels()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renderStaticLabels() {
        binding.tvQuality.text = getString(R.string.home_quality, SettingsStore.qualityLabel())
        binding.tvTarget.text = getString(R.string.home_target, SafStore.currentLabel(this))
        val account = DownloadController.ui.value.account
        binding.btnLogin.text = if (account?.loggedIn == true) "账号" else getString(R.string.home_login)
    }

    // ---------------------------------------------------------------- 状态渲染

    private fun observeUi() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadController.ui.collect { state ->
                        renderAccount(state.account)
                        renderDownload(state.download)
                        binding.progressBusy.visibility = if (state.busy != null) View.VISIBLE else View.GONE
                        binding.btnStart.isEnabled = state.busy == null
                        if (state.busy != null) {
                            binding.btnStart.text = state.busy
                        } else {
                            binding.btnStart.text = getString(R.string.start_download)
                        }
                        if (state.targetLabel.isNotBlank() || state.initialized) renderStaticLabels()
                        if (state.initialized) DownloadController.autoResumeIfPending()
                    }
                }
                launch {
                    DownloadController.messages.collect { msg ->
                        Snackbar.make(binding.root, msg, Snackbar.LENGTH_LONG).show()
                    }
                }
                launch {
                    DownloadListStore.items.collect { list ->
                        val title = if (list.isNotEmpty()) {
                            getString(R.string.menu_download_list) + "(${list.size})"
                        } else {
                            getString(R.string.menu_download_list)
                        }
                        binding.toolbar.menu.findItem(R.id.action_download_list)?.title = title
                    }
                }
            }
        }
    }

    private fun renderAccount(account: com.ncmd.downloader.model.AccountInfo?) {
        if (account == null) {
            binding.tvAccountName.text = getString(R.string.home_not_login)
            binding.tvAccountSub.text = getString(R.string.home_login_hint)
            binding.tvVipBadge.visibility = View.GONE
            binding.ivAvatar.setImageResource(R.drawable.ic_account)
            binding.ivAvatar.setPadding(dp(12), dp(12), dp(12), dp(12))
            return
        }
        binding.tvAccountName.text = account.displayName
        val sub = buildString {
            if (account.loggedIn) {
                append("UID：${account.uid} · VIP：${account.vipLabel}")
                if (account.level > 0) append(" · Lv.${account.level}")
            } else if (account.anonymous) {
                append(getString(R.string.home_anonymous))
            } else {
                append(getString(R.string.home_login_hint))
            }
        }
        binding.tvAccountSub.text = sub
        binding.tvVipBadge.visibility = if (account.isVip) View.VISIBLE else View.GONE
        binding.tvVipBadge.text = account.vipLabel
        if (account.avatarUrl.isNotBlank()) {
            binding.ivAvatar.setPadding(0, 0, 0, 0)
            ImageLoader.load(binding.ivAvatar, account.avatarUrl, R.drawable.ic_account)
        } else {
            binding.ivAvatar.setImageResource(R.drawable.ic_account)
            binding.ivAvatar.setPadding(dp(12), dp(12), dp(12), dp(12))
        }
    }

    private fun renderDownload(state: com.ncmd.downloader.model.DownloadState?) {
        if (state == null || !state.hasTask) {
            binding.cardProgress.visibility = View.GONE
            binding.rvTracks.visibility = View.GONE
            updateKeepScreenOn(false)
            return
        }
        binding.cardProgress.visibility = View.VISIBLE
        val task = state.task
        binding.tvTaskTitle.text = task?.title ?: getString(R.string.home_progress_title)
        binding.tvTargetLabel.text = getString(R.string.home_target, SafStore.currentLabel(this))

        val percent = state.progressPercent
        binding.progressOverall.isIndeterminate = state.isRunning && state.bytes.total <= 0
        binding.progressOverall.setProgressCompat(percent, true)

        val statusText = buildString {
            if (state.isPaused) append("已暂停") else if (state.isRunning) append("下载中") else when (state.status) {
                "completed" -> append("已完成")
                "failed" -> append("下载失败")
                "cancelled" -> append("已取消")
                else -> append(state.status)
            }
            append(" · ")
            append("${state.counts.done + state.counts.skipped}/${state.counts.total} 首")
            if (state.counts.failed > 0) append(" · 失败 ${state.counts.failed}")
            if (state.isRunning) {
                if (state.bytes.speed > 0) append(" · ${Ui.formatSpeed(state.bytes.speed)}")
                if (state.bytes.etaSeconds >= 0) append(" · 剩余 ${Ui.formatEta(state.bytes.etaSeconds)}")
            }
            append(" · $percent%")
        }
        binding.tvTaskStatus.text = statusText

        binding.btnPause.visibility = if (state.isPaused || state.isFinished) View.GONE else View.VISIBLE
        binding.btnResume.visibility = if (state.isPaused) View.VISIBLE else View.GONE
        binding.btnCancel.visibility = if (state.isFinished) View.GONE else View.VISIBLE
        if (state.isFinished && state.status != "completed") {
            binding.btnResume.visibility = if (state.counts.failed > 0) View.VISIBLE else View.GONE
        }

        if (state.items.isNotEmpty()) {
            binding.rvTracks.visibility = if (detailsExpanded) View.VISIBLE else View.GONE
            trackAdapter.submitList(state.items)
            // 自动滚动到第一个进行中的条目
            if (detailsExpanded) {
                val activeIndex = state.items.indexOfFirst { it.isActive }
                if (activeIndex >= 0) binding.rvTracks.scrollToPosition(activeIndex)
            }
        }
        binding.btnExpand.visibility = View.VISIBLE
        binding.btnExpand.setImageResource(
            if (detailsExpanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more
        )
        updateKeepScreenOn(state.isRunning && SettingsStore.keepScreenOn)
    }

    private fun toggleDetails() {
        detailsExpanded = !detailsExpanded
        val state = DownloadController.ui.value.download
        if (state != null) {
            binding.layoutDetails.visibility = if (detailsExpanded) View.VISIBLE else View.GONE
            binding.rvTracks.visibility = if (detailsExpanded) View.VISIBLE else View.GONE
            binding.btnExpand.setImageResource(
                if (detailsExpanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more
            )
        }
    }

    // ---------------------------------------------------------------- 下载流程

    private fun onStartDownloadClicked() {
        val text = binding.etLink.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Snackbar.make(binding.root, "请先粘贴网易云音乐链接或 ID", Snackbar.LENGTH_LONG).show()
            return
        }
        hideKeyboard()
        val account = DownloadController.ui.value.account
        if (account?.loggedIn != true) {
            MaterialAlertDialogBuilder(this)
                .setTitle("尚未登录")
                .setMessage("登录后可以下载完整歌单、无损音质。当前为匿名会话，只能尝试下载免费歌曲。\n\n是否先去登录？")
                .setPositiveButton("去登录") { _, _ -> launchWebLogin() }
                .setNeutralButton("仍然继续") { _, _ -> doResolve(text) }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        doResolve(text)
    }

    private fun doResolve(text: String) {
        lifecycleScope.launch {
            try {
                // full=true：歌单等资源获取完整曲目，便于整体加入统一下载列表
                val result = DownloadController.resolve(text, full = true)
                pendingResolve = result
                showConfirmDialog(result)
            } catch (t: Throwable) {
                Snackbar.make(binding.root, t.message ?: "解析失败", Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun showConfirmDialog(result: ResolveResult) {
        val dialogBinding = DialogConfirmDownloadBinding.inflate(layoutInflater)
        dialogBinding.tvTitle.text = result.title
        dialogBinding.tvSubtitle.text = result.subtitle.ifBlank { result.kindLabel }
        dialogBinding.tvKind.text = result.kindLabel
        dialogBinding.tvCount.text = getString(R.string.confirm_count_value, result.trackCount)
        dialogBinding.tvQuality.text = SettingsStore.qualityLabel()
        dialogBinding.tvTarget.text = SafStore.currentLabel(this)
        ImageLoader.load(dialogBinding.ivCover, result.cover, R.drawable.ic_music_note)

        val previewTracks = result.tracks.take(8)
        val preview = buildString {
            append(getString(R.string.confirm_preview, previewTracks.size))
            previewTracks.forEachIndexed { index, track ->
                append("\n${index + 1}. ${track.title}")
                if (track.artists.isNotBlank()) append(" - ${track.artists}")
            }
            if (result.trackCount > previewTracks.size) {
                append("\n" + getString(R.string.confirm_more, result.trackCount))
            }
        }
        dialogBinding.tvPreview.text = preview

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_add_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.add_to_download_list) { _, _ -> addToDownloadList(result) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun addToDownloadList(result: ResolveResult) {
        val tracks = result.tracks.map { track ->
            SongSummary(
                id = track.id,
                title = track.title,
                artists = track.artists,
                album = track.album,
                durationMs = track.durationMs,
                cover = track.cover,
                fee = 0,
            )
        }
        val added = DownloadListStore.addAll(tracks)
        if (added > 0) {
            Snackbar.make(
                binding.root,
                getString(R.string.download_list_added_from_url, added),
                Snackbar.LENGTH_LONG,
            ).setAction(R.string.download_list_view) {
                startActivity(Intent(this, DownloadListActivity::class.java))
            }.show()
        } else {
            Snackbar.make(binding.root, R.string.already_in_download_list, Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun confirmCancelTask() {
        MaterialAlertDialogBuilder(this)
            .setTitle("取消下载？")
            .setMessage("已下载完成的歌曲会保留，未完成的部分将被清理，无法续传。")
            .setPositiveButton("取消任务") { _, _ -> DownloadController.cancel() }
            .setNegativeButton("继续下载", null)
            .show()
    }

    private fun maybeShowFirstRunGuide() {
        if (SettingsStore.firstRunDone) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.home_first_run_title)
            .setMessage(R.string.home_first_run_message)
            .setPositiveButton(R.string.home_first_run_go) { _, _ ->
                SettingsStore.firstRunDone = true
                launchWebLogin()
            }
            .setNegativeButton("稍后再说") { _, _ -> SettingsStore.firstRunDone = true }
            .setNeutralButton("先做保活设置") { _, _ ->
                SettingsStore.firstRunDone = true
                startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_FOCUS_KEEPALIVE, true))
            }
            .show()
    }

    // ---------------------------------------------------------------- 工具

    private fun updateKeepScreenOn(keepOn: Boolean) {
        if (keepOn) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(binding.etLink.windowToken, 0)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
