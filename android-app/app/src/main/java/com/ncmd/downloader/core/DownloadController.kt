package com.ncmd.downloader.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import com.ncmd.downloader.model.AccountInfo
import com.ncmd.downloader.model.DownloadItem
import com.ncmd.downloader.model.DownloadState
import com.ncmd.downloader.model.EngineException
import com.ncmd.downloader.model.EngineVersions
import com.ncmd.downloader.model.NetworkTestResult
import com.ncmd.downloader.model.PlayUrlInfo
import com.ncmd.downloader.model.ResolveResult
import com.ncmd.downloader.model.SearchResult
import com.ncmd.downloader.model.SongSummary
import com.ncmd.downloader.model.toAccount
import com.ncmd.downloader.service.DownloadService
import com.ncmd.downloader.service.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 下载与账号状态的唯一入口：串联 Python 引擎、SAF 文件复制、前台服务、通知和 UI 状态。
 */
object DownloadController {
    private const val TAG = "DownloadController"

    data class UiState(
        val initialized: Boolean = false,
        val account: AccountInfo? = null,
        val download: DownloadState? = null,
        val busy: String? = null,
        val targetLabel: String = "",
        val versions: EngineVersions? = null,
        val loginExpired: Boolean = false,
    )

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var pollJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var initJob: Job? = null
    private var autoResumeAttempted = false

    // ------------------------------------------------------------------ 初始化

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        SettingsStore.init(appContext)
        AppLog.init(appContext)
        SafStore.init(appContext)
        NotificationHelper.createChannels(appContext)
        SettingsStore.addListener { applyEngineConfig() }
        refreshTargetLabel()
        initJob = scope.launch { doInitialize() }
    }

    private suspend fun doInitialize() {
        try {
            EngineBridge.ensureInit()
            EngineBridge.configure(SettingsStore.engineConfigJson())
            _ui.value = _ui.value.copy(versions = runCatching { EngineBridge.versions() }.getOrNull(),
                targetLabel = SafStore.currentLabel(appContext))
            loadCachedAccount()
            refreshAccountInternal(silent = true)
            restorePendingTask()
            _ui.value = _ui.value.copy(initialized = true)
            AppLog.i(TAG, "控制器初始化完成")
        } catch (t: Throwable) {
            AppLog.e(TAG, "控制器初始化失败", t)
            _ui.value = _ui.value.copy(initialized = true)
            _messages.tryEmit("初始化失败：${t.message ?: t}")
        }
    }

    private fun loadCachedAccount() {
        val json = SettingsStore.accountJson
        if (json.isNotBlank()) {
            runCatching { JSONObject(json).toAccount() }
                .onSuccess { _ui.value = _ui.value.copy(account = it) }
        }
    }

    private suspend fun restorePendingTask() {
        val pending = runCatching { EngineBridge.pendingTask() }.getOrElse {
            AppLog.w(TAG, "读取未完成任务失败：${it.message}")
            return
        }
        if (!pending.hasTask) return
        _ui.value = _ui.value.copy(download = pending)
        AppLog.i(TAG, "发现未完成任务：${pending.task?.title} status=${pending.status}")
        _messages.tryEmit("发现未完成的下载任务，可点击\"继续下载\"恢复")
    }

    // ------------------------------------------------------------------ 账号

    private suspend fun refreshAccountInternal(silent: Boolean) {
        val cookie = SettingsStore.cookie
        if (cookie.isNotBlank()) {
            try {
                val account = EngineBridge.login(cookie)
                saveAccount(account)
                _ui.value = _ui.value.copy(account = account, loginExpired = false)
                return
            } catch (t: Throwable) {
                AppLog.w(TAG, "自动登录失败：${t.message}")
                if (!silent) _messages.tryEmit("自动登录失败：${t.message ?: t}")
                _ui.value = _ui.value.copy(loginExpired = true)
            }
        }
        val anon = runCatching { EngineBridge.accountStatus() }.getOrElse {
            AppLog.w(TAG, "获取账号状态失败：${it.message}")
            return
        }
        if (anon.loggedIn) saveAccount(anon)
        _ui.value = _ui.value.copy(account = anon)
    }

    private fun saveAccount(account: AccountInfo) {
        SettingsStore.accountJson = JSONObject().apply {
            put("logged_in", account.loggedIn)
            put("anonymous", account.anonymous)
            put("uid", account.uid)
            put("nickname", account.nickname)
            put("avatar_url", account.avatarUrl)
            put("vip_type", account.vipType)
            put("vip_label", account.vipLabel)
            put("level", account.level)
            put("last_ip", account.lastIp)
        }.toString()
    }

    /** 使用 Cookie 登录（唯一登录方式）。 */
    suspend fun loginWithCookie(cookieHeader: String): Boolean = withBusy("正在验证登录信息…") {
        val cookie = normalizeCookie(cookieHeader)
        if (cookie.isBlank()) {
            _messages.tryEmit("Cookie 不能为空")
            return@withBusy false
        }
        try {
            val account = EngineBridge.login(cookie)
            SettingsStore.cookie = cookie
            saveAccount(account)
            _ui.value = _ui.value.copy(account = account, loginExpired = false)
            AppLog.i(TAG, "登录成功：${account.nickname} (uid=${account.uid})")
            _messages.tryEmit("登录成功：${account.displayName}")
            true
        } catch (t: Throwable) {
            _messages.tryEmit(t.message ?: "登录失败")
            false
        }
    }

    private fun normalizeCookie(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        // 允许用户直接粘贴裸 MUSIC_U
        if (!s.contains("=") && s.length > 20) s = "MUSIC_U=$s"
        return s
    }

    suspend fun logout() {
        runCatching { EngineBridge.logout() }
        SettingsStore.cookie = ""
        SettingsStore.accountJson = ""
        SettingsStore.firstRunDone = false
        _ui.value = _ui.value.copy(account = null, loginExpired = false)
        runCatching { refreshAccountInternal(silent = true) }
        _messages.tryEmit("已退出登录")
    }

    /** 手动刷新账号信息（下拉/进入前台时调用）。 */
    fun refreshAccount() {
        scope.launch {
            runCatching { refreshAccountInternal(silent = false) }
        }
    }

    /**
     * 由前台 Activity 在 onResume 中调用：若存在可续传任务且用户开启"自动续传"，则自动继续。
     *
     * 必须在前台调用，因为 Android 12+ 限制后台启动前台服务（FGS）。
     */
    fun autoResumeIfPending() {
        if (autoResumeAttempted) return
        // 正在下载（轮询中）时不再触发续传，避免"刚点开始下载又被 resume"的重复动作
        if (pollJob?.isActive == true) return
        val st = _ui.value.download
        // 任务尚未恢复出来时先不判定（初始化是异步的）
        if (st == null || !st.hasTask) return
        autoResumeAttempted = true
        if (!SettingsStore.autoResume) return
        val resumable = st.status == "downloading" || st.status == "paused" ||
            (st.status == "failed" && st.counts.failed > 0)
        if (!resumable) return
        AppLog.i(TAG, "前台自动续传：${st.task?.title} (${st.status})")
        _messages.tryEmit("正在自动继续上次未完成的任务…")
        resume()
    }

    fun refreshTargetLabel() {
        if (!::appContext.isInitialized) return
        _ui.value = _ui.value.copy(targetLabel = SafStore.currentLabel(appContext))
    }

    // ------------------------------------------------------------------ 解析链接 / 搜索 / 试听

    suspend fun resolve(text: String, full: Boolean = false): ResolveResult = withBusy("正在解析链接…") {
        val input = text.trim()
        if (input.isEmpty()) throw EngineException("请先粘贴网易云音乐分享链接或 ID")
        EngineBridge.resolve(input, full)
    }

    suspend fun search(keyword: String, limit: Int = 30, offset: Int = 0): SearchResult =
        EngineBridge.searchSongs(keyword, limit, offset)

    suspend fun playUrl(songId: Long): PlayUrlInfo = EngineBridge.playUrl(songId)

    // ------------------------------------------------------------------ 下载控制

    /** 开始下载。返回 true 表示已开始。 */
    suspend fun start(res: ResolveResult): Boolean = withBusy("正在创建下载任务…") {
        if (LyricsBackfillController.state.value.isBusy) {
            _messages.tryEmit("正在补充歌词，请等待完成后再开始下载")
            return@withBusy false
        }
        val target = SafStore.currentTarget(appContext)
        val inPlace = target is SaveTarget.AppDir
        val subfolder = if (SettingsStore.perListFolder) sanitizeForPath(res.title) else ""
        val stagingDir: File
        if (inPlace) {
            stagingDir = (target as SaveTarget.AppDir).dir
        } else {
            stagingDir = File(EngineBridge.stagingRoot(), "task_${System.currentTimeMillis()}")
            stagingDir.mkdirs()
        }
        val request = JSONObject().apply {
            put("kind", res.kind)
            put("id", res.id)
            put("title", res.title)
            put("staging_dir", stagingDir.absolutePath)
            put("in_place", inPlace)
            put("subfolder", subfolder)
        }
        try {
            val result = EngineBridge.startDownload(request.toString())
            val title = result.optString("title", res.title)
            AppLog.i(TAG, "开始下载：$title，共 ${result.optInt("total", res.trackCount)} 首，位置=${SafStore.currentLabel(appContext)}")
            startForegroundAndWakeLock(title)
            startPolling()
            true
        } catch (t: Throwable) {
            cleanStagingIfNeeded(stagingDir)
            _messages.tryEmit(t.message ?: "创建下载任务失败")
            false
        }
    }

    /** 从统一下载列表创建下载任务。条目在任务完成后由 finishTask 自动清理。 */
    suspend fun startFromList(entries: List<SongSummary>): Boolean = withBusy("正在创建下载任务…") {
        if (entries.isEmpty()) {
            _messages.tryEmit("下载列表为空")
            return@withBusy false
        }
        if (LyricsBackfillController.state.value.isBusy) {
            _messages.tryEmit("正在补充歌词，请等待完成后再开始下载")
            return@withBusy false
        }
        val target = SafStore.currentTarget(appContext)
        val inPlace = target is SaveTarget.AppDir
        val stagingDir: File
        if (inPlace) {
            stagingDir = (target as SaveTarget.AppDir).dir
        } else {
            stagingDir = File(EngineBridge.stagingRoot(), "task_${System.currentTimeMillis()}")
            stagingDir.mkdirs()
        }
        val tracks = JSONArray()
        entries.forEachIndexed { index, track ->
            tracks.put(JSONObject().apply {
                put("id", track.id)
                put("no", index + 1)
                put("title", track.title)
                put("artists", track.artists)
                put("album", track.album)
                put("duration_ms", track.durationMs)
                put("cover", track.cover)
                put("fee", track.fee)
            })
        }
        val request = JSONObject().apply {
            put("kind", "list")
            put("id", System.currentTimeMillis().toString())
            put("title", "下载列表")
            put("staging_dir", stagingDir.absolutePath)
            put("in_place", inPlace)
            put("subfolder", "")
            put("tracks", tracks)
        }
        try {
            val result = EngineBridge.startDownload(request.toString())
            val title = result.optString("title", "下载列表")
            val total = result.optInt("total", entries.size)
            AppLog.i(TAG, "从下载列表开始下载：$title，共 $total 首，位置=${SafStore.currentLabel(appContext)}")
            startForegroundAndWakeLock(title)
            startPolling()
            true
        } catch (t: Throwable) {
            cleanStagingIfNeeded(stagingDir)
            _messages.tryEmit(t.message ?: "创建下载任务失败")
            false
        }
    }

    private fun cleanStagingIfNeeded(dir: File) {
        // 仅清理本次任务新建的空暂存目录，避免误删可续传数据
        try {
            if (dir.isDirectory && dir.listFiles()?.isEmpty() == true) dir.delete()
        } catch (_: Throwable) {
        }
    }

    private fun startForegroundAndWakeLock(title: String) {
        DownloadService.start(appContext, title)
        acquireWakeLock()
    }

    fun pause() {
        scope.launch {
            runCatching {
                EngineBridge.pause()
                releaseWakeLock()
                val st = EngineBridge.state()
                _ui.value = _ui.value.copy(download = st)
                NotificationHelper.update(appContext, st)
                _messages.tryEmit("已暂停下载")
                AppLog.i(TAG, "已暂停下载")
            }.onFailure { _messages.tryEmit("暂停失败：${it.message}") }
        }
    }

    fun resume() {
        scope.launch { resumeInternal() }
    }

    private suspend fun resumeInternal() {
        try {
            EngineBridge.resume()
            acquireWakeLock()
            val st = EngineBridge.state()
            val title = st.task?.title ?: "下载任务"
            DownloadService.start(appContext, title)
            NotificationHelper.update(appContext, st)
            startPolling()
            _messages.tryEmit("继续下载")
            AppLog.i(TAG, "继续下载")
        } catch (t: Throwable) {
            _messages.tryEmit("继续下载失败：${t.message ?: t}")
            AppLog.e(TAG, "继续下载失败", t)
        }
    }

    fun cancel() {
        scope.launch {
            runCatching {
                EngineBridge.cancel()
                releaseWakeLock()
                pollJob?.cancel()
                pollJob = null
                DownloadService.stop(appContext)
                NotificationHelper.cancel(appContext)
                val st = EngineBridge.state()
                _ui.value = _ui.value.copy(download = if (st.hasTask) st else null)
                _messages.tryEmit("已取消下载")
                AppLog.i(TAG, "已取消下载")
            }.onFailure { _messages.tryEmit("取消失败：${it.message}") }
        }
    }

    // ------------------------------------------------------------------ 轮询与 SAF 复制

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            var lastNotifAt = 0L
            while (isActive) {
                val st = try {
                    EngineBridge.state()
                } catch (t: Throwable) {
                    AppLog.w(TAG, "轮询下载状态失败：${t.message}")
                    delay(2000)
                    continue
                }
                _ui.value = _ui.value.copy(download = if (st.hasTask) st else null)
                if (st.hasTask) {
                    copyFinishedItems(st)
                    val now = System.currentTimeMillis()
                    if (now - lastNotifAt >= 800) {
                        NotificationHelper.update(appContext, st)
                        lastNotifAt = now
                    }
                }
                if (st.isFinished) {
                    finishTask(st)
                    break
                }
                if (!st.hasTask && !st.isRunning) {
                    // 任务被引擎清空
                    break
                }
                delay(700)
            }
            pollJob = null
        }
    }

    private suspend fun copyFinishedItems(st: DownloadState) {
        val task = st.task ?: return
        if (task.inPlace) return
        val target = SafStore.currentTarget(appContext)
        if (target !is SaveTarget.Tree) return
        for (item in st.items) {
            if (item.state != "done" || item.copied) continue

            // 音频 + 附属文件（歌词 .lrc 等）必须全部复制成功后才调用 mark_copied：
            // 引擎在 mark_copied 时会删除暂存目录中的音频与歌词文件。
            val relPaths = buildList {
                if (item.relPath.isNotBlank()) add(item.relPath)
                item.sidecars.forEach { sidecar ->
                    if (sidecar.isNotBlank() && sidecar != item.relPath) add(sidecar)
                }
                // 兼容旧版引擎状态（无 sidecars 字段）：按与音频同名的 .lrc 推断歌词文件
                if (item.relPath.isNotBlank() && item.sidecars.none { it.endsWith(".lrc", ignoreCase = true) }) {
                    val inferred = item.relPath.substringBeforeLast('.', item.relPath) + ".lrc"
                    if (inferred != item.relPath && File(task.stagingDir, inferred).isFile) add(inferred)
                }
            }
            if (relPaths.isEmpty()) {
                AppLog.w(TAG, "条目 ${item.id} 已完成但没有可复制的文件路径")
                continue
            }

            var failure: String? = null
            var copiedCount = 0
            for (rel in relPaths) {
                val staging = File(task.stagingDir, rel)
                if (!staging.isFile) {
                    if (rel == item.relPath) {
                        failure = "暂存文件不存在：$rel"
                        break
                    }
                    // 附属文件（如歌词为空/未开启歌词）不存在属正常情况，跳过即可
                    continue
                }
                when (val outcome = SafStore.copyToTree(
                    context = appContext,
                    target = target,
                    stagingFile = staging,
                    relPath = rel,
                    skipExisting = SettingsStore.skipExisting,
                )) {
                    is CopyOutcome.Copied, is CopyOutcome.Skipped -> copiedCount++
                    is CopyOutcome.Failed -> {
                        failure = outcome.error
                        break
                    }
                }
            }

            if (failure == null) {
                if (copiedCount > 0) {
                    runCatching { EngineBridge.markCopied(item.id) }
                }
            } else {
                AppLog.e(TAG, "保存文件失败：${item.relPath} - $failure")
                runCatching { EngineBridge.markCopyFailed(item.id, failure) }
                _messages.tryEmit("保存失败：${item.title}（$failure）")
            }
        }
    }

    private suspend fun finishTask(st: DownloadState) {
        releaseWakeLock()
        DownloadService.stop(appContext)
        NotificationHelper.cancel(appContext)
        NotificationHelper.notifyFinished(appContext, st)
        // 统一下载列表：任务结束（完成或部分失败）后，已成功/跳过的歌曲自动移出列表；
        // 取消、暂停或失败条目保留在列表中，便于稍后重试。
        if (st.task?.kind == "list" && (st.status == "completed" || st.status == "failed")) {
            val completedIds = st.items
                .filter { it.isFinished && it.error.isBlank() }
                .map { it.id }
            if (completedIds.isNotEmpty()) {
                DownloadListStore.removeIds(completedIds)
            }
        }
        AppLog.i(TAG, "任务结束：${st.status} 完成=${st.counts.done} 失败=${st.counts.failed} 跳过=${st.counts.skipped}")
        when (st.status) {
            "completed" -> _messages.tryEmit("下载完成：${st.counts.done} 首成功，${st.counts.skipped} 首跳过")
            "failed" -> _messages.tryEmit("下载结束：${st.counts.done} 首成功，${st.counts.failed} 首失败")
        }
    }

    // ------------------------------------------------------------------ 杂项

    fun applyEngineConfig() {
        if (!::appContext.isInitialized) return
        scope.launch {
            runCatching {
                EngineBridge.ensureInit()
                EngineBridge.configure(SettingsStore.engineConfigJson())
            }.onFailure { AppLog.w(TAG, "下发引擎配置失败：${it.message}") }
        }
    }

    suspend fun networkTest(): NetworkTestResult = EngineBridge.networkTest()

    suspend fun <T> withBusy(label: String, block: suspend () -> T): T {
        _ui.value = _ui.value.copy(busy = label)
        try {
            return block()
        } finally {
            _ui.value = _ui.value.copy(busy = null)
        }
    }

    fun isMobileNetwork(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun isOnWifi(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /** 申请电池优化白名单（保活）。 */
    fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = appContext.getSystemService(PowerManager::class.java) ?: return true
        return pm.isIgnoringBatteryOptimizations(appContext.packageName)
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = appContext.getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ncmd:download").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // 最长 6 小时
            }
            AppLog.d(TAG, "已获取 WakeLock")
        } catch (t: Throwable) {
            AppLog.w(TAG, "获取 WakeLock 失败：${t.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun sanitizeForPath(name: String): String {
        val invalid = Regex("[\\\\/:*?\"<>|\\x00-\\x1F]")
        return name.replace(invalid, " ").replace(Regex("\\s+"), " ").trim().trimEnd('.', ' ').take(80)
    }
}
