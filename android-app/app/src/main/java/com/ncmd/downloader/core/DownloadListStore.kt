package com.ncmd.downloader.core

import android.content.Context
import com.ncmd.downloader.model.SongSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 统一“下载列表”（搜索单曲 + URL 解析的歌单/专辑/单曲等共用）。
 *
 * - 条目持久化在应用私有文件 `files/download_list.json`：加入后永久有效；
 * - 只有开始下载并成功后（见 DownloadController.finishTask）或用户主动移出才会删除；
 * - 搜索页复选框、下载列表页、主页 URL 解析都读写这里。
 */
object DownloadListStore {
    private const val TAG = "DownloadListStore"
    private const val FILE_NAME = "download_list.json"

    private lateinit var storeFile: File
    private var initialized = false
    private val lock = Any()

    private val _items = MutableStateFlow<List<SongSummary>>(emptyList())
    val items: StateFlow<List<SongSummary>> = _items.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            val app = context.applicationContext
            storeFile = File(app.filesDir, FILE_NAME)
            initialized = true
            _items.value = load()
        }
    }

    fun contains(songId: Long): Boolean = _items.value.any { it.id == songId }

    /** 加入一首歌；已存在则忽略。返回是否新增。 */
    fun add(track: SongSummary): Boolean = addAll(listOf(track)) > 0

    /** 批量加入（按 ID 去重，保留顺序）。返回新增数量。 */
    fun addAll(tracks: List<SongSummary>): Int {
        if (tracks.isEmpty()) return 0
        val added = synchronized(lock) {
            val current = _items.value.toMutableList()
            val ids = current.mapTo(HashSet()) { it.id }
            var count = 0
            for (track in tracks) {
                if (track.id <= 0 || !ids.add(track.id)) continue
                current.add(track)
                count++
            }
            if (count > 0) {
                _items.value = current
                persist(current)
            }
            count
        }
        if (added > 0) AppLog.i(TAG, "下载列表新增 $added 首")
        return added
    }

    /** 移出一首。返回是否移除。 */
    fun remove(songId: Long): Boolean = removeIds(listOf(songId)) > 0

    /** 批量移出（如下载成功后清理）。返回移除数量。 */
    fun removeIds(songIds: Collection<Long>): Int {
        if (songIds.isEmpty()) return 0
        val idSet = songIds.toHashSet()
        var removed = 0
        synchronized(lock) {
            val current = _items.value
            val next = current.filterNot { it.id in idSet }
            removed = current.size - next.size
            if (removed > 0) {
                _items.value = next
                persist(next)
            }
        }
        if (removed > 0) AppLog.i(TAG, "下载列表移出 $removed 首")
        return removed
    }

    /** 清空下载列表。 */
    fun clear() {
        synchronized(lock) {
            if (_items.value.isEmpty()) return
            _items.value = emptyList()
            persist(emptyList())
        }
        AppLog.i(TAG, "下载列表已清空")
    }

    /** 调整顺序（拖动编辑），越界自动忽略。 */
    fun move(from: Int, to: Int) {
        synchronized(lock) {
            val current = _items.value.toMutableList()
            if (from !in current.indices || to !in current.indices || from == to) return
            val item = current.removeAt(from)
            current.add(to, item)
            _items.value = current
            persist(current)
        }
    }

    /** 按给定 ID 顺序重排（仅当集合完全一致时生效），用于拖动结束后持久化。 */
    fun reorder(order: List<Long>) {
        synchronized(lock) {
            val current = _items.value
            if (order.size != current.size) return
            val byId = current.associateBy { it.id }
            val next = order.mapNotNull { byId[it] }
            if (next.size != current.size) return
            if (next.map { it.id } == current.map { it.id }) return
            _items.value = next
            persist(next)
        }
    }

    private fun load(): List<SongSummary> {
        if (!::storeFile.isInitialized || !storeFile.isFile) return emptyList()
        return runCatching {
            val text = storeFile.readText(Charsets.UTF_8)
            if (text.isBlank()) return@runCatching emptyList()
            val arr = JSONArray(text)
            val result = ArrayList<SongSummary>(arr.length())
            val seen = HashSet<Long>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val summary = SongSummary(
                    id = obj.optLong("id", 0),
                    title = obj.optString("title", ""),
                    artists = obj.optString("artists", ""),
                    album = obj.optString("album", ""),
                    durationMs = obj.optLong("duration_ms", 0),
                    cover = obj.optString("cover", ""),
                    fee = obj.optInt("fee", 0),
                )
                if (summary.id > 0 && seen.add(summary.id)) result.add(summary)
            }
            result
        }.getOrElse { t ->
            AppLog.w(TAG, "读取下载列表失败：${t.message}")
            emptyList()
        }
    }

    private fun persist(list: List<SongSummary>) {
        if (!::storeFile.isInitialized) return
        runCatching {
            val arr = JSONArray()
            list.forEach { item ->
                arr.put(JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("artists", item.artists)
                    put("album", item.album)
                    put("duration_ms", item.durationMs)
                    put("cover", item.cover)
                    put("fee", item.fee)
                })
            }
            val tmp = File(storeFile.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { t ->
            AppLog.w(TAG, "保存下载列表失败：${t.message}")
        }
    }
}
