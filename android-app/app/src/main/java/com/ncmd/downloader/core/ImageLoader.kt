package com.ncmd.downloader.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * 极简图片加载器（头像 / 封面）。
 *
 * 不引入第三方图片库，保持 APK 体积与构建时间可控；仅用于列表中少量小图。
 */
object ImageLoader {
    private val cache = LruCache<String, Bitmap>(48)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(2)

    fun load(view: ImageView, url: String?, placeholder: Int) {
        view.setImageResource(placeholder)
        if (url.isNullOrBlank()) return
        val cached = cache.get(url)
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        val tag = url
        view.tag = tag
        scope.launch {
            val bitmap = semaphore.withPermit { fetch(url) }
            if (bitmap != null) cache.put(url, bitmap)
            withContext(Dispatchers.Main) {
                if (view.tag == tag && bitmap != null) view.setImageBitmap(bitmap)
            }
        }
    }

    private fun fetch(url: String): Bitmap? = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) NCMDownloader")
        conn.inputStream.use { BitmapFactory.decodeStream(it) }
    }.getOrNull()
}
