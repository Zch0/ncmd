package com.ncmd.downloader.core

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.ncmd.downloader.model.AccountInfo
import com.ncmd.downloader.model.AudioProbe
import com.ncmd.downloader.model.LyricsLookup
import com.ncmd.downloader.model.DownloadState
import com.ncmd.downloader.model.EngineException
import com.ncmd.downloader.model.EngineVersions
import com.ncmd.downloader.model.LogLine
import com.ncmd.downloader.model.NetworkTestResult
import com.ncmd.downloader.model.PlayUrlInfo
import com.ncmd.downloader.model.ResolveResult
import com.ncmd.downloader.model.SearchResult
import com.ncmd.downloader.model.toAccount
import com.ncmd.downloader.model.toAudioProbe
import com.ncmd.downloader.model.toLyricsLookup
import com.ncmd.downloader.model.toDownloadState
import com.ncmd.downloader.model.toEngineVersions
import com.ncmd.downloader.model.toPlayUrlInfo
import com.ncmd.downloader.model.toResolve
import com.ncmd.downloader.model.toSearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Python 引擎（ncm_engine.py / pyncm）的 Kotlin 桥。
 *
 * - 所有 Python 调用都在**单线程**执行器上进行：既满足 Chaquopy 的线程模型，
 *   也天然把耗时的网络调用与 UI 线程隔开。
 * - Python 端永远返回 JSON 字符串，由这里解析成 Kotlin 数据类。
 */
object EngineBridge {
    private const val TAG = "EngineBridge"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "py-engine").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var module: PyObject? = null

    @Volatile
    private var initFailed: String? = null

    private lateinit var homeDir: String
    private lateinit var cacheDir: String
    private lateinit var stagingRoot: String

    /** 在 Application.onCreate 调用：提前初始化目录并预热 Python 引擎。 */
    fun warmUp(context: Context) {
        val app = context.applicationContext
        homeDir = File(app.filesDir, "engine").apply { mkdirs() }.absolutePath
        cacheDir = File(app.cacheDir, "engine").apply { mkdirs() }.absolutePath
        stagingRoot = File(app.filesDir, "staging").apply { mkdirs() }.absolutePath
        scope.launch {
            runCatching { ensureInit() }
                .onFailure { AppLog.e(TAG, "Python 引擎预热失败", it) }
        }
    }

    fun stagingRoot(): File = File(stagingRoot)

    /** 保证 Python 模块已加载、init 已调用。线程安全、幂等。 */
    private fun ensureModule(): PyObject {
        module?.let { return it }
        synchronized(this) {
            module?.let { return it }
            initFailed?.let { throw EngineException("Python 引擎初始化失败：$it") }
            try {
                val py = Python.getInstance()
                val m = py.getModule("ncm_engine")
                val raw = m.callAttr("init", homeDir, cacheDir).toString()
                val obj = JSONObject(raw)
                if (!obj.optBoolean("ok", false)) {
                    val err = obj.optString("error", "未知错误")
                    initFailed = err
                    throw EngineException("Python 引擎初始化失败：$err")
                }
                module = m
                AppLog.i(
                    TAG,
                    "Python 引擎已就绪：pyncm=${obj.optString("version")} python=${obj.optString("python")}",
                )
                return m
            } catch (e: EngineException) {
                throw e
            } catch (t: Throwable) {
                initFailed = t.message ?: t.toString()
                AppLog.e(TAG, "初始化 Python 引擎异常", t)
                throw EngineException("Python 引擎初始化失败：${t.message ?: t}", t.stackTraceToString())
            }
        }
    }

    private suspend fun callRaw(name: String, vararg args: Any): JSONObject =
        withContext(dispatcher) {
            val m = ensureModule()
            val raw = try {
                m.callAttr(name, *args).toString()
            } catch (t: Throwable) {
                AppLog.e(TAG, "调用引擎 $name 失败", t)
                throw EngineException("调用下载引擎失败：${t.message ?: t}", t.stackTraceToString())
            }
            val obj = try {
                JSONObject(raw)
            } catch (t: Throwable) {
                throw EngineException("引擎返回数据格式错误", raw.take(500))
            }
            if (!obj.optBoolean("ok", false)) {
                val msg = obj.optString("error", "未知错误")
                val detail = obj.optString("detail", "")
                if (detail.isNotBlank()) AppLog.w(TAG, "引擎错误($name): $msg\n$detail")
                throw EngineException(msg, detail)
            }
            obj
        }

    suspend fun ensureInit() {
        withContext(dispatcher) { ensureModule() }
    }

    suspend fun configure(configJson: String) {
        callRaw("configure", configJson)
        AppLog.i(TAG, "已下发引擎配置")
    }

    suspend fun login(cookieHeader: String): AccountInfo {
        val obj = callRaw("login", cookieHeader)
        AppLog.i(TAG, "Cookie 登录成功")
        return obj.toAccount()
    }

    suspend fun accountStatus(): AccountInfo = callRaw("account_status").toAccount()

    suspend fun logout() {
        callRaw("logout")
        AppLog.i(TAG, "已退出登录")
    }

    suspend fun resolve(text: String, full: Boolean = false): ResolveResult =
        callRaw("resolve_link", text, if (full) "1" else "0").toResolve()

    /** 搜索单曲（按页返回）。 */
    suspend fun searchSongs(keyword: String, limit: Int = 30, offset: Int = 0): SearchResult =
        callRaw("search_songs", keyword, limit.toString(), offset.toString()).toSearchResult()

    /** 获取单曲试听地址。 */
    suspend fun playUrl(songId: Long): PlayUrlInfo =
        callRaw("get_play_url", songId.toString()).toPlayUrlInfo()

    /** 返回任务摘要（task_id / title / total）。 */
    suspend fun startDownload(requestJson: String): JSONObject = callRaw("start_download", requestJson)

    suspend fun state(): DownloadState = callRaw("get_state").toDownloadState()

    suspend fun pendingTask(): DownloadState = callRaw("get_pending_task").toDownloadState()

    suspend fun pause() {
        callRaw("pause_download")
    }

    suspend fun resume() {
        callRaw("resume_download")
    }

    suspend fun cancel() {
        callRaw("cancel_download")
    }

    suspend fun markCopied(itemId: Long) {
        callRaw("mark_copied", itemId.toString())
    }

    suspend fun markCopyFailed(itemId: Long, error: String) {
        callRaw("mark_copy_failed", itemId.toString(), error)
    }

    data class LogPage(val lines: List<LogLine>, val next: Long)

    suspend fun logs(sinceSeq: Long): LogPage {
        val obj = callRaw("get_logs", sinceSeq.toString())
        val arr: JSONArray = obj.optJSONArray("lines") ?: JSONArray()
        val lines = ArrayList<LogLine>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            lines.add(
                LogLine(
                    seq = o.optLong("seq", 0),
                    ts = o.optString("ts", ""),
                    level = o.optString("level", "INFO"),
                    msg = o.optString("msg", ""),
                    source = "engine",
                )
            )
        }
        return LogPage(lines, obj.optLong("next", sinceSeq))
    }

    suspend fun clearLogs() {
        callRaw("clear_logs")
    }

    suspend fun exportLogText(): String = callRaw("export_log_text").optString("text", "")

    suspend fun networkTest(): NetworkTestResult {
        val o = callRaw("network_test")
        return NetworkTestResult(
            ok = true,
            apiOk = o.optBoolean("api_ok", false),
            cdnOk = o.optBoolean("cdn_ok", false),
            apiMs = o.optLong("api_ms", -1),
            cdnMs = o.optLong("cdn_ms", -1),
            ip = o.optString("ip", ""),
            detail = o.optString("detail", ""),
        )
    }

    suspend fun versions(): EngineVersions = callRaw("get_versions").toEngineVersions()

    // ---------------------------------------------------------------- 补充缺失歌词

    /** 读取本地音频文件的标签/时长/comment 中的网易云歌曲 ID。 */
    suspend fun probeAudio(path: String): AudioProbe = callRaw("probe_audio", path).toAudioProbe()

    /** 按歌曲 ID 获取歌词。 */
    suspend fun fetchLyricsById(songId: Long): LyricsLookup =
        callRaw("fetch_lyrics_by_id", songId.toString()).toLyricsLookup()

    /** 用标题/歌手/专辑/时长（或文件名）搜索歌曲并获取歌词；低置信度时 match 为 null。 */
    suspend fun matchLyrics(requestJson: String): LyricsLookup =
        callRaw("match_lyrics", requestJson).toLyricsLookup()
}
