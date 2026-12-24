package com.ncmd.downloader.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import com.ncmd.downloader.core.AppLog

/**
 * 简单的单曲试听播放器（Android 平台 MediaPlayer）。
 *
 * - 只负责加载/播放/暂停/拖动进度与释放；
 * - 获取试听地址、错误提示、进度条刷新由 Activity 协调；
 * - 所有回调都在主线程（MediaPlayer 在创建它的线程回调）。
 */
class PreviewPlayer(private val context: Context) {

    interface Listener {
        fun onPlayingChanged(trackId: Long?, playing: Boolean)
        fun onPrepared(trackId: Long, durationMs: Int)
        fun onCompletion(trackId: Long)
        fun onError(trackId: Long?, message: String)
    }

    var listener: Listener? = null

    private var mediaPlayer: MediaPlayer? = null
    private var currentTrackId: Long? = null
    private var prepared = false
    private var playing = false
    private var completed = false
    private var durationMs = 0

    val activeTrackId: Long? get() = currentTrackId
    val isPrepared: Boolean get() = prepared
    val isPlaying: Boolean get() = playing
    val totalDuration: Int get() = durationMs

    val currentPosition: Int
        get() {
            if (!prepared) return 0
            return runCatching { mediaPlayer?.currentPosition ?: 0 }.getOrDefault(0)
        }

    fun prepare(trackId: Long, url: String) {
        releaseInternal()
        currentTrackId = trackId
        prepared = false
        playing = false
        completed = false
        durationMs = 0

        val player = MediaPlayer()
        mediaPlayer = player
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            val headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Linux; Android) NCMDownloader",
                "Referer" to "https://music.163.com/",
            )
            player.setDataSource(context, Uri.parse(url), headers)
            player.setOnPreparedListener { mp ->
                if (mediaPlayer !== mp) return@setOnPreparedListener
                prepared = true
                completed = false
                durationMs = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
                try {
                    mp.start()
                    playing = true
                } catch (t: Throwable) {
                    releaseInternal()
                    listener?.onError(trackId, t.message ?: "无法开始播放")
                    return@setOnPreparedListener
                }
                listener?.onPrepared(trackId, durationMs)
                listener?.onPlayingChanged(trackId, true)
            }
            player.setOnCompletionListener { mp ->
                if (mediaPlayer !== mp) return@setOnCompletionListener
                playing = false
                completed = true
                listener?.onCompletion(trackId)
                listener?.onPlayingChanged(trackId, false)
            }
            player.setOnErrorListener { mp, what, extra ->
                if (mediaPlayer !== mp) return@setOnErrorListener true
                AppLog.w("PreviewPlayer", "MediaPlayer 错误：what=$what extra=$extra track=$trackId")
                releaseInternal()
                listener?.onError(trackId, "播放器错误（$what/$extra）")
                true
            }
            player.prepareAsync()
        } catch (t: Throwable) {
            releaseInternal()
            listener?.onError(trackId, t.message ?: "无法播放该音频")
        }
    }

    /** 播放/暂停；返回切换后是否正在播放。 */
    fun toggle(): Boolean {
        val player = mediaPlayer ?: return false
        if (!prepared) return false
        if (playing) {
            runCatching { player.pause() }
            playing = false
        } else {
            if (completed) {
                runCatching { player.seekTo(0) }
                completed = false
            }
            runCatching { player.start() }
            playing = true
        }
        listener?.onPlayingChanged(currentTrackId, playing)
        return playing
    }

    fun seekTo(positionMs: Long) {
        val player = mediaPlayer ?: return
        if (!prepared) return
        val max = if (durationMs > 0) durationMs.toLong() else Long.MAX_VALUE
        val clamped = positionMs.coerceIn(0L, max)
        runCatching { player.seekTo(clamped.toInt()) }
        completed = false
    }

    /** 主动关闭/切换时释放；会通知 UI 清空当前播放状态。 */
    fun release() {
        releaseInternal()
        listener?.onPlayingChanged(null, false)
    }

    private fun releaseInternal() {
        val player = mediaPlayer
        mediaPlayer = null
        currentTrackId = null
        prepared = false
        playing = false
        completed = false
        durationMs = 0
        if (player != null) {
            runCatching { player.setOnPreparedListener(null) }
            runCatching { player.setOnCompletionListener(null) }
            runCatching { player.setOnErrorListener(null) }
            runCatching { if (player.isPlaying) player.stop() }
            runCatching { player.reset() }
            runCatching { player.release() }
        }
    }
}
