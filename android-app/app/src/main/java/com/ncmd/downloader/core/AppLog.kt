package com.ncmd.downloader.core

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Kotlin 侧应用日志（环形缓冲 + 文件），与 Python 引擎日志在日志页合并展示。
 */
object AppLog {
    private const val TAG = "AppLog"
    private const val MAX_LINES = 400
    private const val MAX_FILE_BYTES = 512 * 1024L

    private val buffer = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val fullFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private var logFile: File? = null
    private val lock = Any()
    private var seq = 0L

    fun init(context: Context) {
        synchronized(lock) {
            if (logFile != null) return
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            logFile = File(dir, "app.log")
        }
        i("App", "应用日志初始化完成")
    }

    fun d(tag: String, msg: String) = log("DEBUG", tag, msg)
    fun i(tag: String, msg: String) = log("INFO", tag, msg)
    fun w(tag: String, msg: String) = log("WARN", tag, msg)
    fun e(tag: String, msg: String, tr: Throwable? = null) {
        log("ERROR", tag, if (tr == null) msg else "$msg\n${Log.getStackTraceString(tr)}")
    }

    private fun log(level: String, tag: String, msg: String) {
        val now = Date()
        val line = "${timeFormat.format(now)} [$level] $tag: $msg"
        synchronized(lock) {
            seq++
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) buffer.removeFirst()
            // 同时输出到 logcat，便于开发调试
            when (level) {
                "ERROR" -> Log.e(TAG, "[$tag] $msg")
                "WARN" -> Log.w(TAG, "[$tag] $msg")
                "DEBUG" -> Log.d(TAG, "[$tag] $msg")
                else -> Log.i(TAG, "[$tag] $msg")
            }
            appendToFile("${fullFormat.format(now)} [$level] $tag: $msg")
        }
    }

    private fun appendToFile(line: String) {
        try {
            val f = logFile ?: return
            if (f.length() > MAX_FILE_BYTES) {
                val old = File(f.parentFile, "app.log.1")
                if (old.exists()) old.delete()
                f.renameTo(old)
            }
            f.appendText(line + "\n")
        } catch (t: Throwable) {
            Log.w(TAG, "写日志文件失败", t)
        }
    }

    fun snapshot(): List<String> = synchronized(lock) { buffer.toList() }

    fun text(): String = synchronized(lock) {
        val sb = StringBuilder()
        buffer.forEach { sb.append(it).append('\n') }
        // 追加更早的文件内容（若有）
        try {
            val old = logFile?.parentFile?.let { File(it, "app.log.1") }
            if (old != null && old.exists()) {
                sb.insert(0, old.readText() + "\n")
            }
        } catch (_: Throwable) {
        }
        sb.toString()
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            try {
                logFile?.delete()
            } catch (_: Throwable) {
            }
        }
    }

    fun currentSeq(): Long = synchronized(lock) { seq }
}
