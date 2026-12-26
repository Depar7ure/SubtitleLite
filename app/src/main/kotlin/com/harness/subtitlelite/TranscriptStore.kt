package com.harness.subtitlelite

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.Locale

/** 一次字幕会话写 TXT 所需的不可变快照；key 只含时间戳与会话序号，不含任何正文。 */
internal data class TranscriptSession(
    val key: String,
    val sessionId: Long,
    val startedAtMs: Long,
    val endedAtMs: Long?,
    val modeLabel: String,
    val directionLabel: String,
    val entries: List<CaptionEntry>
)

internal data class TranscriptRecord(val file: File, val key: String, val sizeBytes: Long, val modifiedAtMs: Long)

/**
 * 本地字幕会话 TXT：只保存有至少一段定稿字幕的成功会话，最多保留最近 maxCompleted 个完成文件。
 * 活动会话保存在 active-<key>.txt 检查点，独立于 5 份完成记录；停止时原子转正，异常退出后启动时
 * 幂等恢复一次并标“异常结束”。目录/文件 I/O 全部用纯 JVM API，可由宿主 JVM 离线测试。
 */
internal class TranscriptStore(
    val directory: File,
    val maxCompleted: Int = 5,
    private val clock: () -> Long = System::currentTimeMillis
) {
    init {
        require(maxCompleted >= 1) { "maxCompleted must be positive" }
    }

    companion object {
        private val KEY = Regex("[0-9]{13}-[0-9]{1,19}")
        private val COMPLETED = Regex("session-[0-9]{13}-[0-9]{1,19}\\.txt")
        private val ACTIVE = Regex("active-[0-9]{13}-[0-9]{1,19}\\.txt")

        fun token(nowMs: Long, sessionId: Long): String =
            String.format(Locale.ROOT, "%013d-%d", nowMs.coerceAtLeast(0), sessionId.coerceAtLeast(1))
    }

    private fun completedFile(key: String) = File(directory, "session-$key.txt")
    private fun activeFile(key: String) = File(directory, "active-$key.txt")

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create transcript directory")
    }

    private fun cleanLabel(value: String, limit: Int): String =
        value.map { if (it.isISOControl() || it == '\t' || it == '\n') ' ' else it }.joinToString("").trim().take(limit)

    private fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    private fun render(session: TranscriptSession, status: String): String = buildString {
        append("SubtitleLite 字幕会话记录（UTF-8）\n")
        append("记录状态: ").append(status).append('\n')
        append("会话编号: ").append(session.key).append("（session ").append(session.sessionId).append("）\n")
        append("开始时间(UTC): ").append(iso(session.startedAtMs)).append('\n')
        session.endedAtMs?.let { append("结束时间(UTC): ").append(iso(it)).append('\n') }
        append("翻译方式: ").append(cleanLabel(session.modeLabel, 32)).append('\n')
        append("语言方向: ").append(cleanLabel(session.directionLabel, 64)).append('\n')
        append("保留范围: 截至记录时本次会话内存中保留的字幕（最多 200 段）\n")
        append("----\n")
        if (session.entries.isEmpty()) append("（无字幕）\n")
        for (entry in session.entries) {
            append('[').append(entry.seq).append("] 原文\n").append(entry.original).append('\n')
            val translation = entry.translation
            when (entry.translationState) {
                TranslationState.COMPLETE -> append("译文\n").append(translation ?: "（无译文）").append('\n')
                TranslationState.TRANSLATING -> if (translation != null) {
                    append("译文（预览，未完成）\n").append(translation).append('\n')
                } else append("译文: 未完成（翻译中）\n")
                TranslationState.WAITING -> append("译文: 未完成（等待译文）\n")
                TranslationState.CANCELLED -> append("译文: 未完成（已取消）\n")
                TranslationState.MISSING -> append("译文: 缺译（未安装翻译模型）\n")
                TranslationState.UNAVAILABLE -> append("译文: 失败（").append(reason(entry.failureReason)).append("）\n")
                TranslationState.ORIGINAL_ONLY -> append("译文: 仅原文（本段未启用翻译）\n")
            }
            append("----\n")
        }
    }

    private fun reason(code: String?): String = when (code) {
        "queue_overflow" -> "翻译排队已满"
        "incomplete_steps" -> "译文生成步数耗尽"
        "incomplete_timeout" -> "译文生成超时"
        "incomplete_input" -> "长段超出翻译输入预算"
        "incomplete_decode" -> "译文解码失败"
        "engine_stopped" -> "识别引擎已停止"
        else -> "翻译不完整或不可用"
    }

    private fun atomicWrite(target: File, text: String) {
        ensureDirectory()
        val temporary = File(directory, target.name + ".tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            try { if (temporary.exists()) Files.deleteIfExists(temporary.toPath()) } catch (_: IOException) { }
        }
    }

    /** 活动会话检查点；无字幕时绝不创建（空会话不保存）。同一 key 覆盖只保留最新快照。 */
    @Synchronized
    fun checkpoint(session: TranscriptSession): File? {
        if (!KEY.matches(session.key) || session.entries.isEmpty()) return null
        val target = activeFile(session.key)
        atomicWrite(target, render(session.copy(endedAtMs = null), "进行中（尚未正常关闭；异常退出后可由本机恢复）"))
        return target
    }

    /**
     * 正常关闭结算：无字幕会话只清理活动文件、不占五份名额；同一 key 重复调用返回既有完成文件，
     * 不重复写、不重复淘汰。写完新文件后才按最新 key 淘汰最旧完成记录。
     */
    @Synchronized
    fun complete(session: TranscriptSession): File? {
        if (!KEY.matches(session.key)) return null
        val target = completedFile(session.key)
        val active = activeFile(session.key)
        if (session.entries.isEmpty()) {
            try { Files.deleteIfExists(active.toPath()) } catch (_: IOException) { }
            return null
        }
        if (target.isFile) {
            try { Files.deleteIfExists(active.toPath()) } catch (_: IOException) { }
            return target
        }
        ensureDirectory()
        val ended = session.copy(endedAtMs = session.endedAtMs ?: clock())
        atomicWrite(target, render(ended, "正常关闭"))
        try { Files.deleteIfExists(active.toPath()) } catch (_: IOException) { }
        prune()
        return target
    }

    /** 启动恢复：把遗留活动检查点转正为“异常结束”完成记录；已完成的同 key 直接丢弃残留。 */
    @Synchronized
    fun recover(): Int {
        if (!directory.isDirectory) return 0
        for (file in directory.listFiles().orEmpty()) {
            if (file.isFile && file.name.endsWith(".tmp")) {
                try { file.delete() } catch (_: SecurityException) { }
            }
        }
        var recovered = 0
        val activeFiles = directory.listFiles().orEmpty()
            .filter { it.isFile && ACTIVE.matches(it.name) }
            .sortedBy { it.name }
        for (active in activeFiles) {
            val key = active.name.removePrefix("active-").removeSuffix(".txt")
            if (!KEY.matches(key)) continue
            val target = completedFile(key)
            if (target.isFile) {
                try { active.delete() } catch (_: SecurityException) { }
                continue
            }
            val text = try { String(active.readBytes(), Charsets.UTF_8) } catch (_: IOException) { "" }
            val body = text.substringAfter("\n----\n", "")
            if (text.isBlank() || body.isBlank()) {
                try { active.delete() } catch (_: SecurityException) { }
                continue
            }
            val marked = text.replaceFirst(
                Regex("(?m)^记录状态:.*$"),
                "记录状态: 异常结束（上次未正常关闭，启动时恢复；最后字幕或译文可能缺失）"
            )
            try {
                atomicWrite(target, marked)
                try { active.delete() } catch (_: SecurityException) { }
                recovered++
            } catch (_: IOException) {
                // 保留活动文件，下次启动再试；不破坏已有记录。
            }
        }
        prune()
        return recovered
    }

    @Synchronized
    fun list(): List<TranscriptRecord> {
        if (!directory.isDirectory) return emptyList()
        return directory.listFiles().orEmpty()
            .filter { it.isFile && COMPLETED.matches(it.name) }
            .sortedByDescending { it.name }
            .map { TranscriptRecord(it, it.name.removePrefix("session-").removeSuffix(".txt"), it.length(), it.lastModified()) }
    }

    @Synchronized
    fun read(file: File): String {
        if (file.parentFile?.canonicalFile != directory.canonicalFile || !file.isFile || !COMPLETED.matches(file.name)) return ""
        return try { String(file.readBytes(), Charsets.UTF_8) } catch (_: IOException) { "" } catch (_: SecurityException) { "" }
    }

    @Synchronized
    fun readRecord(record: TranscriptRecord): String = read(record.file)

    @Synchronized
    fun delete(file: File): Boolean {
        if (file.parentFile?.canonicalFile != directory.canonicalFile) return false
        if (!COMPLETED.matches(file.name) && !ACTIVE.matches(file.name)) return false
        return try { file.delete() } catch (_: SecurityException) { false }
    }

    /** 只删除本存储自己的会话/活动/暂存文件；与运行日志目录无关。 */
    @Synchronized
    fun deleteAll(): Int {
        if (!directory.isDirectory) return 0
        var deleted = 0
        for (file in directory.listFiles().orEmpty()) {
            if (file.isFile && (COMPLETED.matches(file.name) || ACTIVE.matches(file.name) ||
                    file.name.endsWith(".tmp"))) {
                try { if (file.delete()) deleted++ } catch (_: SecurityException) { }
            }
        }
        return deleted
    }

    /** 仅保留按 key（时间戳前缀）最新的 maxCompleted 个完成文件。 */
    private fun prune() {
        val files = directory.listFiles().orEmpty()
            .filter { it.isFile && COMPLETED.matches(it.name) }
            .sortedByDescending { it.name }
        for (old in files.drop(maxCompleted)) {
            try { old.delete() } catch (_: SecurityException) { }
        }
    }
}
