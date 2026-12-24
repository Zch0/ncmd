package com.ncmd.downloader

import android.app.Application
import com.chaquo.python.android.PyApplication

/**
 * 应用入口。
 *
 * 继承 [PyApplication] 以便在进程启动时初始化 Chaquopy 内嵌 Python 运行时
 * （pyncm 引擎运行在其中）。后续的引擎初始化在 [core.EngineBridge] 中完成。
 */
class App : PyApplication() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        initModules()
    }

    private fun initModules() {
        // 延迟依赖，避免 Application 类加载顺序问题
        com.ncmd.downloader.core.SettingsStore.init(this)
        com.ncmd.downloader.core.AppLog.init(this)
        com.ncmd.downloader.core.DownloadListStore.init(this)
        com.ncmd.downloader.core.EngineBridge.warmUp(this)
        com.ncmd.downloader.core.DownloadController.init(this)
        com.ncmd.downloader.core.LyricsBackfillController.init(this)
    }

    companion object {
        lateinit var instance: App
            private set
    }
}