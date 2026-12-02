package com.ncmd.downloader.model

import org.json.JSONArray
import org.json.JSONObject

/** 本地音频文件标签探测结果（来自 Python `probe_audio`）。 */
data class AudioProbe(
    val format: String,
    val durationMs: Long,
    val title: String,
    val artists: String,
    val album: String,
    val comment: String,
    val songId: Long,
    val idSource: String,
    val filename: String,
) {
    val hasMetadata: Boolean
        get() = title.isNotBlank() || artists.isNotBlank() || filename.isNotBlank()
}

/** 搜索匹配到的歌曲。 */
data class LyricsMatch(
    val songId: Long,
    val title: String,
    val artists: String,
    val album: String,
    val durationMs: Long,
    val score: Double,
)

/** 歌词查询结果（来自 `fetch_lyrics_by_id` / `match_lyrics`）。 */
data class LyricsLookup(
    val hasLyric: Boolean,
    val lyric: String,
    val match: LyricsMatch?,
    val candidates: List<LyricsMatch>,
)

/** 补充任务整体状态。 */
enum class BackfillStatus { IDLE, SCANNING, RUNNING, FINISHED, CANCELLED, FAILED }

/** 单个文件处理状态。 */
enum class BackfillItemState {
    PENDING, PROBING, MATCHING, WRITING, EXACT, SEARCH, CONVERTED, UNMATCHED, SKIPPED, FAILED
}

data class BackfillCandidate(
    val songId: Long,
    val title: String,
    val artists: String,
    val score: Double,
)

data class BackfillItem(
    val id: Int,
    val fileName: String,
    val relPath: String,
    val parentPath: String,
    val state: BackfillItemState = BackfillItemState.PENDING,
    val detail: String = "",
    val songId: Long = 0,
    val confidence: Double = 0.0,
    /** 歌词来源：tag（标签中的歌曲 ID） / search（搜索匹配） / convert（旧 .lrc.txt 转换） */
    val source: String = "",
    val candidates: List<BackfillCandidate> = emptyList(),
    val lrcName: String = "",
) {
    val stateLabel: String
        get() = when (state) {
            BackfillItemState.PENDING -> "等待"
            BackfillItemState.PROBING -> "读取标签"
            BackfillItemState.MATCHING -> "匹配中"
            BackfillItemState.WRITING -> "写入歌词"
            BackfillItemState.EXACT -> "已补全（精确）"
            BackfillItemState.SEARCH -> "已补全（搜索）"
            BackfillItemState.CONVERTED -> "已转换 .lrc.txt"
            BackfillItemState.UNMATCHED -> "未匹配"
            BackfillItemState.SKIPPED -> "跳过"
            BackfillItemState.FAILED -> "失败"
        }
}

data class BackfillOptions(
    /** 递归扫描子文件夹。 */
    val recursive: Boolean = true,
    /** 标签里没有歌曲 ID 时，使用搜索匹配（高置信度才自动写入）。 */
    val useSearch: Boolean = true,
    /** 把旧版遗留的 "xxx.lrc.txt" 转换为 "xxx.lrc"。 */
    val convertLrcTxt: Boolean = true,
    /** 覆盖已存在的 .lrc。 */
    val overwriteLrc: Boolean = false,
    /** 搜索匹配自动写入的最低置信度。 */
    val minScore: Double = 0.8,
)

data class BackfillProgress(
    val status: BackfillStatus = BackfillStatus.IDLE,
    val targetLabel: String = "",
    val total: Int = 0,
    val processed: Int = 0,
    val exactCount: Int = 0,
    val searchCount: Int = 0,
    val convertedCount: Int = 0,
    val skippedCount: Int = 0,
    val unmatchedCount: Int = 0,
    val failedCount: Int = 0,
    val currentFile: String = "",
    val items: List<BackfillItem> = emptyList(),
    val message: String = "",
    val report: String = "",
) {
    val isBusy: Boolean
        get() = status == BackfillStatus.SCANNING || status == BackfillStatus.RUNNING

    val writtenCount: Int
        get() = exactCount + searchCount + convertedCount

    val progressPercent: Int
        get() = if (total <= 0) 0 else (processed * 100 / total).coerceIn(0, 100)
}

// ---------------------------------------------------------------- JSON 解析

internal fun JSONObject.toAudioProbe(): AudioProbe {
    val tags = optJSONObject("tags")
    return AudioProbe(
        format = optString("format", ""),
        durationMs = optLong("duration_ms", 0),
        title = tags?.optString("title", "") ?: "",
        artists = tags?.optString("artists", "") ?: "",
        album = tags?.optString("album", "") ?: "",
        comment = tags?.optString("comment", "") ?: "",
        songId = optLong("song_id", 0),
        idSource = optString("id_source", ""),
        filename = optString("filename", ""),
    )
}

internal fun JSONObject.toLyricsMatch(): LyricsMatch = LyricsMatch(
    songId = optLong("song_id", 0),
    title = optString("title", ""),
    artists = optString("artists", ""),
    album = optString("album", ""),
    durationMs = optLong("duration_ms", 0),
    score = optDouble("score", 0.0),
)

private fun JSONArray.toMatches(): List<LyricsMatch> {
    val list = ArrayList<LyricsMatch>(length())
    for (i in 0 until length()) {
        val obj = optJSONObject(i) ?: continue
        list.add(obj.toLyricsMatch())
    }
    return list
}

internal fun JSONObject.toLyricsLookup(): LyricsLookup {
    val matchObj = optJSONObject("match")
    val candidates = optJSONArray("candidates")?.toMatches() ?: emptyList()
    return LyricsLookup(
        hasLyric = optBoolean("has_lyric", false),
        lyric = optString("lyric", ""),
        match = matchObj?.toLyricsMatch(),
        candidates = candidates,
    )
}
