package com.ncmd.downloader.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.ncmd.downloader.core.AppLog

/**
 * 下载前台服务：仅负责保持进程存活并持有前台通知，真正的下载在 Python 引擎线程中进行。
 */
class DownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "下载任务"
                val text = intent.getStringExtra(EXTRA_TEXT) ?: "正在准备下载…"
                val maintenance = intent.getBooleanExtra(EXTRA_MAINTENANCE, false)
                val notification = if (maintenance) {
                    NotificationHelper.buildMaintenance(this, title, text)
                } else {
                    NotificationHelper.buildStarting(this, title, text)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NotificationHelper.NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    )
                } else {
                    startForeground(NotificationHelper.NOTIFICATION_ID, notification)
                }
                AppLog.i(TAG, "前台下载服务已启动：$title / $text")
            }

            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                AppLog.i(TAG, "前台下载服务已停止")
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        AppLog.i(TAG, "下载服务销毁")
    }

    companion object {
        private const val TAG = "DownloadService"
        const val ACTION_START = "com.ncmd.downloader.action.START_SERVICE"
        const val ACTION_STOP = "com.ncmd.downloader.action.STOP_SERVICE"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_TEXT = "extra_text"
        private const val EXTRA_MAINTENANCE = "extra_maintenance"

        fun start(context: Context, title: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, "正在准备下载…")
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                AppLog.e(TAG, "启动前台服务失败", t)
            }
        }

        /** 用于"补充缺失歌词"等维护任务的前台服务（仅保活 + 通知）。 */
        fun startMaintenance(context: Context, title: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, "正在扫描并补充歌词，请保持应用运行…")
                putExtra(EXTRA_MAINTENANCE, true)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                AppLog.e(TAG, "启动补充歌词前台服务失败", t)
            }
        }

        fun stop(context: Context) {
            try {
                context.startService(
                    Intent(context, DownloadService::class.java).apply { action = ACTION_STOP }
                )
            } catch (t: Throwable) {
                AppLog.w(TAG, "停止前台服务失败：${t.message}")
            }
        }
    }
}
