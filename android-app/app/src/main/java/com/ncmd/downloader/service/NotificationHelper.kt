package com.ncmd.downloader.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.ncmd.downloader.R
import com.ncmd.downloader.model.DownloadState
import com.ncmd.downloader.ui.MainActivity

/** 下载进度通知的构建与更新。 */
object NotificationHelper {
    const val CHANNEL_ID = "ncmd_download"
    const val CHANNEL_ID_DONE = "ncmd_done"
    const val NOTIFICATION_ID = 1001

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "下载任务", NotificationManager.IMPORTANCE_LOW).apply {
                description = "显示下载进度，常驻通知用于保持后台下载"
                setShowBadge(false)
                enableVibration(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID_DONE, "下载完成提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "下载任务完成或失败时的提醒"
            }
        )
    }

    private fun contentIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun action(context: Context, action: String, requestCode: Int, title: String): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            this.action = action
            setPackage(context.packageName)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** 初始"准备中"通知（用于 startForeground）。 */
    fun buildStarting(context: Context, title: String, text: String): Notification {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("正在下载：$title")
            .setContentText(text)
            .setContentIntent(contentIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(0, 0, true)
            .build()
    }

    /** 维护任务（补充歌词）的常驻通知。 */
    fun buildMaintenance(context: Context, title: String, text: String): Notification {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(0, 0, true)
            .build()
    }

    /** 正在下载 / 暂停中的常驻通知。 */
    fun buildProgress(context: Context, state: DownloadState): Notification {
        val title = state.task?.title ?: "下载任务"
        val counts = state.counts
        val percent = state.progressPercent
        val paused = state.isPaused
        val text = if (paused) {
            "已暂停 · ${counts.done + counts.skipped}/${counts.total} 首"
        } else {
            "${counts.done + counts.skipped}/${counts.total} 首 · ${formatSpeed(state.bytes.speed)} · $percent%"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(if (paused) "已暂停：$title" else "正在下载：$title")
            .setContentText(text)
            .setContentIntent(contentIntent(context))
            .setOngoing(!state.isFinished)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (!paused) {
            builder.setProgress(100, percent, false)
        }
        if (paused) {
            builder.addAction(0, "继续", action(context, NotificationActionReceiver.ACTION_RESUME, 1, "继续"))
            builder.addAction(0, "取消", action(context, NotificationActionReceiver.ACTION_CANCEL, 2, "取消"))
        } else {
            builder.addAction(0, "暂停", action(context, NotificationActionReceiver.ACTION_PAUSE, 3, "暂停"))
            builder.addAction(0, "取消", action(context, NotificationActionReceiver.ACTION_CANCEL, 4, "取消"))
        }
        return builder.build()
    }

    /** 任务结束的普通提醒。 */
    fun notifyFinished(context: Context, state: DownloadState) {
        val title = state.task?.title ?: "下载任务"
        val counts = state.counts
        val text = when (state.status) {
            "completed" -> "全部完成：${counts.done} 首成功，${counts.skipped} 首跳过"
            "cancelled" -> "任务已取消"
            else -> "完成 ${counts.done} 首，失败 ${counts.failed} 首"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID_DONE)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("下载结束：$title")
            .setContentText(text)
            .setContentIntent(contentIntent(context))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID + 1, builder.build())
        } catch (t: Throwable) {
            // 通知权限被拒绝时忽略
        }
    }

    fun update(context: Context, state: DownloadState) {
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, buildProgress(context, state))
        } catch (t: Throwable) {
            // 忽略通知权限问题
        }
    }

    fun cancel(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
    }

    fun formatSpeed(bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0) return "0 B/s"
        val kb = bytesPerSecond / 1024.0
        return when {
            kb < 1024 -> String.format(java.util.Locale.US, "%.0f KB/s", kb)
            else -> String.format(java.util.Locale.US, "%.1f MB/s", kb / 1024.0)
        }
    }
}
