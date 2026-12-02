package com.ncmd.downloader.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ncmd.downloader.BuildConfig
import com.ncmd.downloader.R
import com.ncmd.downloader.core.AppLog
import com.ncmd.downloader.core.DownloadController
import com.ncmd.downloader.core.EngineBridge
import com.ncmd.downloader.core.SafStore
import com.ncmd.downloader.core.SaveTarget
import com.ncmd.downloader.core.SettingsStore
import com.ncmd.downloader.databinding.ActivitySettingsBinding
import com.ncmd.downloader.databinding.ItemSettingsTextBinding
import com.ncmd.downloader.model.AccountInfo
import com.ncmd.downloader.model.EngineVersions
import com.ncmd.downloader.model.NetworkTestResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 设置页：分类卡片 + 实时搜索。
 *
 * - 所有开关 / 选择项都在这里呈现（账号、下载、保活、日志与调试、关于与帮助）。
 * - 搜索按"行标题 / 描述 / keywords 别名 / 分类标题"实时过滤，分类标题保留。
 * - [EXTRA_FOCUS_KEEPALIVE] 为 true 时滚动并对"保活"分类卡片做高亮。
 * - 大部分设置写入 [SettingsStore] 后由 [DownloadController] 的监听器自动下发引擎配置，
 *   SAF 目录与账号相关动作需要显式刷新。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var adapter: SettingsAdapter
    private var focusKeepAlive = false
    private var focusApplied = false

    private val folderPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            val label = SafStore.persistTree(this, uri)
            DownloadController.refreshTargetLabel()
            refreshRows()
            if (label.isBlank()) {
                snackbar(getString(R.string.ui_settings_save_failed))
            } else {
                snackbar(getString(R.string.ui_settings_save_changed, label))
            }
        }

    private val loginLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val cookie = result.data?.getStringExtra(LoginWebActivity.EXTRA_COOKIE)
            if (!cookie.isNullOrBlank()) performCookieLogin(cookie)
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshRows()
            if (!granted) snackbar(getString(R.string.ui_settings_notification_denied))
        }

    private val batteryLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshRows()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = SettingsAdapter()
        binding.rvSettings.layoutManager = LinearLayoutManager(this)
        binding.rvSettings.adapter = adapter

        setupToolbar()
        setupSearch()
        observeState()

        focusKeepAlive = intent.getBooleanExtra(EXTRA_FOCUS_KEEPALIVE, false)
        refreshRows()
    }

    override fun onResume() {
        super.onResume()
        // 电池优化 / 通知权限可能在系统设置页被修改，回到页面时刷新状态
        refreshRows()
    }

    // ---------------------------------------------------------------- 初始设置

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener { finish() }
    }

    private fun setupSearch() {
        binding.etSearch.doAfterTextChanged { refreshRows() }
        binding.etSearch.setOnEditorActionListener { _, _, _ ->
            binding.etSearch.clearFocus()
            true
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var lastKey: String? = null
                launch {
                    DownloadController.ui.collect { state ->
                        val key = buildString {
                            append(state.account?.uid).append('|')
                            append(state.account?.loggedIn).append('|')
                            append(state.account?.nickname).append('|')
                            append(state.account?.vipLabel).append('|')
                            append(state.loginExpired).append('|')
                            append(state.targetLabel).append('|')
                            append(state.versions).append('|')
                            append(state.initialized)
                        }
                        if (key != lastKey) {
                            lastKey = key
                            refreshRows()
                        }
                    }
                }
                launch {
                    DownloadController.messages.collect { msg ->
                        Snackbar.make(binding.root, msg, Snackbar.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 列表刷新

    private fun refreshRows() {
        if (!::adapter.isInitialized) return
        val query = binding.etSearch.text?.toString()?.trim().orEmpty()
        val all = buildGroups()
        val filtered = if (query.isBlank()) {
            all
        } else {
            all.mapNotNull { group ->
                if (group.title.contains(query, ignoreCase = true)) {
                    group
                } else {
                    val rows = group.rows.filter { it.matches(query) }
                    if (rows.isEmpty()) null else SettingsGroup(group.id, group.title, rows)
                }
            }
        }
        adapter.submit(filtered)
        binding.tvEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        applyFocusKeepAliveIfNeeded(filtered)
    }

    private fun applyFocusKeepAliveIfNeeded(groups: List<SettingsGroup>) {
        if (!focusKeepAlive || focusApplied) return
        val index = groups.indexOfFirst { it.id == GROUP_KEEPALIVE }
        if (index < 0) return
        focusApplied = true
        adapter.setHighlightedGroup(GROUP_KEEPALIVE)
        binding.rvSettings.post {
            (binding.rvSettings.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(index, 0)
            snackbar(getString(R.string.ui_settings_locate_keepalive))
        }
        lifecycleScope.launch {
            delay(2600)
            adapter.setHighlightedGroup(null)
        }
    }

    private fun buildGroups(): List<SettingsGroup> {
        val state = DownloadController.ui.value
        return listOf(
            SettingsGroup(GROUP_ACCOUNT, getString(R.string.ui_settings_category_account), buildAccountRows(state.account)),
            SettingsGroup(GROUP_DOWNLOAD, getString(R.string.ui_settings_category_download), buildDownloadRows()),
            SettingsGroup(GROUP_KEEPALIVE, getString(R.string.ui_settings_category_keepalive), buildKeepAliveRows()),
            SettingsGroup(GROUP_LOG, getString(R.string.ui_settings_category_log_debug), buildLogRows(state.versions)),
            SettingsGroup(GROUP_ABOUT, getString(R.string.ui_settings_category_about), buildAboutRows()),
        )
    }

    // ---------------------------------------------------------------- 账号

    private fun buildAccountRows(account: AccountInfo?): List<SettingsRow> {
        val state = DownloadController.ui.value
        val expired = state.loginExpired
        val statusSubtitle = if (account == null) {
            getString(R.string.ui_settings_account_not_login)
        } else if (!account.loggedIn) {
            if (expired) getString(R.string.ui_settings_account_expired)
            else getString(R.string.ui_settings_account_not_login)
        } else {
            buildString {
                append(getString(R.string.ui_settings_account_logged_in, account.displayName))
                append('\n')
                append(getString(R.string.ui_settings_account_uid, account.uid))
                if (account.isVip) {
                    append(" · ")
                    append(getString(R.string.ui_settings_account_vip, account.vipLabel))
                }
                if (account.level > 0) {
                    append(" · ")
                    append(getString(R.string.ui_settings_account_level, account.level))
                }
                if (expired) {
                    append('\n')
                    append(getString(R.string.ui_settings_account_expired))
                }
            }
        }
        val loggedIn = account?.loggedIn == true

        return listOf(
            SettingsRow.Info(
                id = "account_status",
                title = getString(R.string.ui_settings_account_status),
                subtitle = statusSubtitle,
                keywords = "账号 登录 状态 cookie uid vip account status login",
            ),
            SettingsRow.Action(
                id = "account_login",
                title = getString(
                    if (loggedIn) R.string.ui_settings_relogin else R.string.ui_settings_login_web,
                ),
                subtitle = getString(
                    if (loggedIn) R.string.ui_settings_relogin_sub else R.string.ui_settings_login_sub,
                ),
                keywords = "登录 扫码 手机号 cookie 账号 login 重新登录",
                onClick = { launchWebLogin() },
            ),
            SettingsRow.Action(
                id = "account_manual_cookie",
                title = getString(R.string.ui_settings_manual_cookie),
                subtitle = getString(R.string.ui_settings_manual_cookie_sub),
                keywords = "cookie 手动 粘贴 music_u token 账号 login",
                onClick = { promptManualCookie() },
            ),
            SettingsRow.Action(
                id = "account_logout",
                title = getString(R.string.ui_settings_logout),
                subtitle = getString(
                    if (loggedIn) R.string.ui_settings_logout_sub else R.string.ui_settings_logout_disabled_sub,
                ),
                keywords = "退出 注销 登出 cookie logout 账号",
                enabled = loggedIn,
                accent = true,
                onClick = { confirmLogout() },
            ),
            SettingsRow.Action(
                id = "account_refresh",
                title = getString(R.string.ui_settings_refresh_account),
                subtitle = getString(R.string.ui_settings_refresh_account_sub),
                keywords = "刷新 账号 信息 refresh account",
                onClick = { refreshAccount() },
            ),
        )
    }

    private fun launchWebLogin() {
        loginLauncher.launch(Intent(this, LoginWebActivity::class.java))
    }

    private fun promptManualCookie() {
        showTextInputDialog(
            title = getString(R.string.ui_login_manual_title),
            initial = "",
            hint = getString(R.string.ui_login_cookie_hint),
            helper = getString(R.string.ui_login_manual_message),
        ) { input ->
            if (input.isBlank()) {
                snackbar(getString(R.string.ui_login_cookie_empty))
            } else {
                performCookieLogin(input)
            }
        }
    }

    private fun performCookieLogin(cookie: String) {
        lifecycleScope.launch {
            val ok = DownloadController.loginWithCookie(cookie)
            refreshRows()
            snackbar(
                getString(
                    if (ok) R.string.ui_settings_login_success else R.string.ui_settings_login_failed,
                ),
            )
        }
    }

    private fun refreshAccount() {
        DownloadController.refreshAccount()
        snackbar(getString(R.string.ui_settings_refresh_account_started))
    }

    private fun confirmLogout() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ui_settings_logout_confirm_title)
            .setMessage(R.string.ui_settings_logout_confirm_message)
            .setPositiveButton(R.string.ui_settings_logout_confirm) { _, _ ->
                lifecycleScope.launch {
                    DownloadController.logout()
                    refreshRows()
                }
            }
            .setNegativeButton(R.string.ui_action_cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- 下载

    private fun buildDownloadRows(): List<SettingsRow> {
        val rows = mutableListOf<SettingsRow>()

        val target = SafStore.currentTarget(this)
        val targetLabel = when (target) {
            is SaveTarget.AppDir -> target.label
            is SaveTarget.Tree -> target.label
        }
        val saveSubtitle = buildString {
            append(getString(R.string.ui_settings_save_current, targetLabel))
            if (target is SaveTarget.AppDir) {
                append('\n')
                append(getString(R.string.ui_settings_save_path, target.dir.absolutePath))
            }
            append('\n')
            append(getString(R.string.ui_settings_save_location_sub))
        }
        rows += SettingsRow.Action(
            id = "download_save_location",
            title = getString(R.string.ui_settings_save_location),
            subtitle = saveSubtitle,
            keywords = "保存 位置 目录 文件夹 路径 存储 sd 卡 saf folder path storage",
            onClick = { folderPicker.launch(null) },
        )
        rows += SettingsRow.Action(
            id = "download_save_reset",
            title = getString(R.string.ui_settings_save_reset),
            subtitle = getString(R.string.ui_settings_save_reset_sub),
            keywords = "恢复 默认 应用 私有 目录 重置 save reset app dir",
            enabled = SettingsStore.saveMode == SettingsStore.MODE_SAF,
            onClick = {
                SafStore.useAppDir()
                DownloadController.refreshTargetLabel()
                refreshRows()
                snackbar(getString(R.string.ui_settings_save_reset_done))
            },
        )
        rows += SettingsRow.Choice(
            id = "download_quality",
            title = getString(R.string.ui_settings_quality),
            subtitle = getString(R.string.ui_settings_quality_sub),
            valueText = SettingsStore.qualityLabel(),
            keywords = "音质 音效 码率 无损 hires 母带 quality 320 flac",
            onClick = { pickQuality() },
        )
        rows += SettingsRow.Choice(
            id = "download_concurrency",
            title = getString(R.string.ui_settings_concurrency),
            subtitle = getString(R.string.ui_settings_concurrency_sub),
            valueText = getString(R.string.ui_settings_concurrency_option, SettingsStore.concurrency),
            keywords = "同时 并发 线程 数量 concurrency thread",
            onClick = { pickConcurrency() },
        )
        rows += SettingsRow.Choice(
            id = "download_template",
            title = getString(R.string.ui_settings_template),
            subtitle = getString(R.string.ui_settings_template_sub),
            valueText = SettingsStore.template,
            keywords = "命名 模板 文件名 格式 template name",
            onClick = { pickTemplate() },
        )
        rows += SettingsRow.Switch(
            id = "download_lyrics",
            title = getString(R.string.ui_settings_lyrics),
            subtitle = getString(R.string.ui_settings_lyrics_sub),
            keywords = "歌词 lrc lyrics",
            checked = SettingsStore.lyrics,
            onToggle = {
                SettingsStore.lyrics = it
                refreshRows()
            },
        )
        rows += SettingsRow.Switch(
            id = "download_tag_audio",
            title = getString(R.string.ui_settings_tag_audio),
            subtitle = getString(R.string.ui_settings_tag_audio_sub),
            keywords = "标签 音频 id3 tag mutagen",
            checked = SettingsStore.tagAudio,
            onToggle = {
                SettingsStore.tagAudio = it
                refreshRows()
            },
        )
        rows += SettingsRow.Switch(
            id = "download_save_cover",
            title = getString(R.string.ui_settings_save_cover),
            subtitle = getString(R.string.ui_settings_save_cover_sub),
            keywords = "封面 图片 cover image",
            checked = SettingsStore.saveCover,
            onToggle = {
                SettingsStore.saveCover = it
                refreshRows()
            },
        )
        rows += SettingsRow.Switch(
            id = "download_per_list_folder",
            title = getString(R.string.ui_settings_per_list_folder),
            subtitle = getString(R.string.ui_settings_per_list_folder_sub),
            keywords = "子文件夹 歌单 专辑 归档 folder playlist",
            checked = SettingsStore.perListFolder,
            onToggle = {
                SettingsStore.perListFolder = it
                refreshRows()
            },
        )
        rows += SettingsRow.Choice(
            id = "download_retries",
            title = getString(R.string.ui_settings_retries),
            subtitle = getString(R.string.ui_settings_retries_sub),
            valueText = getString(R.string.ui_settings_retries_option, SettingsStore.retries),
            keywords = "重试 次数 retry",
            onClick = { pickRetries() },
        )
        rows += SettingsRow.Switch(
            id = "download_skip_existing",
            title = getString(R.string.ui_settings_skip_existing),
            subtitle = getString(R.string.ui_settings_skip_existing_sub),
            keywords = "跳过 已存在 skip existing",
            checked = SettingsStore.skipExisting,
            onToggle = {
                SettingsStore.skipExisting = it
                refreshRows()
            },
        )
        rows += SettingsRow.Switch(
            id = "download_auto_resume",
            title = getString(R.string.ui_settings_auto_resume),
            subtitle = getString(R.string.ui_settings_auto_resume_sub),
            keywords = "续传 自动 恢复 resume auto",
            checked = SettingsStore.autoResume,
            onToggle = {
                SettingsStore.autoResume = it
                refreshRows()
            },
        )
        rows += SettingsRow.Switch(
            id = "download_wifi_only",
            title = getString(R.string.ui_settings_wifi_only),
            subtitle = getString(R.string.ui_settings_wifi_only_sub),
            keywords = "wifi 无线 网络 移动数据 流量 network",
            checked = SettingsStore.wifiOnly,
            onToggle = {
                SettingsStore.wifiOnly = it
                refreshRows()
            },
        )
        rows += SettingsRow.Action(
            id = "download_backfill_lyrics",
            title = getString(R.string.bf_entry_title),
            subtitle = getString(R.string.bf_entry_sub),
            keywords = "补充 缺失 歌词 lrc 修复 旧版 扫描 backfill lyrics repair",
            onClick = { startActivity(Intent(this, BackfillLyricsActivity::class.java)) },
        )
        return rows
    }

    private fun pickQuality() {
        val values = arrayOf(
            SettingsStore.QUALITY_STANDARD,
            SettingsStore.QUALITY_HIGHER,
            SettingsStore.QUALITY_EXHIGH,
            SettingsStore.QUALITY_LOSSLESS,
            SettingsStore.QUALITY_HIRES,
            SettingsStore.QUALITY_JYMASTER,
        )
        val labels: Array<CharSequence> = values.map { SettingsStore.qualityLabel(it) as CharSequence }.toTypedArray()
        val checked = values.indexOf(SettingsStore.quality).coerceAtLeast(0)
        showChoiceDialog(getString(R.string.ui_settings_quality_pick), labels, checked) { which ->
            SettingsStore.quality = values[which]
            refreshRows()
        }
    }

    private fun pickConcurrency() {
        val options = (1..8).toList()
        val labels: Array<CharSequence> = options.map {
            getString(R.string.ui_settings_concurrency_option, it) as CharSequence
        }.toTypedArray()
        val checked = options.indexOf(SettingsStore.concurrency).coerceAtLeast(0)
        showChoiceDialog(getString(R.string.ui_settings_concurrency_pick), labels, checked) { which ->
            SettingsStore.concurrency = options[which]
            refreshRows()
        }
    }

    private fun pickRetries() {
        val options = (0..5).toList()
        val labels: Array<CharSequence> = options.map {
            getString(R.string.ui_settings_retries_option, it) as CharSequence
        }.toTypedArray()
        val checked = options.indexOf(SettingsStore.retries).coerceAtLeast(0)
        showChoiceDialog(getString(R.string.ui_settings_retries_pick), labels, checked) { which ->
            SettingsStore.retries = options[which]
            refreshRows()
        }
    }

    private fun pickTemplate() {
        val presets = listOf(
            "{no}. {title} - {artists}",
            "{artists} - {title}",
            "{no}. {title}",
            "{title} - {artists} ({album})",
            "{title}",
        )
        val labels: Array<CharSequence> =
            (presets + getString(R.string.ui_settings_template_custom))
                .map { it as CharSequence }
                .toTypedArray()
        val index = presets.indexOf(SettingsStore.template)
        val checked = if (index >= 0) index else presets.size
        showChoiceDialog(getString(R.string.ui_settings_template_pick), labels, checked) { which ->
            if (which < presets.size) {
                SettingsStore.template = presets[which]
                refreshRows()
            } else {
                promptTemplate()
            }
        }
    }

    private fun promptTemplate() {
        showTextInputDialog(
            title = getString(R.string.ui_settings_template_custom_title),
            initial = SettingsStore.template,
            hint = getString(R.string.ui_settings_template_custom_hint),
            helper = getString(R.string.ui_settings_template_custom_helper),
        ) { input ->
            val template = input.trim()
            if (template.isEmpty()) {
                snackbar(getString(R.string.ui_settings_template_empty))
            } else {
                SettingsStore.template = template
                refreshRows()
            }
        }
    }

    // ---------------------------------------------------------------- 保活

    private fun buildKeepAliveRows(): List<SettingsRow> {
        val batteryJoined = DownloadController.isIgnoringBatteryOptimizations()
        val notificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        return listOf(
            SettingsRow.Action(
                id = "keepalive_battery",
                title = getString(R.string.ui_settings_battery_whitelist),
                subtitle = getString(
                    if (batteryJoined) R.string.ui_settings_battery_joined
                    else R.string.ui_settings_battery_not_joined,
                ),
                keywords = "电池 优化 白名单 保活 后台 doze battery 省电",
                onClick = { requestBatteryWhitelist() },
            ),
            SettingsRow.Action(
                id = "keepalive_notification",
                title = getString(R.string.ui_settings_notification_permission),
                subtitle = getString(
                    if (notificationsEnabled) R.string.ui_settings_notification_on
                    else R.string.ui_settings_notification_off,
                ),
                keywords = "通知 权限 状态栏 notification 保活 前台服务",
                onClick = { requestNotificationPermission() },
            ),
            SettingsRow.Switch(
                id = "keepalive_keep_screen_on",
                title = getString(R.string.ui_settings_keep_screen_on),
                subtitle = getString(R.string.ui_settings_keep_screen_on_sub),
                keywords = "常亮 屏幕 亮屏 screen keep awake",
                checked = SettingsStore.keepScreenOn,
                onToggle = {
                    SettingsStore.keepScreenOn = it
                    refreshRows()
                },
            ),
        )
    }

    private fun requestBatteryWhitelist() {
        if (DownloadController.isIgnoringBatteryOptimizations()) {
            snackbar(getString(R.string.ui_settings_battery_joined))
            return
        }
        val request = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        try {
            batteryLauncher.launch(request)
            return
        } catch (_: ActivityNotFoundException) {
            // 部分系统没有该页面，退回到电池优化列表
        }
        try {
            batteryLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            snackbar(getString(R.string.ui_settings_battery_request_failed))
        }
    }

    private fun requestNotificationPermission() {
        val canAsk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        val enabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        if (canAsk && !enabled) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        openNotificationSettings()
    }

    private fun openNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            } catch (_: ActivityNotFoundException) {
                snackbar(getString(R.string.ui_settings_open_settings_failed))
            }
        }
    }

    // ---------------------------------------------------------------- 日志与调试

    private fun buildLogRows(versions: EngineVersions?): List<SettingsRow> {
        val rows = mutableListOf<SettingsRow>()
        rows += SettingsRow.Choice(
            id = "log_level",
            title = getString(R.string.ui_settings_log_level),
            subtitle = getString(R.string.ui_settings_log_level_sub),
            valueText = SettingsStore.logLevel,
            keywords = "日志 级别 等级 level debug info warning error",
            onClick = { pickLogLevel() },
        )
        rows += SettingsRow.Action(
            id = "log_view",
            title = getString(R.string.ui_settings_view_log),
            subtitle = getString(R.string.ui_settings_view_log_sub),
            keywords = "日志 查看 log view",
            onClick = { startActivity(Intent(this, LogActivity::class.java)) },
        )
        rows += SettingsRow.Action(
            id = "log_export",
            title = getString(R.string.ui_settings_export_log),
            subtitle = getString(R.string.ui_settings_export_log_sub),
            keywords = "日志 导出 分享 log export share",
            onClick = {
                startActivity(
                    Intent(this, LogActivity::class.java)
                        .putExtra(LogActivity.EXTRA_AUTO_SHARE, true),
                )
            },
        )
        rows += SettingsRow.Action(
            id = "log_clear",
            title = getString(R.string.ui_settings_clear_log),
            subtitle = getString(R.string.ui_settings_clear_log_sub),
            keywords = "日志 清空 删除 log clear delete",
            accent = true,
            onClick = { confirmClearLogs() },
        )
        rows += SettingsRow.Switch(
            id = "debug_force_http",
            title = getString(R.string.ui_settings_force_http),
            subtitle = getString(R.string.ui_settings_force_http_sub),
            keywords = "http 强制 force 网络 兼容",
            checked = SettingsStore.forceHttp,
            onToggle = {
                SettingsStore.forceHttp = it
                refreshRows()
            },
        )
        rows += SettingsRow.TextInput(
            id = "debug_real_ip",
            title = getString(R.string.ui_settings_real_ip),
            subtitle = getString(R.string.ui_settings_real_ip_sub),
            keywords = "ip 海外 460 real 网络 修复",
            value = SettingsStore.realIp,
            hint = getString(R.string.ui_settings_real_ip_hint),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            onChanged = { SettingsStore.realIp = it },
        )
        rows += SettingsRow.Action(
            id = "debug_network_test",
            title = getString(R.string.ui_settings_network_test),
            subtitle = getString(R.string.ui_settings_network_test_sub),
            keywords = "网络 诊断 测试 延迟 ping network test",
            onClick = { runNetworkTest() },
        )
        rows += SettingsRow.Info(
            id = "debug_engine_versions",
            title = getString(R.string.ui_settings_versions),
            subtitle = buildString {
                append(getString(R.string.ui_settings_versions_sub))
                append('\n')
                append(
                    if (versions == null) {
                        getString(R.string.ui_settings_versions_unknown)
                    } else {
                        getString(
                            R.string.ui_settings_versions_value,
                            versions.python,
                            versions.pyncm,
                            versions.requests,
                        )
                    },
                )
            },
            keywords = "版本 python pyncm requests engine version",
        )
        rows += SettingsRow.Action(
            id = "debug_reset_all",
            title = getString(R.string.ui_settings_reset),
            subtitle = getString(R.string.ui_settings_reset_sub),
            keywords = "重置 恢复 默认 reset restore",
            accent = true,
            onClick = { confirmReset() },
        )
        return rows
    }

    private fun pickLogLevel() {
        val levels = arrayOf<CharSequence>("DEBUG", "INFO", "WARNING", "ERROR")
        val checked = levels.indexOf(SettingsStore.logLevel).coerceAtLeast(0)
        showChoiceDialog(getString(R.string.ui_settings_log_level_pick), levels, checked) { which ->
            SettingsStore.logLevel = levels[which].toString()
            refreshRows()
        }
    }

    private fun confirmClearLogs() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ui_settings_clear_log_confirm_title)
            .setMessage(R.string.ui_settings_clear_log_confirm_message)
            .setPositiveButton(R.string.ui_settings_clear_log_confirm) { _, _ ->
                lifecycleScope.launch {
                    runCatching { EngineBridge.clearLogs() }
                    AppLog.clear()
                    snackbar(getString(R.string.ui_settings_log_cleared))
                }
            }
            .setNegativeButton(R.string.ui_action_cancel, null)
            .show()
    }

    private fun confirmReset() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ui_settings_reset_confirm_title)
            .setMessage(R.string.ui_settings_reset_confirm_message)
            .setPositiveButton(R.string.ui_settings_reset_confirm) { _, _ ->
                SettingsStore.resetAll(keepLogin = true)
                // 重置设置不应重新触发新手引导
                SettingsStore.firstRunDone = true
                DownloadController.applyEngineConfig()
                refreshRows()
                snackbar(getString(R.string.ui_settings_reset_done))
            }
            .setNegativeButton(R.string.ui_action_cancel, null)
            .show()
    }

    private fun runNetworkTest() {
        lifecycleScope.launch {
            val dialog = MaterialAlertDialogBuilder(this@SettingsActivity)
                .setTitle(R.string.ui_settings_network_test_title)
                .setMessage(R.string.ui_settings_network_test_running)
                .setCancelable(false)
                .setPositiveButton(R.string.ui_action_close, null)
                .show()
            val message = try {
                val result = DownloadController.withBusy(
                    getString(R.string.ui_settings_network_test_running),
                ) { DownloadController.networkTest() }
                formatNetworkResult(result)
            } catch (t: Throwable) {
                getString(
                    R.string.ui_settings_network_test_failed,
                    t.message ?: t.toString(),
                )
            }
            if (!isFinishing && !isDestroyed) dialog.setMessage(message)
        }
    }

    private fun formatNetworkResult(result: NetworkTestResult): String = buildString {
        append(
            if (result.apiOk) {
                getString(R.string.ui_settings_network_test_api_ok, result.apiMs)
            } else {
                getString(R.string.ui_settings_network_test_api_fail)
            },
        )
        append('\n')
        append(
            if (result.cdnOk) {
                getString(R.string.ui_settings_network_test_cdn_ok, result.cdnMs)
            } else {
                getString(R.string.ui_settings_network_test_cdn_fail)
            },
        )
        append('\n')
        append(
            if (result.ip.isBlank()) {
                getString(R.string.ui_settings_network_test_ip_unknown)
            } else {
                getString(R.string.ui_settings_network_test_ip, result.ip)
            },
        )
        if (result.detail.isNotBlank()) {
            append('\n')
            append(getString(R.string.ui_settings_network_test_detail, result.detail))
        }
    }

    // ---------------------------------------------------------------- 关于与帮助

    private fun buildAboutRows(): List<SettingsRow> {
        return listOf(
            SettingsRow.Action(
                id = "about_help",
                title = getString(R.string.ui_settings_help),
                subtitle = getString(R.string.ui_settings_help_sub),
                keywords = "帮助 说明 使用 教程 help guide faq",
                onClick = { startActivity(Intent(this, HelpActivity::class.java)) },
            ),
            SettingsRow.Info(
                id = "about_version",
                title = getString(R.string.ui_settings_app_version),
                subtitle = getString(R.string.ui_settings_app_version_sub) + "\n" +
                    getString(R.string.ui_settings_app_version_value, BuildConfig.VERSION_NAME),
                keywords = "版本 号 version build",
            ),
            SettingsRow.Action(
                id = "about_opensource",
                title = getString(R.string.ui_settings_opensource),
                subtitle = getString(R.string.ui_settings_opensource_sub),
                keywords = "开源 致谢 许可 license 项目",
                onClick = {
                    showMessageDialog(
                        getString(R.string.ui_settings_opensource_title),
                        getString(R.string.ui_settings_opensource_message),
                    )
                },
            ),
            SettingsRow.Action(
                id = "about_privacy",
                title = getString(R.string.ui_settings_privacy),
                subtitle = getString(R.string.ui_settings_privacy_sub),
                keywords = "隐私 cookie 本机 上传 privacy 安全",
                onClick = {
                    showMessageDialog(
                        getString(R.string.ui_settings_privacy_title),
                        getString(R.string.ui_settings_privacy_message),
                    )
                },
            ),
        )
    }

    // ---------------------------------------------------------------- 通用对话框

    private fun showChoiceDialog(
        title: String,
        labels: Array<CharSequence>,
        checkedIndex: Int,
        onPick: (Int) -> Unit,
    ) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                dialog.dismiss()
                onPick(which)
            }
            .setNegativeButton(R.string.ui_action_cancel, null)
            .show()
    }

    private fun showTextInputDialog(
        title: String,
        initial: String,
        hint: String,
        helper: String,
        onConfirm: (String) -> Unit,
    ) {
        val dialogBinding = ItemSettingsTextBinding.inflate(layoutInflater)
        dialogBinding.tvTitle.visibility = View.GONE
        dialogBinding.tilInput.hint = hint
        if (helper.isBlank()) {
            dialogBinding.tvHelper.visibility = View.GONE
        } else {
            dialogBinding.tvHelper.visibility = View.VISIBLE
            dialogBinding.tvHelper.text = helper
        }
        dialogBinding.etInput.setText(initial)
        dialogBinding.etInput.setSelection(dialogBinding.etInput.text?.length ?: 0)
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.ui_action_confirm) { _, _ ->
                onConfirm(dialogBinding.etInput.text?.toString().orEmpty())
            }
            .setNegativeButton(R.string.ui_action_cancel, null)
            .show()
    }

    private fun showMessageDialog(title: String, message: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.ui_action_close, null)
            .show()
    }

    private fun snackbar(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        /** MainActivity 首次引导“先做保活设置”时使用。 */
        const val EXTRA_FOCUS_KEEPALIVE = "focus_keepalive"

        private const val GROUP_ACCOUNT = "account"
        private const val GROUP_DOWNLOAD = "download"
        private const val GROUP_KEEPALIVE = "keepalive"
        private const val GROUP_LOG = "log"
        private const val GROUP_ABOUT = "about"
    }
}
