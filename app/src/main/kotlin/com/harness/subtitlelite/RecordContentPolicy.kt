package com.harness.subtitlelite

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.UUID

/** 记录页读取结果。INVALID 表示不是可展示的 UTF-8 文本，UNREADABLE 表示本机读取失败。 */
internal enum class RecordTextState { OK, EMPTY, MISSING, UNREADABLE, INVALID }

internal data class RecordText(
    val state: RecordTextState,
    val text: String,
    val truncated: Boolean,
    val totalBytes: Long
)

internal enum class SnapshotOutcome { OK, EMPTY, MISSING, INVALID, TOO_LARGE, FAILED }

/**
 * 记录正文的有界读写。显示只读取固定上限的字节；导出先流式复制并整体校验，再交给系统文件对话框。
 * 不把文件长度、损坏的 UTF-8 或控制字符当作字符串长度处理，异常内容只返回降级状态。
 */
internal object RecordContent {
    const val DEFAULT_PREVIEW_BYTES = 128 * 1024
    // 合法 200 段 × 原文/译文 × 2000 UTF-16 单元的中文约 2.4 MB（UTF-8），4 MiB 留足头尾与标记余量。
    const val MAX_RECOVERY_BYTES = 4 * 1024 * 1024
    const val MAX_TRANSCRIPT_EXPORT_BYTES = 16L * 1024 * 1024
    const val MAX_LOG_FILE_EXPORT_BYTES = 4L * 1024 * 1024
    private const val COPY_CHUNK = 8 * 1024

    fun readPreview(
        file: File,
        maxBytes: Int = DEFAULT_PREVIEW_BYTES,
        fromEnd: Boolean = false
    ): RecordText {
        if (maxBytes <= 0) return RecordText(RecordTextState.INVALID, "", false, 0)
        try {
            if (!file.isFile) return RecordText(RecordTextState.MISSING, "", false, 0)
            val total = file.length()
            if (total <= 0L) return RecordText(RecordTextState.EMPTY, "", false, total.coerceAtLeast(0))
            val take = minOf(total, maxBytes.toLong()).toInt()
            if (take <= 0) return RecordText(RecordTextState.EMPTY, "", false, total)
            val start = if (fromEnd && total > take) total - take else 0L
            val bytes = ByteArray(take)
            var read = 0
            RandomAccessFile(file, "r").use { source ->
                source.seek(start)
                while (read < take) {
                    val count = source.read(bytes, read, take - read)
                    if (count < 0) break
                    if (count == 0) continue
                    read += count
                }
            }
            if (read <= 0) return RecordText(RecordTextState.EMPTY, "", false, total)
            var skip = 0
            // 尾部片段可能从多字节字符中间开始；至多越过 3 个续字节到下一个码点边界。
            if (start > 0L) {
                while (skip < 3 && skip < read && (bytes[skip].toInt() and 0xC0) == 0x80) skip++
            }
            val count = read - skip
            val whole = start == 0L && skip == 0 && read.toLong() == total
            if (count <= 0) return RecordText(RecordTextState.INVALID, "", !whole, total)
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val input = ByteBuffer.wrap(bytes, skip, count)
            val output = CharBuffer.allocate(count + 8)
            val decoded = decoder.decode(input, output, whole)
            if (decoded.isError) return RecordText(RecordTextState.INVALID, "", !whole, total)
            if (whole) {
                val flushed = decoder.flush(output)
                if (flushed.isError) return RecordText(RecordTextState.INVALID, "", false, total)
            }
            output.flip()
            val text = output.toString()
            if (text.any(::unexpectedControl)) {
                return RecordText(RecordTextState.INVALID, "", !whole, total)
            }
            val truncated = !whole
            val state = if (text.isEmpty() && !truncated) RecordTextState.EMPTY else RecordTextState.OK
            return RecordText(state, text, truncated, total)
        } catch (_: IOException) {
            return RecordText(RecordTextState.UNREADABLE, "", false, 0)
        } catch (_: SecurityException) {
            return RecordText(RecordTextState.UNREADABLE, "", false, 0)
        }
    }

    private fun unexpectedControl(ch: Char): Boolean =
        Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t'

    /**
     * 将普通文本文件有界复制为唯一快照，并流式校验完整内容。任何失败都删除未完成的快照，
     * 不向调用者返回原始字节或异常消息。目标必须是调用者新建的私有临时路径。
     */
    fun snapshotUtf8File(source: File, destination: File, maxBytes: Long): SnapshotOutcome {
        if (maxBytes <= 0L) return SnapshotOutcome.TOO_LARGE
        var complete = false
        // 只有 createNewFile 成功创建的目标才归本次调用所有；已存在的目标/目录、缺失来源一律不删。
        var owned = false
        try {
            if (!source.isFile) return SnapshotOutcome.MISSING
            val parent = destination.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) return SnapshotOutcome.FAILED
            if (!destination.createNewFile()) return SnapshotOutcome.FAILED
            owned = true
            var total = 0L
            FileInputStream(source).use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(COPY_CHUNK)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        if (total > maxBytes) return SnapshotOutcome.TOO_LARGE
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                }
            }
            if (total == 0L) return SnapshotOutcome.EMPTY
            if (!isValidUtf8Text(destination)) return SnapshotOutcome.INVALID
            complete = true
            return SnapshotOutcome.OK
        } catch (_: IOException) {
            return SnapshotOutcome.FAILED
        } catch (_: SecurityException) {
            return SnapshotOutcome.FAILED
        } finally {
            if (owned && !complete) deleteQuietly(destination)
        }
    }

    private fun isValidUtf8Text(file: File): Boolean {
        try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            InputStreamReader(FileInputStream(file), decoder).use { reader ->
                val chars = CharArray(COPY_CHUNK)
                while (true) {
                    val count = reader.read(chars)
                    if (count < 0) return true
                    for (index in 0 until count) {
                        if (unexpectedControl(chars[index])) return false
                    }
                }
            }
        } catch (_: CharacterCodingException) {
            return false
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
    }

    internal fun deleteQuietly(file: File) {
        try {
            if (file.isFile) file.delete()
        } catch (_: SecurityException) {
        }
    }
}

/** 系统文件对话框打开期间只保存不透明令牌和建议文件名，不保存正文，也不使用跨 Activity 的静态内容。 */
internal data class PendingExport(val token: String, val suggestedName: String) {
    companion object {
        private val TOKEN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        fun create(name: String): PendingExport? = restore(UUID.randomUUID().toString(), name)

        fun restore(token: String?, name: String?): PendingExport? {
            if (token == null || name == null || !TOKEN.matches(token)) return null
            if (name.isEmpty() || name.length > 160 || name == "." || name == "..") return null
            if (name.any { it.isISOControl() || it == '/' || it == '\\' || it == ':' }) return null
            return PendingExport(token, name)
        }
    }
}

/** 私有、可清理的导出暂存文件；只删除本工具创建的 UUID 命名文件。 */
internal object RecordExportFiles {
    private val SNAPSHOT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.txt")
    private const val STALE_AFTER_MS = 24L * 60L * 60L * 1000L

    fun directory(cacheDir: File): File = File(cacheDir, "record_exports")

    fun path(directory: File, token: String): File? {
        val pending = PendingExport.restore(token, "check.txt") ?: return null
        return File(directory, pending.token + ".txt")
    }

    fun delete(directory: File, token: String): Boolean {
        val target = path(directory, token) ?: return false
        return try {
            if (target.isFile) target.delete() else false
        } catch (_: SecurityException) {
            false
        }
    }

    fun cleanupStale(directory: File, nowMs: Long, maxAgeMs: Long = STALE_AFTER_MS): Int {
        val files = try {
            if (!directory.isDirectory) return 0
            directory.listFiles().orEmpty()
        } catch (_: SecurityException) {
            return 0
        }
        var removed = 0
        val cutoff = nowMs - maxAgeMs.coerceAtLeast(0)
        for (file in files) {
            try {
                if (file.isFile && SNAPSHOT.matches(file.name) && file.lastModified() < cutoff && file.delete()) removed++
            } catch (_: SecurityException) {
            }
        }
        return removed
    }
}
