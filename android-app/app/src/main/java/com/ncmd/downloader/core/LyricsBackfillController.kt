package com.ncmd.downloader.core

import android.content.Context
import android.os.PowerManager
import androidx.documentfile.provider.DocumentFile
import com.ncmd.downloader.model.AudioProbe
import com.ncmd.downloader.model.BackfillCandidate
import com.ncmd.downloader.model.BackfillItem
import com.ncmd.downloader.model.BackfillItemState
import com.ncmd.downloader.model.BackfillOptions
import com.ncmd.downloader.model.BackfillProgress
import com.ncmd.downloader.model.BackfillStatus
import com.ncmd.downloader.model.LyricsLookup
import com.ncmd.downloader.service.DownloadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "补充缺失歌词"控制器。
 *
 * 针对早期构建在 SAF 目录下丢失 `.lrc` 的用户：遍历已下载目录，通过以下顺序反推歌词并写回音频同目录：
 * 1. 标签 comment 中的网易云歌曲 ID（引擎默认写入，精确）；
 * 2. 标签（标题/歌手/专辑/时长）搜索匹配（高置信度才自动写入）；
 * 3. 文件名解析兜底（同上，由引擎完成解析）。
 *
 * 同时可把早期构建遗留的 `xxx.lrc.txt` 转换为 `xxx.lrc`。
 */
object LyricsBackfillController {
    private const val TAG = "LyricsBackfill"
    private const val AUDIO_EXTENSIONS = "mp3,flac,m4a,mp4,ogg,oga,wav,ape,aac,wma,dsf"
    private const val REQUEST_INTERVAL_MS = 150L

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(BackfillProgress())
    val state: StateFlow<BackfillProgress> = _state.asStateFlow()

    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var cancelled = false

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        refreshTargetLabel()
    }

    fun refreshTargetLabel() {
        if (!::appContext.isInitialized) return
        val target = SafStore.currentBackfillTarget(appContext)
        _state.value = _state.value.copy(targetLabel = target.label)
    }

    fun reset() {
        if (_state.value.isBusy) return
        refreshTargetLabel()
        _state.value = BackfillProgress(targetLabel = _state.value.targetLabel)
    }

    /** 开始扫描并补充。重复调用会被忽略。 */
    fun start(options: BackfillOptions) {
        if (_state.value.isBusy) return
        if (DownloadController.ui.value.download?.isRunning == true) {
            _state.value = _state.value.copy(
                status = BackfillStatus.FAILED,
                message = "当前有下载任务正在进行中，请等待下载完成后再补充歌词。",
            )
            return
        }
        cancelled = false
        val target = SafStore.currentBackfillTarget(appContext)
        _state.value = BackfillProgress(
            status = BackfillStatus.SCANNING,
            targetLabel = target.label,
            message = "正在扫描目录…",
        )
        startKeepAlive()
        job = scope.launch {
            try {
                runBackfill(target, options)
            } catch (ce: CancellationException) {
                _state.value = _state.value.copy(status = BackfillStatus.CANCELLED, message = "已停止")
            } catch (t: Throwable) {
                AppLog.e(TAG, "补充歌词任务失败", t)
                _state.value = _state.value.copy(
                    status = BackfillStatus.FAILED,
                    message = "任务失败：${t.message ?: t}",
                )
            } finally {
                stopKeepAlive()
                refreshTargetLabel()
                job = null
            }
        }
    }

    fun cancel() {
        if (!_state.value.isBusy) return
        cancelled = true
        _state.value = _state.value.copy(message = "正在停止…")
        job?.cancel()
        AppLog.i(TAG, "用户取消补充歌词任务")
    }

    // ------------------------------------------------------------------ 扫描

    private data class ScannedAudio(
        val fileName: String,
        val relPath: String,
        val doc: DocumentFile? = null,
        val file: File? = null,
        val parentDoc: DocumentFile? = null,
        val parentDir: File? = null,
        val legacyLrcTxt: DocumentFile? = null,
        val legacyLrcTxtFile: File? = null,
    )

    private suspend fun runBackfill(target: BackfillTarget, options: BackfillOptions) = withContext(Dispatchers.IO) {
        val scanned = scan(target, options)
        if (cancelled) return@withContext
        AppLog.i(TAG, "扫描完成：${scanned.size} 个需要补充歌词的文件（目录=${target.label}）")
        val items = scanned.mapIndexed { index, file ->
            BackfillItem(
                id = index,
                fileName = file.fileName,
                relPath = file.relPath,
                parentPath = target.label,
            )
        }
        _state.value = _state.value.copy(
            status = BackfillStatus.RUNNING,
            total = items.size,
            items = items,
            message = if (items.isEmpty()) "没有找到需要补充歌词的歌曲" else "开始补充歌词…",
        )
        if (items.isEmpty()) {
            finish(emptyList())
            return@withContext
        }

        var exact = 0
        var search = 0
        var converted = 0
        var skipped = 0
        var unmatched = 0
        var failed = 0
        val doneItems = items.toMutableList()

        for (index in scanned.indices) {
            if (cancelled) break
            val scannedFile = scanned[index]
            updateItem(index) { it.copy(state = BackfillItemState.PROBING) }
            _state.value = _state.value.copy(currentFile = scannedFile.fileName)

            val result = try {
                processOne(scannedFile, options, index)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLog.e(TAG, "处理失败：${scannedFile.relPath}", t)
                ProcessResult(BackfillItemState.FAILED, detail = t.message ?: "处理失败")
            }

            when (result.state) {
                BackfillItemState.EXACT -> exact++
                BackfillItemState.SEARCH -> search++
                BackfillItemState.CONVERTED -> converted++
                BackfillItemState.SKIPPED -> skipped++
                BackfillItemState.UNMATCHED -> unmatched++
                BackfillItemState.FAILED -> failed++
                else -> {}
            }
            doneItems[index] = doneItems[index].copy(
                state = result.state,
                detail = result.detail,
                songId = result.songId,
                confidence = result.confidence,
                source = result.source,
                candidates = result.candidates,
                lrcName = result.lrcName,
            )
            _state.value = _state.value.copy(
                processed = index + 1,
                exactCount = exact,
                searchCount = search,
                convertedCount = converted,
                skippedCount = skipped,
                unmatchedCount = unmatched,
                failedCount = failed,
                items = doneItems.toList(),
            )
        }

        if (cancelled) {
            _state.value = _state.value.copy(
                status = BackfillStatus.CANCELLED,
                currentFile = "",
                message = "已停止（已完成 ${exact + search + converted} 首）",
            )
            return@withContext
        }
        finish(doneItems.toList())
    }

    private data class ProcessResult(
        val state: BackfillItemState,
        val detail: String = "",
        val songId: Long = 0,
        val confidence: Double = 0.0,
        val source: String = "",
        val candidates: List<BackfillCandidate> = emptyList(),
        val lrcName: String = "",
    )

    private fun scan(target: BackfillTarget, options: BackfillOptions): List<ScannedAudio> {
        return when (target) {
            is BackfillTarget.Tree -> {
                val root = DocumentFile.fromTreeUri(appContext, target.uri) ?: return emptyList()
                val result = mutableListOf<ScannedAudio>()
                walkTree(root, "", options, result, 0)
                result.sortedBy { it.relPath }
            }
            is BackfillTarget.Dir -> {
                val result = mutableListOf<ScannedAudio>()
                walkDir(target.dir, "", options, result, 0)
                result.sortedBy { it.relPath }
            }
        }
    }

    private fun walkTree(
        dir: DocumentFile,
        rel: String,
        options: BackfillOptions,
        out: MutableList<ScannedAudio>,
        depth: Int,
    ) {
        if (cancelled || depth > 20) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        val byLower = HashMap<String, DocumentFile>()
        for (child in children) {
            val name = child.name ?: continue
            byLower[name.lowercase(Locale.ROOT)] = child
        }
        for (child in children) {
            if (cancelled) return
            val name = child.name ?: continue
            if (child.isDirectory) {
                if (options.recursive) walkTree(child, "$rel$name/", options, out, depth + 1)
                continue
            }
            if (!isAudioFile(name)) continue
            val base = name.substringBeforeLast('.', name)
            val lrc = byLower["${base.lowercase(Locale.ROOT)}.lrc"]?.takeIf { it.isFile }
            if (lrc != null && !options.overwriteLrc) continue
            val legacy = byLower["${base.lowercase(Locale.ROOT)}.lrc.txt"]?.takeIf { it.isFile }
            out.add(
                ScannedAudio(
                    fileName = name,
                    relPath = "$rel$name",
                    doc = child,
                    parentDoc = dir,
                    legacyLrcTxt = legacy,
                )
            )
        }
    }

    private fun walkDir(
        dir: File,
        rel: String,
        options: BackfillOptions,
        out: MutableList<ScannedAudio>,
        depth: Int,
    ) {
        if (cancelled || depth > 20) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        val byLower = children.associateBy { it.name.lowercase(Locale.ROOT) }
        for (child in children) {
            if (cancelled) return
            if (child.isDirectory) {
                if (options.recursive) walkDir(child, "$rel${child.name}/", options, out, depth + 1)
                continue
            }
            val name = child.name
            if (!isAudioFile(name)) continue
            val base = name.substringBeforeLast('.', name)
            val lrc = byLower["${base.lowercase(Locale.ROOT)}.lrc"]?.takeIf { it.isFile }
            if (lrc != null && !options.overwriteLrc) continue
            val legacy = byLower["${base.lowercase(Locale.ROOT)}.lrc.txt"]?.takeIf { it.isFile }
            out.add(
                ScannedAudio(
                    fileName = name,
                    relPath = "$rel$name",
                    file = child,
                    parentDir = dir,
                    legacyLrcTxtFile = legacy,
                )
            )
        }
    }

    // ------------------------------------------------------------------ 单文件处理

    private suspend fun processOne(
        scanned: ScannedAudio,
        options: BackfillOptions,
        index: Int,
    ): ProcessResult {
        val base = scanned.fileName.substringBeforeLast('.', scanned.fileName)
        val lrcName = "$base.lrc"

        // 1) 旧版 ".lrc.txt" 直接转换（内容有效，无需联网）
        if ((scanned.legacyLrcTxt != null || scanned.legacyLrcTxtFile != null) && options.convertLrcTxt) {
            val text = when {
                scanned.legacyLrcTxt != null -> SafStore.readTextFromDoc(appContext, scanned.legacyLrcTxt)
                scanned.legacyLrcTxtFile != null -> runCatching { scanned.legacyLrcTxtFile.readText(Charsets.UTF_8) }.getOrNull()
                else -> null
            }
            if (!text.isNullOrBlank()) {
                val outcome = writeLrc(scanned, lrcName, text, overwrite = false)
                if (outcome is CopyOutcome.Copied) {
                    when {
                        scanned.legacyLrcTxt != null -> SafStore.deleteDoc(scanned.legacyLrcTxt)
                        scanned.legacyLrcTxtFile != null -> runCatching { scanned.legacyLrcTxtFile.delete() }
                    }
                    AppLog.i(TAG, "已转换旧歌词文件：${scanned.relPath}")
                    return ProcessResult(
                        BackfillItemState.CONVERTED,
                        detail = "由 .lrc.txt 转换",
                        source = "convert",
                        lrcName = lrcName,
                    )
                }
                if (outcome is CopyOutcome.Failed) {
                    return ProcessResult(BackfillItemState.FAILED, detail = outcome.error)
                }
            }
        }

        // 2) 读取本地音频标签（SAF 文档先复制到 cache 临时文件，供 Python mutagen 读取）
        val tempFile = File(appContext.cacheDir, "backfill").apply { mkdirs() }
            .resolve("probe_$index.${scanned.fileName.substringAfterLast('.', "bin")}")
        try {
            val localPath = when {
                scanned.file != null -> scanned.file.absolutePath
                scanned.doc != null -> {
                    val ok = copyDocToFile(scanned.doc, tempFile)
                    if (!ok) return ProcessResult(BackfillItemState.FAILED, detail = "无法读取文件")
                    tempFile.absolutePath
                }
                else -> return ProcessResult(BackfillItemState.FAILED, detail = "文件不可用")
            }
            val probe: AudioProbe = EngineBridge.probeAudio(localPath)

            // 3a) 标签里有网易云歌曲 ID：精确恢复
            if (probe.songId > 0) {
                updateItem(index) { it.copy(state = BackfillItemState.WRITING, songId = probe.songId) }
                val lookup = EngineBridge.fetchLyricsById(probe.songId)
                if (!lookup.hasLyric || lookup.lyric.isBlank()) {
                    return ProcessResult(
                        BackfillItemState.UNMATCHED,
                        detail = "该歌曲暂无歌词（id=${probe.songId}）",
                        songId = probe.songId,
                        source = "tag",
                        lrcName = lrcName,
                    )
                }
                val outcome = writeLrc(scanned, lrcName, lookup.lyric, options.overwriteLrc)
                return when (outcome) {
                    is CopyOutcome.Copied -> ProcessResult(
                        BackfillItemState.EXACT,
                        detail = "标签 ID 精确恢复：${probe.songId}",
                        songId = probe.songId,
                        confidence = 1.0,
                        source = "tag",
                        lrcName = lrcName,
                    )
                    is CopyOutcome.Skipped -> ProcessResult(
                        BackfillItemState.SKIPPED,
                        detail = "已存在同名歌词，未覆盖",
                        songId = probe.songId,
                        confidence = 1.0,
                        source = "tag",
                        lrcName = lrcName,
                    )
                    is CopyOutcome.Failed -> ProcessResult(
                        BackfillItemState.FAILED,
                        detail = outcome.error,
                        songId = probe.songId,
                        source = "tag",
                        lrcName = lrcName,
                    )
                }
            }

            // 3b) 标签无 ID：根据标签/文件名搜索匹配
            if (!options.useSearch) {
                return ProcessResult(
                    BackfillItemState.UNMATCHED,
                    detail = "标签中没有歌曲 ID（未开启搜索匹配）",
                    lrcName = lrcName,
                )
            }
            updateItem(index) { it.copy(state = BackfillItemState.MATCHING) }
            val request = JSONObject().apply {
                put("title", probe.title)
                put("artists", probe.artists)
                put("album", probe.album)
                put("duration_ms", probe.durationMs)
                put("file_name", probe.filename.ifBlank { scanned.fileName })
                put("min_score", options.minScore)
            }
            val lookup: LyricsLookup = EngineBridge.matchLyrics(request.toString())
            val candidates = lookup.candidates.take(5).map {
                BackfillCandidate(it.songId, it.title, it.artists, it.score)
            }
            val match = lookup.match
            if (match == null) {
                return ProcessResult(
                    BackfillItemState.UNMATCHED,
                    detail = "搜索无足够可信的匹配" + if (candidates.isNotEmpty()) {
                        "，候选：" + candidates.take(3).joinToString("；") {
                            "${it.title} - ${it.artists} (${(it.score * 100).toInt()}%)"
                        }
                    } else "",
                    candidates = candidates,
                    lrcName = lrcName,
                )
            }
            if (!lookup.hasLyric || lookup.lyric.isBlank()) {
                return ProcessResult(
                    BackfillItemState.UNMATCHED,
                    detail = "匹配到《${match.title} - ${match.artists}》，但该歌曲暂无歌词",
                    songId = match.songId,
                    confidence = match.score,
                    source = "search",
                    candidates = candidates,
                    lrcName = lrcName,
                )
            }
            val outcome = writeLrc(scanned, lrcName, lookup.lyric, options.overwriteLrc)
            return when (outcome) {
                is CopyOutcome.Copied -> ProcessResult(
                    BackfillItemState.SEARCH,
                    detail = "搜索匹配：${match.title} - ${match.artists}（${(match.score * 100).toInt()}%）",
                    songId = match.songId,
                    confidence = match.score,
                    source = "search",
                    candidates = candidates,
                    lrcName = lrcName,
                )
                is CopyOutcome.Skipped -> ProcessResult(
                    BackfillItemState.SKIPPED,
                    detail = "已存在同名歌词，未覆盖",
                    songId = match.songId,
                    confidence = match.score,
                    source = "search",
                    lrcName = lrcName,
                )
                is CopyOutcome.Failed -> ProcessResult(
                    BackfillItemState.FAILED,
                    detail = outcome.error,
                    songId = match.songId,
                    source = "search",
                    lrcName = lrcName,
                )
            }
        } catch (t: Throwable) {
            AppLog.e(TAG, "补充歌词失败：${scanned.relPath}", t)
            return ProcessResult(BackfillItemState.FAILED, detail = t.message ?: "处理失败")
        } finally {
            runCatching { if (tempFile.isFile) tempFile.delete() }
            delay(REQUEST_INTERVAL_MS)
        }
    }

    private suspend fun writeLrc(
        scanned: ScannedAudio,
        lrcName: String,
        text: String,
        overwrite: Boolean,
    ): CopyOutcome {
        return when {
            scanned.parentDoc != null -> SafStore.writeTextToTree(
                appContext, scanned.parentDoc, lrcName, text, overwrite
            )
            scanned.parentDir != null -> SafStore.writeTextToDir(
                scanned.parentDir, lrcName, text, overwrite
            )
            else -> CopyOutcome.Failed("无法确定歌词写入目录")
        }
    }

    private suspend fun copyDocToFile(doc: DocumentFile, dest: File): Boolean = withContext(Dispatchers.IO) {
        try {
            appContext.contentResolver.openInputStream(doc.uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output, 128 * 1024) }
            } ?: return@withContext false
            dest.isFile && dest.length() > 0
        } catch (t: Throwable) {
            AppLog.w(TAG, "复制文件到缓存失败：${doc.name} - ${t.message ?: t}")
            false
        }
    }

    // ------------------------------------------------------------------ 状态/报告

    private fun updateItem(index: Int, transform: (BackfillItem) -> BackfillItem) {
        _state.value = _state.value.copy(
            items = _state.value.items.mapIndexed { i, item -> if (i == index) transform(item) else item }
        )
    }

    private fun finish(items: List<BackfillItem>) {
        val report = buildReport(items)
        val st = _state.value
        _state.value = st.copy(
            status = BackfillStatus.FINISHED,
            currentFile = "",
            message = "完成：精确恢复 ${st.exactCount} 首，搜索匹配 ${st.searchCount} 首，" +
                "转换 ${st.convertedCount} 首，未匹配 ${st.unmatchedCount} 首，失败 ${st.failedCount} 首",
            report = report,
        )
        AppLog.i(TAG, "补充歌词完成：精确=${st.exactCount} 搜索=${st.searchCount} 转换=${st.convertedCount} " +
            "未匹配=${st.unmatchedCount} 失败=${st.failedCount}")
    }

    private fun buildReport(items: List<BackfillItem>): String {
        val st = _state.value
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val sb = StringBuilder()
        sb.append("NCM 下载器 - 补充缺失歌词报告\n")
        sb.append("时间：").append(time).append('\n')
        sb.append("目录：").append(st.targetLabel).append('\n')
        sb.append("扫描到需要补充的文件：").append(st.total).append(" 个\n")
        sb.append("精确恢复（标签 ID）：").append(st.exactCount).append('\n')
        sb.append("搜索匹配写入：").append(st.searchCount).append('\n')
        sb.append(".lrc.txt 转换：").append(st.convertedCount).append('\n')
        sb.append("跳过：").append(st.skippedCount).append('\n')
        sb.append("未匹配：").append(st.unmatchedCount).append('\n')
        sb.append("失败：").append(st.failedCount).append('\n')
        val bad = items.filter {
            it.state == BackfillItemState.UNMATCHED || it.state == BackfillItemState.FAILED
        }
        if (bad.isNotEmpty()) {
            sb.append("\n==== 未匹配 / 失败列表 ====\n")
            bad.forEachIndexed { i, item ->
                sb.append(i + 1).append(". ").append(item.fileName)
                sb.append("  [").append(item.stateLabel).append("]")
                if (item.detail.isNotBlank()) sb.append("  ").append(item.detail)
                sb.append('\n')
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ 保活

    private fun startKeepAlive() {
        try {
            DownloadService.startMaintenance(appContext, "补充缺失歌词")
        } catch (t: Throwable) {
            AppLog.w(TAG, "启动补充歌词前台服务失败：${t.message}")
        }
        try {
            if (wakeLock?.isHeld != true) {
                val pm = appContext.getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ncmd:backfill")?.apply {
                    setReferenceCounted(false)
                    acquire(60 * 60 * 1000L)
                }
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "获取 WakeLock 失败：${t.message}")
        }
    }

    private fun stopKeepAlive() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
        try {
            DownloadService.stop(appContext)
        } catch (_: Throwable) {
        }
    }

    fun isAudioFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext.isNotEmpty() && AUDIO_EXTENSIONS.split(',').contains(ext)
    }
}
