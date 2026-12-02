package com.ncmd.downloader.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 下载位置。 */
sealed class SaveTarget {
    /** 应用私有外部目录（无需任何权限）。 */
    data class AppDir(val dir: File) : SaveTarget() {
        val label: String get() = "应用私有目录"
        val detail: String get() = dir.absolutePath
    }

    /** 用户通过系统 SAF 选择的目录（支持外接 SD 卡）。 */
    data class Tree(val uri: Uri, val label: String) : SaveTarget()
}

sealed class CopyOutcome {
    data object Copied : CopyOutcome()
    data object Skipped : CopyOutcome()
    data class Failed(val error: String) : CopyOutcome()
}

/** 补充缺失歌词的扫描目标。 */
sealed class BackfillTarget {
    val label: String
        get() = when (this) {
            is Tree -> treeLabel
            is Dir -> "应用私有目录"
        }

    data class Tree(val uri: Uri, val treeLabel: String) : BackfillTarget()
    data class Dir(val dir: File) : BackfillTarget()
}

/**
 * 下载目录的持久化与 SAF 写入。
 *
 * 采用"引擎先写应用暂存目录 → Kotlin 通过 ContentResolver 复制到用户选择目录"的方案：
 * SAF 的 DocumentFile 无法直接被 Python 当作普通文件路径使用，暂存后复制既可靠又
 * 天然支持断点续传（暂存目录里的 .part 文件在进程重启后仍然存在）。
 */
object SafStore {
    private const val TAG = "SafStore"

    fun init(context: Context) {
        // 确保默认目录存在
        appMusicDir(context)
    }

    /** 应用私有的默认音乐目录（Android/data/<pkg>/files/Music）。 */
    fun appMusicDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            ?: File(context.filesDir, "Music")
        return base.apply { mkdirs() }
    }

    /** 当前下载目标（设置里没有有效 SAF 目录时回退到应用私有目录）。 */
    fun currentTarget(context: Context): SaveTarget {
        if (SettingsStore.saveMode == SettingsStore.MODE_SAF) {
            val uriStr = SettingsStore.saveTreeUri
            if (uriStr.isNotBlank()) {
                try {
                    val uri = Uri.parse(uriStr)
                    val label = SettingsStore.saveLabel.ifBlank { labelFor(context, uri) }
                    if (isUriUsable(context, uri)) {
                        return SaveTarget.Tree(uri, label)
                    }
                    AppLog.w(TAG, "已保存的下载目录不可用，回退到应用私有目录")
                } catch (t: Throwable) {
                    AppLog.w(TAG, "解析下载目录失败：${t.message}")
                }
            }
        }
        return SaveTarget.AppDir(appMusicDir(context))
    }

    fun isUriUsable(context: Context, uri: Uri): Boolean {
        if (!DocumentsContract.isTreeUri(uri)) {
            // 非 tree uri 也可能被某些文件管理器返回，尝试从树构建
        }
        return try {
            DocumentFile.fromTreeUri(context, uri)?.canWrite() == true
        } catch (t: Throwable) {
            false
        }
    }

    fun labelFor(context: Context, uri: Uri): String {
        return try {
            val doc = DocumentFile.fromTreeUri(context, uri)
            val name = doc?.name
            name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: uri.toString()
        } catch (t: Throwable) {
            uri.toString()
        }
    }

    /** 记录 SAF 目录并持久化读写权限。 */
    fun persistTree(context: Context, uri: Uri): String {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (t: Throwable) {
            AppLog.w(TAG, "持久化目录权限失败：${t.message}")
        }
        val label = labelFor(context, uri)
        SettingsStore.saveMode = SettingsStore.MODE_SAF
        SettingsStore.saveTreeUri = uri.toString()
        SettingsStore.saveLabel = label
        AppLog.i(TAG, "下载位置已设置为：$label")
        return label
    }

    /** 恢复为应用私有目录。 */
    fun useAppDir() {
        SettingsStore.saveMode = SettingsStore.MODE_APP
        SettingsStore.saveLabel = ""
        SettingsStore.saveTreeUri = ""
    }

    fun currentLabel(context: Context): String = when (val t = currentTarget(context)) {
        is SaveTarget.AppDir -> "应用私有目录（无需授权）"
        is SaveTarget.Tree -> t.label
    }

    /** 把暂存文件复制到 SAF 目录。relPath 可包含子目录（用 / 分隔）。 */
    suspend fun copyToTree(
        context: Context,
        target: SaveTarget.Tree,
        stagingFile: File,
        relPath: String,
        skipExisting: Boolean,
    ): CopyOutcome = withContext(Dispatchers.IO) {
        if (!stagingFile.isFile) {
            return@withContext CopyOutcome.Failed("暂存文件不存在")
        }
        val tree = try {
            DocumentFile.fromTreeUri(context, target.uri)
        } catch (t: Throwable) {
            null
        } ?: return@withContext CopyOutcome.Failed("无法访问下载目录，请重新选择保存位置")

        val segments = relPath.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return@withContext CopyOutcome.Failed("文件名无效")
        val fileName = segments.last()
        var dir = tree
        for (seg in segments.dropLast(1)) {
            dir = dir.findFile(seg) ?: dir.createDirectory(seg)
                ?: return@withContext CopyOutcome.Failed("无法创建子目录：$seg")
            if (!dir.isDirectory) return@withContext CopyOutcome.Failed("同名文件已存在，无法创建子目录：$seg")
        }

        val existing = dir.findFile(fileName)
        if (existing != null) {
            if (skipExisting && existing.length() > 0) {
                AppLog.i(TAG, "文件已存在，跳过复制：$relPath")
                return@withContext CopyOutcome.Skipped
            }
            if (!existing.delete()) {
                return@withContext CopyOutcome.Failed("无法覆盖已存在文件：$fileName")
            }
        }

        val mime = mimeTypeFor(fileName)
        val doc = dir.createFile(mime, fileName)
            ?: return@withContext CopyOutcome.Failed("无法创建文件：$fileName")
        try {
            context.contentResolver.openOutputStream(doc.uri, "w").use { out ->
                if (out == null) return@withContext CopyOutcome.Failed("无法写入文件：$fileName")
                stagingFile.inputStream().use { input ->
                    input.copyTo(out, 128 * 1024)
                }
            }
            if (doc.length() <= 0) {
                doc.delete()
                return@withContext CopyOutcome.Failed("写入文件失败：$fileName")
            }
            // 兼容早期构建的命名 bug：旧系统文件提供程序曾把 "x.lrc" 存成 "x.lrc.txt"，
            // 重新下载/复制同名歌词时顺手删除遗留的错误命名文件。
            if (fileName.endsWith(".lrc", ignoreCase = true)) {
                val legacy = dir.findFile(fileName + ".txt")
                if (legacy != null && legacy.isFile) {
                    AppLog.i(TAG, "清理旧版错误命名的歌词文件：${legacy.name}")
                    runCatching { legacy.delete() }
                }
            }
            AppLog.i(TAG, "已保存：$relPath (${doc.length()} B)")
            CopyOutcome.Copied
        } catch (t: Throwable) {
            AppLog.e(TAG, "复制到下载目录失败：$relPath", t)
            runCatching { doc.delete() }
            CopyOutcome.Failed("写入失败：${t.message ?: t}")
        }
    }

    /** 应用私有目录写入（当目标目录是 AppDir 时用于直接落盘）。 */
    suspend fun copyToAppDir(
        target: SaveTarget.AppDir,
        stagingFile: File,
        relPath: String,
        skipExisting: Boolean,
    ): CopyOutcome = withContext(Dispatchers.IO) {
        try {
            val dest = File(target.dir, relPath)
            if (dest.isFile && dest.length() > 0) {
                if (skipExisting) return@withContext CopyOutcome.Skipped
                dest.delete()
            }
            dest.parentFile?.mkdirs()
            val tmp = File(dest.absolutePath + ".tmp")
            stagingFile.inputStream().use { input ->
                tmp.outputStream().use { out -> input.copyTo(out, 128 * 1024) }
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            if (!dest.isFile || dest.length() <= 0) {
                return@withContext CopyOutcome.Failed("写入文件失败：$relPath")
            }
            CopyOutcome.Copied
        } catch (t: Throwable) {
            AppLog.e(TAG, "写入应用目录失败：$relPath", t)
            CopyOutcome.Failed("写入失败：${t.message ?: t}")
        }
    }

    // ---------------------------------------------------------------- 补充缺失歌词

    /** 保存"补充歌词"工具专用的目标目录（不影响下载位置设置）。 */
    fun persistBackfillTree(context: Context, uri: Uri): String {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (t: Throwable) {
            AppLog.w(TAG, "持久化补充歌词目录权限失败：${t.message}")
        }
        val label = labelFor(context, uri)
        SettingsStore.backfillTreeUri = uri.toString()
        SettingsStore.backfillTreeLabel = label
        AppLog.i(TAG, "补充歌词目录已设置为：$label")
        return label
    }

    fun clearBackfillTree() {
        SettingsStore.backfillTreeUri = ""
        SettingsStore.backfillTreeLabel = ""
    }

    /** 补充歌词工具的目标目录：优先使用工具自己选择的目录，否则使用当前下载位置。 */
    fun currentBackfillTarget(context: Context): BackfillTarget {
        val uriStr = SettingsStore.backfillTreeUri
        if (uriStr.isNotBlank()) {
            try {
                val uri = Uri.parse(uriStr)
                if (isUriUsable(context, uri)) {
                    val label = SettingsStore.backfillTreeLabel.ifBlank { labelFor(context, uri) }
                    return BackfillTarget.Tree(uri, label)
                }
                AppLog.w(TAG, "补充歌词目录不可用，回退到当前下载位置")
            } catch (t: Throwable) {
                AppLog.w(TAG, "解析补充歌词目录失败：${t.message}")
            }
        }
        return when (val target = currentTarget(context)) {
            is SaveTarget.Tree -> BackfillTarget.Tree(target.uri, target.label)
            is SaveTarget.AppDir -> BackfillTarget.Dir(target.dir)
        }
    }

    /** 在 SAF 目录中写入文本文件（用于 .lrc）。 */
    suspend fun writeTextToTree(
        context: Context,
        parent: DocumentFile,
        fileName: String,
        text: String,
        overwrite: Boolean,
    ): CopyOutcome = withContext(Dispatchers.IO) {
        try {
            val existing = parent.findFile(fileName)
            if (existing != null) {
                if (!overwrite && existing.length() > 0) {
                    return@withContext CopyOutcome.Skipped
                }
                if (!existing.delete()) {
                    return@withContext CopyOutcome.Failed("无法覆盖已存在文件：$fileName")
                }
            }
            val doc = parent.createFile(mimeTypeFor(fileName), fileName)
                ?: return@withContext CopyOutcome.Failed("无法创建文件：$fileName")
            try {
                context.contentResolver.openOutputStream(doc.uri, "w").use { out ->
                    if (out == null) return@withContext CopyOutcome.Failed("无法写入文件：$fileName")
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                if (doc.length() <= 0) {
                    doc.delete()
                    return@withContext CopyOutcome.Failed("写入文件失败：$fileName")
                }
                // 清理早期构建遗留的错误命名文件（xxx.lrc.txt）
                if (fileName.endsWith(".lrc", ignoreCase = true)) {
                    val legacy = parent.findFile(fileName + ".txt")
                    if (legacy != null && legacy.isFile) {
                        AppLog.i(TAG, "清理旧版错误命名的歌词文件：${legacy.name}")
                        runCatching { legacy.delete() }
                    }
                }
                CopyOutcome.Copied
            } catch (t: Throwable) {
                AppLog.e(TAG, "写入歌词失败：$fileName", t)
                runCatching { doc.delete() }
                CopyOutcome.Failed("写入失败：${t.message ?: t}")
            }
        } catch (t: Throwable) {
            AppLog.e(TAG, "写入 SAF 文件失败：$fileName", t)
            CopyOutcome.Failed("写入失败：${t.message ?: t}")
        }
    }

    /** 在应用私有目录中写入文本文件。 */
    suspend fun writeTextToDir(
        dir: File,
        fileName: String,
        text: String,
        overwrite: Boolean,
    ): CopyOutcome = withContext(Dispatchers.IO) {
        try {
            val dest = File(dir, fileName)
            if (dest.isFile && dest.length() > 0) {
                if (!overwrite) return@withContext CopyOutcome.Skipped
                dest.delete()
            }
            dest.writeText(text, Charsets.UTF_8)
            if (!dest.isFile || dest.length() <= 0) {
                return@withContext CopyOutcome.Failed("写入文件失败：$fileName")
            }
            CopyOutcome.Copied
        } catch (t: Throwable) {
            AppLog.e(TAG, "写入应用目录失败：$fileName", t)
            CopyOutcome.Failed("写入失败：${t.message ?: t}")
        }
    }

    /** 读取 SAF 文档的文本内容。 */
    suspend fun readTextFromDoc(context: Context, doc: DocumentFile): String? = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(doc.uri)?.use { input ->
                input.bufferedReader(Charsets.UTF_8).readText()
            }
        }.getOrNull()
    }

    suspend fun deleteDoc(doc: DocumentFile): Boolean = withContext(Dispatchers.IO) {
        runCatching { doc.delete() }.getOrDefault(false)
    }

    private fun mimeTypeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a", "mp4" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        // 注意：不能用 text/plain。ExternalStorageProvider 的 FileUtils.splitFileName 对
        // MimeTypeMap 不认识的扩展名（.lrc 不在 Android 的 MimeTypeMap 中）会把它当作文件名的一部分，
        // 再追加 MIME 的默认扩展名，从而得到 "xxx.lrc.txt"。
        // 使用默认 MIME（application/octet-stream）时，mimeTypeFromExt 会回退为同一默认值而判定匹配，
        // 扩展名 .lrc 会被原样保留。
        "lrc" -> "application/octet-stream"
        "txt" -> "text/plain"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        else -> "application/octet-stream"
    }
}
