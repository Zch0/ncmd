package com.ncmd.downloader.model

import org.json.JSONArray
import org.json.JSONObject

/** 账号信息（来自 Python 引擎 account_status / login）。 */
data class AccountInfo(
    val loggedIn: Boolean,
    val anonymous: Boolean,
    val uid: Long,
    val nickname: String,
    val avatarUrl: String,
    val vipType: Int,
    val vipLabel: String,
    val level: Int,
    val lastIp: String,
) {
    val displayName: String
        get() = when {
            loggedIn && nickname.isNotBlank() -> nickname
            anonymous -> "未登录（匿名）"
            else -> "未登录"
        }

    val isVip: Boolean get() = loggedIn && vipType != 0
}

data class TrackBrief(
    val id: Long,
    val no: Int,
    val title: String,
    val artists: String,
    val album: String,
    val durationMs: Long,
    val cover: String,
)

data class ResolveResult(
    val kind: String,
    val id: String,
    val title: String,
    val subtitle: String,
    val cover: String,
    val trackCount: Int,
    val tracks: List<TrackBrief>,
    val previewTruncated: Boolean,
) {
    val kindLabel: String
        get() = when (kind) {
            "playlist" -> "歌单"
            "song" -> "单曲"
            "album" -> "专辑"
            "artist" -> "歌手"
            "user" -> "用户"
            else -> kind
        }
}

/** 搜索 / 下载列表通用的单曲信息。 */
data class SongSummary(
    val id: Long,
    val title: String,
    val artists: String,
    val album: String,
    val durationMs: Long,
    val cover: String,
    val fee: Int = 0,
) {
    val isVip: Boolean get() = fee == 1
    val isPaid: Boolean get() = fee == 4

    val feeLabel: String
        get() = when (fee) {
            1 -> "VIP"
            4 -> "付费专辑"
            else -> ""
        }
}

data class SearchResult(
    val keyword: String,
    val total: Int,
    val offset: Int,
    val limit: Int,
    val hasMore: Boolean,
    val tracks: List<SongSummary>,
)

data class PlayUrlInfo(
    val songId: Long,
    val url: String,
    val level: String,
    val type: String,
    val trial: Boolean,
    val trialStartMs: Long,
    val trialEndMs: Long,
)

data class TaskInfo(
    val taskId: String,
    val title: String,
    val kind: String,
    val id: String,
    val quality: String,
    val total: Int,
    val stagingDir: String,
    val inPlace: Boolean,
    val subfolder: String,
)

data class DownloadItem(
    val id: Long,
    val no: Int,
    val title: String,
    val artists: String,
    val state: String,
    val progress: Int,
    val bytesDone: Long,
    val bytesTotal: Long,
    val speed: Long,
    val relPath: String,
    val error: String,
    val copied: Boolean,
    val size: Long,
    /** 需要随音频一起复制到 SAF 目标目录的附属文件（相对于 staging_dir，如 .lrc 歌词）。 */
    val sidecars: List<String> = emptyList(),
) {
    val isFinished: Boolean get() = state == "done" || state == "skipped"
    val isFailed: Boolean get() = state == "failed"
    val isActive: Boolean get() = state == "downloading" || state == "fetching" || state == "tagging"

    val stateLabel: String
        get() = when (state) {
            "pending" -> "等待中"
            "fetching" -> "获取地址"
            "downloading" -> "下载中"
            "tagging" -> "写入标签"
            "done" -> "已完成"
            "skipped" -> "已跳过"
            "failed" -> "失败"
            else -> state
        }
}

data class DownloadCounts(
    val total: Int = 0,
    val done: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val downloading: Int = 0,
    val pending: Int = 0,
)

data class DownloadBytes(
    val done: Long = 0,
    val total: Long = 0,
    val speed: Long = 0,
    val etaSeconds: Long = -1,
)

data class DownloadState(
    val status: String,
    val task: TaskInfo?,
    val items: List<DownloadItem>,
    val counts: DownloadCounts,
    val bytes: DownloadBytes,
) {
    val isRunning: Boolean get() = status == "downloading"
    val isPaused: Boolean get() = status == "paused"
    val isFinished: Boolean get() = status == "completed" || status == "failed" || status == "cancelled"
    val hasTask: Boolean get() = task != null
    val progressPercent: Int
        get() {
            if (bytes.total > 0) {
                return ((bytes.done * 100) / bytes.total).toInt().coerceIn(0, 100)
            }
            if (counts.total > 0) {
                return ((counts.done + counts.skipped + counts.failed) * 100) / counts.total
            }
            return 0
        }
}

data class LogLine(
    val seq: Long,
    val ts: String,
    val level: String,
    val msg: String,
    val source: String = "engine",
)

data class EngineVersions(
    val python: String,
    val pyncm: String,
    val requests: String,
)

data class NetworkTestResult(
    val ok: Boolean,
    val apiOk: Boolean,
    val cdnOk: Boolean,
    val apiMs: Long,
    val cdnMs: Long,
    val ip: String,
    val detail: String,
)

class EngineException(message: String, val detail: String = "") : Exception(message)

internal fun JSONObject.optStringOr(default: String, key: String): String =
    if (has(key) && !isNull(key)) optString(key) else default

internal fun JSONObject.toAccount(): AccountInfo = AccountInfo(
    loggedIn = optBoolean("logged_in", false),
    anonymous = optBoolean("anonymous", false),
    uid = optLong("uid", 0),
    nickname = optStringOr("", "nickname"),
    avatarUrl = optStringOr("", "avatar_url"),
    vipType = optInt("vip_type", 0),
    vipLabel = optStringOr("非VIP", "vip_label"),
    level = optInt("level", 0),
    lastIp = optStringOr("", "last_ip"),
)

internal fun JSONObject.toTrack(): TrackBrief = TrackBrief(
    id = optLong("id", 0),
    no = optInt("no", 0),
    title = optStringOr("", "title"),
    artists = optStringOr("", "artists"),
    album = optStringOr("", "album"),
    durationMs = optLong("duration_ms", 0),
    cover = optStringOr("", "cover"),
)

internal fun JSONObject.toResolve(): ResolveResult {
    val arr: JSONArray = optJSONArray("tracks") ?: JSONArray()
    val tracks = ArrayList<TrackBrief>(arr.length())
    for (i in 0 until arr.length()) tracks.add(arr.getJSONObject(i).toTrack())
    return ResolveResult(
        kind = optStringOr("song", "kind"),
        id = optStringOr("", "id"),
        title = optStringOr("", "title"),
        subtitle = optStringOr("", "subtitle"),
        cover = optStringOr("", "cover"),
        trackCount = optInt("track_count", tracks.size),
        tracks = tracks,
        previewTruncated = optBoolean("preview_truncated", false),
    )
}

internal fun JSONObject.toItem(): DownloadItem = DownloadItem(
    id = optLong("id", 0),
    no = optInt("no", 0),
    title = optStringOr("", "title"),
    artists = optStringOr("", "artists"),
    state = optStringOr("pending", "state"),
    progress = optInt("progress", -1),
    bytesDone = optLong("bytes_done", 0),
    bytesTotal = optLong("bytes_total", 0),
    speed = optLong("speed", 0),
    relPath = optStringOr("", "rel_path"),
    error = optStringOr("", "error"),
    copied = optBoolean("copied", false),
    size = optLong("size", 0),
    sidecars = optJSONArray("sidecars")?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            arr.optString(i, "").takeIf { it.isNotBlank() }
        }
    } ?: emptyList(),
)

internal fun JSONObject.toDownloadState(): DownloadState {
    val task = optJSONObject("task")?.let {
        TaskInfo(
            taskId = it.optStringOr("", "task_id"),
            title = it.optStringOr("", "title"),
            kind = it.optStringOr("", "kind"),
            id = it.optStringOr("", "id"),
            quality = it.optStringOr("standard", "quality"),
            total = it.optInt("total", 0),
            stagingDir = it.optStringOr("", "staging_dir"),
            inPlace = it.optBoolean("in_place", false),
            subfolder = it.optStringOr("", "subfolder"),
        )
    }
    val countsObj = optJSONObject("counts")
    val bytesObj = optJSONObject("bytes")
    val arr = optJSONArray("items") ?: JSONArray()
    val items = ArrayList<DownloadItem>(arr.length())
    for (i in 0 until arr.length()) items.add(arr.getJSONObject(i).toItem())
    return DownloadState(
        status = optStringOr("idle", "status"),
        task = task,
        items = items,
        counts = DownloadCounts(
            total = countsObj?.optInt("total", 0) ?: items.size,
            done = countsObj?.optInt("done", 0) ?: 0,
            failed = countsObj?.optInt("failed", 0) ?: 0,
            skipped = countsObj?.optInt("skipped", 0) ?: 0,
            downloading = countsObj?.optInt("downloading", 0) ?: 0,
            pending = countsObj?.optInt("pending", 0) ?: 0,
        ),
        bytes = DownloadBytes(
            done = bytesObj?.optLong("done", 0) ?: 0,
            total = bytesObj?.optLong("total", 0) ?: 0,
            speed = bytesObj?.optLong("speed", 0) ?: 0,
            etaSeconds = bytesObj?.optLong("eta_seconds", -1) ?: -1,
        ),
    )
}

internal fun JSONObject.toSongSummary(): SongSummary = SongSummary(
    id = optLong("id", 0),
    title = optStringOr("", "title"),
    artists = optStringOr("", "artists"),
    album = optStringOr("", "album"),
    durationMs = optLong("duration_ms", 0),
    cover = optStringOr("", "cover"),
    fee = optInt("fee", 0),
)

internal fun JSONObject.toSearchResult(): SearchResult {
    val arr: JSONArray = optJSONArray("tracks") ?: JSONArray()
    val tracks = ArrayList<SongSummary>(arr.length())
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i) ?: continue
        val summary = item.toSongSummary()
        if (summary.id > 0) tracks.add(summary)
    }
    return SearchResult(
        keyword = optStringOr("", "keyword"),
        total = optInt("total", tracks.size),
        offset = optInt("offset", 0),
        limit = optInt("limit", tracks.size),
        hasMore = optBoolean("has_more", false),
        tracks = tracks,
    )
}

internal fun JSONObject.toPlayUrlInfo(): PlayUrlInfo = PlayUrlInfo(
    songId = optLong("song_id", 0),
    url = optStringOr("", "url"),
    level = optStringOr("", "level"),
    type = optStringOr("", "type"),
    trial = optBoolean("trial", false),
    trialStartMs = optLong("trial_start_ms", 0),
    trialEndMs = optLong("trial_end_ms", 0),
)

internal fun JSONObject.toEngineVersions(): EngineVersions = EngineVersions(
    python = optStringOr("", "python"),
    pyncm = optStringOr("", "pyncm"),
    requests = optStringOr("", "requests"),
)
