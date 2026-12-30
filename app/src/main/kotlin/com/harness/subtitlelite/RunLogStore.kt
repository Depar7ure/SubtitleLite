package com.harness.subtitlelite

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant

/**
 * 普通用户可调阅的运行日志只允许白名单形状的元数据：小写事件名、`key=value` 细节，
 * 值限定为短 ASCII 标识/数字。字幕正文、凭据、URL、异常消息和自由文本都不会落盘。
 */
internal object LogSanitizer {
    private val EVENT = Regex("^[a-z][a-z0-9_.-]{0,48}$")
    private val KEY = Regex("^[a-z][a-z0-9_]{0,23}$")
    private val VALUE = Regex("^[A-Za-z0-9_.%+-]{1,40}$")
    private val BLOCKED_KEYS = setOf(
        "text", "source", "original", "translation", "subtitle", "caption", "content",
        "key", "api_key", "apikey", "token", "secret", "authorization", "url", "uri",
        "endpoint", "query", "body", "payload", "response", "audio", "wav", "pcm"
    )
    private val LEVELS = setOf("DEBUG", "INFO", "WARN", "ERROR")

    fun eventName(name: String): String? = name.takeIf { EVENT.matches(it) }

    fun detail(detail: String): String {
        val output = ArrayList<String>()
        for (part in detail.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            val at = part.indexOf('=')
            if (at <= 0) continue
            val key = part.substring(0, at)
            val value = part.substring(at + 1)
            if (!KEY.matches(key) || key in BLOCKED_KEYS) continue
            if (!VALUE.matches(value)) continue
            if (value.contains("://") || value.contains('@') || value.contains('/')) continue
            output += "$key=$value"
            if (output.size >= 12) break
        }
        return output.joinToString(" ").take(240)
    }

    /** 返回一条可落盘的记录（不含换行）；事件名非法返回 null，整条丢弃。 */
    fun line(level: String, event: String, detail: String, nowMillis: Long): String? {
        val safeEvent = eventName(event) ?: return null
        val safeLevel = level.uppercase().takeIf { it in LEVELS } ?: "INFO"
        val safeDetail = detail(detail)
        val stamp = Instant.ofEpochMilli(nowMillis).toString()
        return if (safeDetail.isEmpty()) "$stamp $safeLevel $safeEvent" else "$stamp $safeLevel $safeEvent $safeDetail"
    }
}

/**
 * `run.log` 当前文件 + `run.log.1..maxFiles-1` 轮转归档；单文件上限 maxBytes，总文件数上限 maxFiles。
 * 与字幕会话 TXT（另一目录、最多 5 个会话、独立清除入口）分开保存，互不混淆。
 */
internal class RotatingLogStore(
    private val directory: File,
    private val maxBytes: Int = 1_048_576,
    private val maxFiles: Int = 5,
    private val clock: () -> Long = System::currentTimeMillis
) {
    init {
        require(maxBytes >= 256) { "maxBytes too small" }
        require(maxFiles >= 1) { "maxFiles must be positive" }
    }

    @Synchronized
    fun append(level: String, event: String, detail: String): Boolean {
        val record = LogSanitizer.line(level, event, detail, clock()) ?: return false
        val bytes = (record + "\n").toByteArray(Charsets.UTF_8)
        // 配置的上限小到连一条完整记录都放不下时宁可丢弃，也不能写出超限文件。
        if (bytes.size > maxBytes) return false
        return try {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("log dir")
            if (!directory.isDirectory) throw IOException("log path is not a directory")
            val current = File(directory, CURRENT)
            if (current.isFile && current.length() > maxBytes - bytes.size) rotate()
            // 轮转失败时保留旧文件并拒绝本次追加，绝不继续把当前文件写到上限之外。
            if (current.isFile && current.length() > maxBytes - bytes.size) return false
            FileOutputStream(current, true).use { output ->
                output.write(bytes)
                output.flush()
            }
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    @Synchronized
    private fun rotate() {
        if (maxFiles <= 1) {
            File(directory, CURRENT).delete()
            return
        }
        File(directory, "$CURRENT.${maxFiles - 1}").delete()
        for (index in maxFiles - 2 downTo 1) {
            val from = File(directory, "$CURRENT.$index")
            if (from.isFile) {
                try {
                    Files.move(from.toPath(), File(directory, "$CURRENT.${index + 1}").toPath(),
                        StandardCopyOption.REPLACE_EXISTING)
                } catch (_: IOException) { } catch (_: SecurityException) { }
            }
        }
        val current = File(directory, CURRENT)
        if (current.isFile) {
            try {
                Files.move(current.toPath(), File(directory, "$CURRENT.1").toPath(),
                    StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) { } catch (_: SecurityException) { }
        }
    }

    /** 当前日志在前（新→旧）。 */
    @Synchronized
    fun files(): List<File> = try {
        (0 until maxFiles).map { index ->
            File(directory, if (index == 0) CURRENT else "$CURRENT.$index")
        }.filter { it.isFile }
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun owns(file: File): Boolean = try {
        file.parentFile?.canonicalFile == directory.canonicalFile
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun isKnownLog(file: File): Boolean {
        try {
            if (!owns(file) || !file.isFile) return false
            if (file.name == CURRENT) return true
            val prefix = "$CURRENT."
            if (!file.name.startsWith(prefix)) return false
            val index = file.name.substring(prefix.length).toIntOrNull() ?: return false
            return file.name == "$CURRENT.$index" && index in 1 until maxFiles
        } catch (_: SecurityException) {
            return false
        }
    }

    @Synchronized
    fun read(file: File, maxChars: Int = 200_000): String {
        if (maxChars <= 0 || !isKnownLog(file)) return ""
        val maxBytes = if (maxChars > (Int.MAX_VALUE - 3) / 4) Int.MAX_VALUE else maxChars * 4 + 3
        val preview = RecordContent.readPreview(file, maxBytes, fromEnd = true)
        return when (preview.state) {
            RecordTextState.OK -> if (!preview.truncated && preview.text.length <= maxChars) {
                preview.text
            } else {
                "…（仅显示末尾部分）\n" + preview.text.takeLast(maxChars)
            }
            RecordTextState.INVALID -> "…（日志内容异常，无法按 UTF-8 读取）"
            else -> ""
        }
    }

    /** 为单个日志文件建立有界的独立快照，导出不会混入其它归档或字幕会话。 */
    @Synchronized
    fun snapshot(file: File, destination: File,
                 maxBytes: Long = RecordContent.MAX_LOG_FILE_EXPORT_BYTES): SnapshotOutcome {
        if (!isKnownLog(file)) return SnapshotOutcome.MISSING
        return RecordContent.snapshotUtf8File(file, destination, maxBytes)
    }

    /**
     * 汇总本存储的当前/归档日志到独立快照。逐段写入且正文最多 maxChars 个字符，内存占用有界；
     * 不读取会话目录。失败时清理未完成的快照。
     */
    @Synchronized
    fun snapshotAllForExport(destination: File, maxChars: Int = EXPORT_TEXT_CHARS): SnapshotOutcome {
        if (maxChars <= 0) return SnapshotOutcome.FAILED
        var complete = false
        // 仅清理本次成功新建的快照；预先存在的目标不是本次调用的产物，失败时不得删除或截断。
        var owned = false
        try {
            val parent = destination.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) return SnapshotOutcome.FAILED
            if (!destination.createNewFile()) return SnapshotOutcome.FAILED
            owned = true
            val selected = files()
            FileOutputStream(destination).use { stream ->
                stream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write("SubtitleLite 运行日志导出（UTF-8，仅脱敏元数据）\n")
                    writer.write("导出时间(UTC): ${Instant.ofEpochMilli(clock())}\n")
                    writer.write("文件数: ${selected.size}，单文件上限 1 MiB\n")
                    var remaining = maxChars
                    for (file in selected) {
                        if (remaining <= 0) break
                        val block = "\n===== ${file.name} =====\n" + read(file, 250_000)
                        val piece = if (block.length <= remaining) block else block.substring(0, remaining)
                        writer.write(piece)
                        remaining -= piece.length
                        if (piece.length < block.length) break
                    }
                }
            }
            complete = true
            return SnapshotOutcome.OK
        } catch (_: IOException) {
            return SnapshotOutcome.FAILED
        } catch (_: SecurityException) {
            return SnapshotOutcome.FAILED
        } finally {
            if (owned && !complete) RecordContent.deleteQuietly(destination)
        }
    }

    @Synchronized
    fun clear(): Int {
        var deleted = 0
        for (file in files()) {
            try { if (file.delete()) deleted++ } catch (_: SecurityException) { }
        }
        return deleted
    }

    companion object {
        const val CURRENT = "run.log"
        const val EXPORT_TEXT_CHARS = 900_000
    }
}

/** Android 进程级入口：初始化后 DebugLog 的普通用户事件经此处脱敏轮转落盘。 */
internal object RunLog {
    @Volatile private var store: RotatingLogStore? = null
    @Volatile private var attachedPath: String? = null

    fun attach(directory: File) {
        val path = directory.absolutePath
        if (attachedPath == path) return
        synchronized(this) {
            if (attachedPath == path) return
            store = RotatingLogStore(directory)
            attachedPath = path
        }
    }

    fun record(level: String, event: String, detail: String = "") {
        try {
            store?.append(level, event, detail)
        } catch (_: RuntimeException) {
            // 记录元数据失败不能影响采集或记录页本身。
        }
    }

    fun current(): RotatingLogStore? = store
}
