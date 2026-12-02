package com.ncmd.downloader.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ncmd.downloader.core.DownloadController

/** 通知栏按钮（暂停 / 继续 / 取消）。 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_PAUSE -> DownloadController.pause()
            ACTION_RESUME -> DownloadController.resume()
            ACTION_CANCEL -> DownloadController.cancel()
        }
    }

    companion object {
        const val ACTION_PAUSE = "com.ncmd.downloader.action.PAUSE"
        const val ACTION_RESUME = "com.ncmd.downloader.action.RESUME"
        const val ACTION_CANCEL = "com.ncmd.downloader.action.CANCEL"
    }
}
