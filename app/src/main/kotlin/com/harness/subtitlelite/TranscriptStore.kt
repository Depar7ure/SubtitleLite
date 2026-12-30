package com.harness.subtitlelite

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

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
 * 幂等恢复一次并标“异常结束”。同一目录的所有 store 实例共享锁，记录页清除完成记录不会碰到活动检查点。
 */
internal class TranscriptStore(
    val directory: File,
    val maxCompleted: Int = 5,
    private val clock: () -> Long = System::currentTimeMillis
) {
    init {
        require(maxCompleted >= 1) { "maxCompleted must be positive" }
    }

    // CaptureService 每次创建新实例；锁必须按目录共享，不能只锁单个对象。
    private val lock: Any = lockFor(directory)

    companion object {
        private val KEY = Regex("[0-9]{13}-[0-9]{1,19}")
        private val COMPLETED = Regex("session-[0-9]{13}-[0-9]{1,19}\\.txt")
        private val ACTIVE = Regex("active-[0-9]{13}-[0-9]{1,19}\\.txt")
        // 暂存只由本存储的 session-/active- 原子写产生；启动恢复可清理遗留的坏名暂存（如旧版测试样本），
        // 但用户清除“已保存”时绝不删除任何 .tmp，以免撞上正在保存的活动检查点。
        private val TEMP = Regex("(?:active|session)-.+\\.txt\\.tmp")
        private val LOCKS = ConcurrentHashMap<String, Any>()

        fun token(nowMs: Long, sessionId: Long): String =
            String.format(Locale.ROOT, "%013d-%d", nowMs.coerceAtLeast(0), sessionId.coerceAtLeast(1))

        internal fun lockFor(directory: File): Any {
            val key = try {
                directory.canonicalPath
            } catch (_: IOException) {
                directory.absoluteFile.normalize().path
            } catch (_: SecurityException) {
                directory.absoluteFile.normalize().path
            }
            val existing = LOCKS[key]
            if (existing != null) return existing
            val created = Any()
            return LOCKS.putIfAbsent(key, created) ?: created
        }
    }

    private fun completedFile(key: String) = File(directory, "session-$key.txt")
    private fun activeFile(key: String) = File(directory, "active-$key.txt")

    private fun safeFiles(): List<File> = try {
        if (directory.isDirectory) directory.listFiles().orEmpty().toList() else emptyList()
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create transcript directory")
        if (!directory.isDirectory) throw IOException("transcript path is not a directory")
    }

    private fun isOwned(file: File): Boolean = try {
        file.parentFile?.canonicalFile == directory.canonicalFile
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun isOwnedCompleted(file: File): Boolean =
        isOwned(file) && COMPLETED.matches(file.name) && file.isFile

    private fun deleteOwned(file: File): Boolean = try {
        if (isOwned(file) && file.isFile) file.delete() else false
    } catch (_: SecurityException) {
        false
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
            try {
                if (temporary.exists()) Files.deleteIfExists(temporary.toPath())
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            }
        }
    }

    /** 活动会话检查点；无字幕时绝不创建（空会话不保存）。同一 key 覆盖只保留最新快照。 */
    fun checkpoint(session: TranscriptSession): File? = synchronized(lock) {
        if (!KEY.matches(session.key) || session.entries.isEmpty()) return@synchronized null
        val target = activeFile(session.key)
        atomicWrite(target, render(session.copy(endedAtMs = null), "进行中（尚未正常关闭；异常退出后可由本机恢复）"))
        target
    }

    /**
     * 正常关闭结算：无字幕会话只清理活动文件、不占五份名额；同一 key 重复调用返回既有完成文件，
     * 不重复写、不重复淘汰。写完新文件后才按最新 key 淘汰最旧完成记录。
     */
    fun complete(session: TranscriptSession): File? = synchronized(lock) {
        if (!KEY.matches(session.key)) return@synchronized null
        val target = completedFile(session.key)
        val active = activeFile(session.key)
        if (session.entries.isEmpty()) {
            try { Files.deleteIfExists(active.toPath()) } catch (_: IOException) { } catch (_: SecurityException) { }
            return@synchronized null
        }
        if (target.isFile) {
            try { Files.deleteIfExists(active.toPath()) } catch (_: IOException) { } catch (_: SecurityException) { }
            return@synchronized target
        }
        ensureDirectory()
        val ended = session.copy(endedAtMs = session.endedAtMs ?: clock())
        atomicWrite(target, render(ended, "正常关闭"))
        try { Files.deleteIfExists(active.toPath()) } catch (_: IOException) { } catch (_: SecurityException) { }
        prune()
        target
    }

    /** 仅内部生成、成功写完的记录可被标为异常结束；不完整或损坏的检查点原样保留。 */
    private fun looksLikeGeneratedRecord(text: String): Boolean {
        if (!text.startsWith("SubtitleLite 字幕会话记录（UTF-8）\n")) return false
        val delimiter = text.indexOf("\n----\n")
        if (delimiter <= 0) return false
        val header = text.substring(0, delimiter)
        if (!Regex("(?m)^记录状态:.*$").containsMatchIn(header)) return false
        return text.substring(delimiter + 6).isNotBlank()
    }

    /**
     * 启动恢复：把遗留活动检查点转正为“异常结束”完成记录；已完成的同 key 直接丢弃残留。
     * 只读有界前缀；超大、不可读或结构异常的检查点保持原位，不覆盖完成记录、不抛出。
     */
    fun recover(): Int = synchronized(lock) {
        if (!directory.isDirectory) return@synchronized 0
        val snapshot = safeFiles()
        for (file in snapshot) {
            if (file.isFile && TEMP.matches(file.name)) deleteOwned(file)
        }
        var recovered = 0
        val activeFiles = snapshot
            .filter { it.isFile && ACTIVE.matches(it.name) }
            .sortedBy { it.name }
        for (active in activeFiles) {
            val key = active.name.removePrefix("active-").removeSuffix(".txt")
            if (!KEY.matches(key)) continue
            val target = completedFile(key)
            if (target.isFile) {
                deleteOwned(active)
                continue
            }
            val preview = RecordContent.readPreview(active, RecordContent.MAX_RECOVERY_BYTES)
            if (preview.truncated || preview.state == RecordTextState.UNREADABLE ||
                preview.state == RecordTextState.MISSING || preview.state == RecordTextState.INVALID) {
                continue
            }
            val text = preview.text
            if (text.isBlank()) {
                deleteOwned(active)
                continue
            }
            if (!looksLikeGeneratedRecord(text)) continue
            val marked = text.replaceFirst(
                Regex("(?m)^记录状态:.*$"),
                "记录状态: 异常结束（上次未正常关闭，启动时恢复；最后字幕或译文可能缺失）"
            )
            try {
                atomicWrite(target, marked)
                deleteOwned(active)
                recovered++
            } catch (_: IOException) {
                // 保留活动文件，下次启动再试；不破坏已有记录。
            } catch (_: SecurityException) {
                // 同上，恢复失败不会让记录页初始化崩溃。
            }
        }
        prune()
        recovered
    }

    fun list(): List<TranscriptRecord> = synchronized(lock) {
        safeFiles()
            .filter { it.isFile && COMPLETED.matches(it.name) }
            .sortedByDescending { it.name }
            .map { TranscriptRecord(it, it.name.removePrefix("session-").removeSuffix(".txt"), it.length(), it.lastModified()) }
    }

    private fun readAuthorized(file: File, maxBytes: Int = RecordContent.DEFAULT_PREVIEW_BYTES): RecordText =
        if (!isOwnedCompleted(file)) RecordText(RecordTextState.MISSING, "", false, 0)
        else RecordContent.readPreview(file, maxBytes)

    /** 兼容旧调用：返回有界、安全的展示文本；新的记录页使用 preview 区分空、缺失、异常。 */
    fun read(file: File): String = synchronized(lock) {
        val preview = readAuthorized(file)
        when (preview.state) {
            RecordTextState.OK -> if (preview.truncated) {
                preview.text + "\n…（内容较长，仅显示开头；可导出完整有效文本）"
            } else preview.text
            RecordTextState.INVALID -> "（内容异常，不是可展示的 UTF-8 文本）"
            else -> ""
        }
    }

    fun readRecord(record: TranscriptRecord): String = synchronized(lock) { read(record.file) }

    /** 记录页预览：至多读取固定字节，非法内容降级为状态而不抛异常。 */
    fun preview(record: TranscriptRecord,
                maxBytes: Int = RecordContent.DEFAULT_PREVIEW_BYTES): RecordText = synchronized(lock) {
        readAuthorized(record.file, maxBytes)
    }

    /** 为已保存的有效会话建立独立导出快照；活动检查点、其它会话和运行日志绝不会被并入。 */
    fun snapshot(record: TranscriptRecord, destination: File,
                 maxBytes: Long = RecordContent.MAX_TRANSCRIPT_EXPORT_BYTES): SnapshotOutcome = synchronized(lock) {
        if (!isOwnedCompleted(record.file)) SnapshotOutcome.MISSING
        else RecordContent.snapshotUtf8File(record.file, destination, maxBytes)
    }

    fun delete(file: File): Boolean = synchronized(lock) {
        if (!isOwned(file)) return@synchronized false
        if (!COMPLETED.matches(file.name) && !ACTIVE.matches(file.name)) return@synchronized false
        try { file.delete() } catch (_: SecurityException) { false }
    }

    /**
     * 用户清除“已保存”会话：只删除完成文件，不触碰活动检查点、检查点暂存文件或运行日志。
     * 文件名固定且互不重叠，因此并发进行的活动检查点保存不会因此丢失。
     */
    fun deleteSaved(): Int = synchronized(lock) {
        var deleted = 0
        for (file in safeFiles()) {
            if (file.isFile && COMPLETED.matches(file.name) && deleteOwned(file)) deleted++
        }
        deleted
    }

    /** 兼容旧名称；语义与 deleteSaved 相同，永不删除活动会话检查点及其暂存文件。 */
    fun deleteAll(): Int = deleteSaved()

    /** 仅保留按 key（时间戳前缀）最新的 maxCompleted 个完成文件。 */
    private fun prune() {
        val files = safeFiles()
            .filter { it.isFile && COMPLETED.matches(it.name) }
            .sortedByDescending { it.name }
        for (old in files.drop(maxCompleted)) deleteOwned(old)
    }
}
