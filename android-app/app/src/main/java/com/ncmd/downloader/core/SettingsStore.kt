package com.ncmd.downloader.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 全部用户设置（持久化于 SharedPreferences）。
 *
 * 设计约定：
 * - 所有"开关 / 选择"类功能都从这里读写，设置界面统一由 SettingsActivity 呈现。
 * - [engineConfigJson] 生成下发给 Python 引擎的配置 JSON，设置变更后需调用
 *   [DownloadController.applyEngineConfig] 使其立即生效。
 */
object SettingsStore {
    const val QUALITY_STANDARD = "standard"
    const val QUALITY_HIGHER = "higher"
    const val QUALITY_EXHIGH = "exhigh"
    const val QUALITY_LOSSLESS = "lossless"
    const val QUALITY_HIRES = "hires"
    const val QUALITY_JYMASTER = "jymaster"

    const val MODE_APP = "app"   // 应用私有目录（无需授权）
    const val MODE_SAF = "saf"   // 用户通过系统文件选择器选择的任意文件夹（含 SD 卡）

    private const val PREFS_NAME = "ncmd_settings"
    private lateinit var sp: SharedPreferences

    /** 设置项变化监听（引擎需要重新下发配置）。 */
    private val listeners = mutableListOf<() -> Unit>()

    fun init(context: Context) {
        if (::sp.isInitialized) return
        sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    private fun notifyChanged() = listeners.forEach { it() }

    private fun getString(key: String, def: String): String = sp.getString(key, def) ?: def
    private fun getInt(key: String, def: Int): Int = sp.getInt(key, def)
    private fun getBool(key: String, def: Boolean): Boolean = sp.getBoolean(key, def)

    // ---------------- 账号 ----------------
    /** WebView 登录后抓到的网易云 Cookie（MUSIC_U=...; __csrf=...），仅登录方式为 Cookie。 */
    var cookie: String
        get() = getString("cookie", "")
        set(v) { sp.edit().putString("cookie", v).apply() }

    /** 最近一次账号信息的 JSON 缓存（用于冷启动立即展示）。 */
    var accountJson: String
        get() = getString("account_json", "")
        set(v) { sp.edit().putString("account_json", v).apply() }

    // ---------------- 补充缺失歌词 -------------
    /** 补充歌词工具单独选择的目标目录（SAF tree uri）；为空表示使用当前下载位置。 */
    var backfillTreeUri: String
        get() = getString("backfill_tree_uri", "")
        set(v) { sp.edit().putString("backfill_tree_uri", v).apply() }

    var backfillTreeLabel: String
        get() = getString("backfill_tree_label", "")
        set(v) { sp.edit().putString("backfill_tree_label", v).apply() }

    // ---------------- 下载位置 ----------------
    var saveMode: String
        get() = getString("save_mode", MODE_APP)
        set(v) { sp.edit().putString("save_mode", v).apply(); notifyChanged() }

    var saveTreeUri: String
        get() = getString("save_tree_uri", "")
        set(v) { sp.edit().putString("save_tree_uri", v).apply(); notifyChanged() }

    var saveLabel: String
        get() = getString("save_label", "")
        set(v) { sp.edit().putString("save_label", v).apply(); notifyChanged() }

    // ---------------- 下载 ----------------
    var quality: String
        get() = getString("quality", QUALITY_EXHIGH)
        set(v) { sp.edit().putString("quality", v).apply(); notifyChanged() }

    /** 同时下载的歌曲数量。 */
    var concurrency: Int
        get() = getInt("concurrency", 3).coerceIn(1, 8)
        set(v) { sp.edit().putInt("concurrency", v.coerceIn(1, 8)).apply(); notifyChanged() }

    var template: String
        get() = getString("template", "{no}. {title} - {artists}")
        set(v) { sp.edit().putString("template", v).apply(); notifyChanged() }

    var lyrics: Boolean
        get() = getBool("lyrics", true)
        set(v) { sp.edit().putBoolean("lyrics", v).apply(); notifyChanged() }

    var tagAudio: Boolean
        get() = getBool("tag_audio", true)
        set(v) { sp.edit().putBoolean("tag_audio", v).apply(); notifyChanged() }

    var saveCover: Boolean
        get() = getBool("save_cover", false)
        set(v) { sp.edit().putBoolean("save_cover", v).apply(); notifyChanged() }

    /** 为每个歌单/专辑创建同名子文件夹。 */
    var perListFolder: Boolean
        get() = getBool("per_list_folder", true)
        set(v) { sp.edit().putBoolean("per_list_folder", v).apply(); notifyChanged() }

    var retries: Int
        get() = getInt("retries", 2).coerceIn(0, 5)
        set(v) { sp.edit().putInt("retries", v.coerceIn(0, 5)).apply(); notifyChanged() }

    var skipExisting: Boolean
        get() = getBool("skip_existing", true)
        set(v) { sp.edit().putBoolean("skip_existing", v).apply(); notifyChanged() }

    /** 自动续传上次未完成的任务。 */
    var autoResume: Boolean
        get() = getBool("auto_resume", true)
        set(v) { sp.edit().putBoolean("auto_resume", v).apply(); notifyChanged() }

    /** 仅使用 WiFi 下载（开始前会提示确认）。 */
    var wifiOnly: Boolean
        get() = getBool("wifi_only", false)
        set(v) { sp.edit().putBoolean("wifi_only", v).apply(); notifyChanged() }

    // ---------------- 保活 ----------------
    /** 下载时保持屏幕常亮。 */
    var keepScreenOn: Boolean
        get() = getBool("keep_screen_on", false)
        set(v) { sp.edit().putBoolean("keep_screen_on", v).apply(); notifyChanged() }

    // ---------------- 调试 ----------------
    var forceHttp: Boolean
        get() = getBool("force_http", false)
        set(v) { sp.edit().putBoolean("force_http", v).apply(); notifyChanged() }

    /** 海外用户修复 460 错误：伪造 X-Real-IP。 */
    var realIp: String
        get() = getString("real_ip", "")
        set(v) { sp.edit().putString("real_ip", v.trim()).apply(); notifyChanged() }

    var logLevel: String
        get() = getString("log_level", "INFO")
        set(v) { sp.edit().putString("log_level", v).apply(); notifyChanged() }

    var firstRunDone: Boolean
        get() = getBool("first_run_done", false)
        set(v) { sp.edit().putBoolean("first_run_done", v).apply() }

    // ---------------- 工具方法 ----------------

    /** 下发给 Python 引擎的配置。 */
    fun engineConfigJson(): String = JSONObject().apply {
        put("quality", quality)
        put("concurrency", concurrency)
        put("template", template)
        put("lyrics", lyrics)
        put("tag", tagAudio)
        put("save_cover", saveCover)
        put("retries", retries)
        put("skip_existing", skipExisting)
        put("auto_resume", autoResume)
        put("force_http", forceHttp)
        put("real_ip", realIp)
        put("log_level", logLevel)
        put("timeout", 30)
    }.toString()

    /** 音质显示名。 */
    fun qualityLabel(q: String = quality): String = when (q) {
        QUALITY_STANDARD -> "标准 (128k)"
        QUALITY_HIGHER -> "较高 (192k)"
        QUALITY_EXHIGH -> "极高 (320k)"
        QUALITY_LOSSLESS -> "无损 (FLAC)"
        QUALITY_HIRES -> "Hi-Res"
        QUALITY_JYMASTER -> "母带"
        else -> q
    }

    /** 恢复默认设置（可选保留登录 Cookie）。 */
    fun resetAll(keepLogin: Boolean = true) {
        val c = cookie
        val aj = accountJson
        sp.edit().clear().apply()
        if (keepLogin) {
            cookie = c
            accountJson = aj
        }
        notifyChanged()
    }
}
