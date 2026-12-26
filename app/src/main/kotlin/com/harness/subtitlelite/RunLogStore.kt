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
        return try {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("log dir")
            val current = File(directory, CURRENT)
            if (current.isFile && current.length() + bytes.size > maxBytes) rotate()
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
                } catch (_: IOException) { }
            }
        }
        val current = File(directory, CURRENT)
        if (current.isFile) {
            try {
                Files.move(current.toPath(), File(directory, "$CURRENT.1").toPath(),
                    StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) { }
        }
    }

    /** 当前日志在前（新→旧）。 */
    @Synchronized
    fun files(): List<File> = (0 until maxFiles).map { index ->
        File(directory, if (index == 0) CURRENT else "$CURRENT.$index")
    }.filter { it.isFile }

    @Synchronized
    fun read(file: File, maxChars: Int = 200_000): String {
        if (file.parentFile?.canonicalFile != directory.canonicalFile || !file.isFile) return ""
        return try {
            val text = String(file.readBytes(), Charsets.UTF_8)
            if (text.length <= maxChars) text else "…（仅显示末尾部分）\n" + text.takeLast(maxChars)
        } catch (_: IOException) {
            ""
        } catch (_: SecurityException) {
            ""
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
        store?.append(level, event, detail)
    }

    fun current(): RotatingLogStore? = store
}
