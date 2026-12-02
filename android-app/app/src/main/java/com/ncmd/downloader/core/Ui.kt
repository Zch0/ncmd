package com.ncmd.downloader.core

import java.util.Locale

object Ui {
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    fun formatSpeed(bytesPerSecond: Long): String =
        if (bytesPerSecond <= 0) "0 B/s" else formatBytes(bytesPerSecond) + "/s"

    fun formatDuration(ms: Long): String {
        if (ms <= 0) return "--:--"
        val totalSeconds = ms / 1000
        val m = totalSeconds / 60
        val s = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    fun formatEta(seconds: Long): String {
        if (seconds < 0) return "计算中…"
        if (seconds < 60) return "${seconds} 秒"
        val m = seconds / 60
        if (m < 60) return "${m} 分钟"
        return "${m / 60} 小时 ${m % 60} 分钟"
    }

    fun formatTimeShort(epochSeconds: Long): String {
        if (epochSeconds <= 0) return ""
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        return sdf.format(java.util.Date(epochSeconds * 1000))
    }
}
