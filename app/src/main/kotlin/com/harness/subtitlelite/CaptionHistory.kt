package com.harness.subtitlelite

import java.util.concurrent.atomic.AtomicLong

internal enum class TranslationState {
    ORIGINAL_ONLY,
    WAITING,
    TRANSLATING,
    COMPLETE,
    CANCELLED,
    MISSING,
    UNAVAILABLE
}

/** 译文预览来源：V 是可修订草稿，T 是正式翻译流的累计预览；D 完成态不再是预览。 */
internal enum class PreviewOrigin { NONE, DRAFT, FINAL }

/** 每段只保留阅读所需的不可变数据；不保存翻译提供方、原文输入、日志或任何持久化引用。 */
internal data class CaptionEntry(
    val seq: Long,
    val original: String,
    val translation: String?,
    val translationState: TranslationState,
    val revision: Long,
    val updatedAt: Long,
    val utteranceId: Long = 0,
    /** 原文版本：只在 F 建段与 R 改写原文时增加，不等同于显示修订号或翻译尝试号。 */
    val sourceRevision: Long = 1,
    /** 当前 translation 的来源；TRANSLATING 时必须靠它区分 T 与 V，不能只看状态。 */
    val previewOrigin: PreviewOrigin = PreviewOrigin.NONE,
    /** 正式翻译流 T 的最近累计内容；与草稿 V 分开保存，保证 D > T > V > 等待。 */
    val finalPreview: String? = null,
    /** 显式失败原因码（排队溢出、步数/时间/输入/解码等），只用于提示，不是译文正文。 */
    val failureReason: String? = null
)

/** 临时原文与可修订预译；seq 非空表示已由真实 F 接管，仍在正式译文完成前原位预览。 */
internal data class CaptionDraft(
    val utteranceId: Long,
    val revision: Long,
    val source: String,
    val translation: String?,
    val spanId: Long,
    val requestId: Long,
    val startByte: Int,
    val endByte: Int,
    val updatedAt: Long,
    val seq: Long? = null
)

/** 实时视图一次读取这一份不可变快照，partial、定稿和它的译文不会来自不同的写入时刻。 */
internal data class CaptionLiveSnapshot(
    val sessionId: Long,
    val partial: String,
    val partialRevision: Long,
    val finalEntry: CaptionEntry?,
    val finalCount: Long,
    val historyVersion: Long,
    val size: Int,
    val oldestSeq: Long?,
    val newestSeq: Long?,
    val evictedCount: Int,
    val lastEvictedSeq: Long?,
    val overflowDropped: Long,
    val overflowFirstSeq: Long?,
    val overflowLastSeq: Long?,
    val engineStopped: Boolean,
    val closed: Boolean,
    val liveDraft: CaptionDraft? = null,
    /** 当前会话实际是否启用翻译；纯原文模式为 false，供首页与悬浮窗决定是否占用译文区。 */
    val translationEnabled: Boolean = true,
    /** 会话级“显示译文”热切换。false 只隐藏译文，不取消翻译、不改授权/路由、不清已完成译文。 */
    val showTranslation: Boolean = true
)

/** 回看列表只在段落内容、译文终态或译文状态可见变化时换代；流式 T 不改这个版本。 */
internal data class CaptionListView(
    val sessionId: Long,
    val version: Long,
    val entries: List<CaptionEntry>,
    val oldestSeq: Long?,
    val newestSeq: Long?,
    val evictedCount: Int,
    val lastEvictedSeq: Long?,
    val engineStopped: Boolean,
    val closed: Boolean
)

internal data class CaptionHistoryRead(
    val live: CaptionLiveSnapshot,
    val view: CaptionListView
)

/**
 * 单个识别会话持有的有界字幕历史。P 只改实时临时行，F 才能建段；
 * 所有方法都对关闭后的迟到事件免疫，停止后不会复活旧记录。
 */
internal class CaptionHistory(translationEnabled: Boolean, showTranslation: Boolean = true) {
    companion object {
        const val CAPACITY = 200
        private val nextSessionId = AtomicLong(1)
    }

    val sessionId: Long = nextSessionId.getAndIncrement()
    private var translationEnabled = translationEnabled
    private var showTranslation = showTranslation
    private var closed = false
    private var engineStopped = false
    private val entries = LinkedHashMap<Long, CaptionEntry>()
    private var lastFinalSeq = 0L
    private var finalCount = 0L
    private var version = 0L
    private var partial = ""
    private var partialRevision = 0L
    private var evictedCount = 0
    private var lastEvictedSeq: Long? = null
    private var overflowDropped = 0L
    private var overflowFirstSeq: Long? = null
    private var overflowLastSeq: Long? = null
    private var draft: CaptionDraft? = null
    private val utterancesToSeq = LinkedHashMap<Long, Long>()
    /** 识别段号单调水位：迟到的旧 P/F/R 或淘汰后的旧 utterance 不能复活。 */
    private var maxUtteranceId = 0L
    private var evictedUtteranceFloor = 0L

    /** 最近一次 onRefined 是否实际改了显示原文；只供采集线程读取效果。 */
    var lastRefineChanged: Boolean = false
        private set

    /** 最近一次草稿译文是否真正更新了实时视图。 */
    var lastDraftAccepted: Boolean = false
        private set

    @Volatile
    private var liveSnapshot: CaptionLiveSnapshot = buildLive()

    @Volatile
    private var listView: CaptionListView = buildView()

    fun snapshot(): CaptionLiveSnapshot = liveSnapshot

    fun view(): CaptionListView = listView

    @Synchronized
    fun read(): CaptionHistoryRead = CaptionHistoryRead(liveSnapshot, listView)

    @Synchronized
    fun setTranslationEnabled(enabled: Boolean) {
        if (closed || engineStopped || translationEnabled == enabled) return
        translationEnabled = enabled
        if (!enabled) {
            if (draft?.translation != null) {
                draft = draft?.copy(translation = null)
            }
            var changed = false
            for ((seq, entry) in entries.toList()) {
                if (entry.translationState == TranslationState.WAITING ||
                    entry.translationState == TranslationState.TRANSLATING
                ) {
                    entries[seq] = entry.copy(
                        translation = null,
                        translationState = TranslationState.ORIGINAL_ONLY,
                        revision = entry.revision + 1,
                        updatedAt = entry.updatedAt,
                        previewOrigin = PreviewOrigin.NONE,
                        finalPreview = null,
                        failureReason = null
                    )
                    changed = true
                }
            }
            if (changed) touchHistory() else publishLiveAndView()
        } else publishLiveAndView()
    }

    @Synchronized
    fun onPartial(text: String, now: Long, utteranceId: Long = 0, revision: Long = 0): Boolean {
        if (closed || engineStopped || text.isBlank()) return false
        if (utteranceId > 0) {
            if (utteranceId < maxUtteranceId || utteranceId <= evictedUtteranceFloor) return false
            if (utterancesToSeq.containsKey(utteranceId)) return false
            val current = draft
            if (current != null && current.utteranceId == utteranceId) {
                if (revision < current.revision) return false
                if (revision == current.revision && text == current.source) return false
                // 追加未译尾词或改写尚未覆盖的尾词时，只要旧 V 实际覆盖的原始 UTF-8 区间
                // 仍与新原文一致就可保留；不再用整个 oldSource.startsWith 粗略判断。
                val coveredSame = current.translation != null && current.startByte >= 0 &&
                    current.endByte >= current.startByte &&
                    utf8RangeEquals(current.source, text, current.startByte, current.endByte)
                draft = current.copy(
                    source = text, revision = revision,
                    translation = if (coveredSame) current.translation else null,
                    updatedAt = now
                )
            } else {
                draft = CaptionDraft(utteranceId, revision, text, null, 0, 0, 0, 0, now)
            }
            if (utteranceId > maxUtteranceId) maxUtteranceId = utteranceId
        } else {
            if (text == partial) return false
            draft = null
        }
        partial = text
        partialRevision++
        publishLive()
        return true
    }

    /**
     * 运行时只切换展示：不停止翻译、不取消云端传输、不清任何译文/草稿，也不增加历史版本。
     * 返回 false 表示会话已关闭或状态未变。
     */
    @Synchronized
    fun setShowTranslation(enabled: Boolean): Boolean {
        if (closed || showTranslation == enabled) return false
        showTranslation = enabled
        publishLiveAndView()
        return true
    }

    /** 仅供会话 TXT 快照读取：包含最新 T/V 预览，但不暴露可变集合。 */
    @Synchronized
    fun transcriptEntries(): List<CaptionEntry> = entries.values.toList()

    @Synchronized
    fun onFinal(seq: Long, original: String, now: Long, utteranceId: Long = 0, revision: Long = 0): Boolean {
        if (closed || engineStopped || seq <= lastFinalSeq || original.isBlank()) return false
        if (utteranceId > 0 && (utteranceId < maxUtteranceId || utteranceId <= evictedUtteranceFloor)) return false
        if (partial.isNotEmpty()) {
            partial = ""
            partialRevision++
        }
        val owned = if (utteranceId > 0) {
            draft?.takeIf { it.utteranceId == utteranceId }
                ?: CaptionDraft(utteranceId, revision, original, null, 0, 0, 0, 0, now, seq)
        } else null
        if (utteranceId > 0) {
            utterancesToSeq[utteranceId] = seq
            if (utteranceId > maxUtteranceId) maxUtteranceId = utteranceId
        }
        val initial = if (translationEnabled) TranslationState.WAITING else TranslationState.ORIGINAL_ONLY
        val preview = owned?.takeIf { translationEnabled && it.source == original && it.revision == revision }
            ?.translation
        entries[seq] = CaptionEntry(
            seq, original, preview,
            if (preview != null) TranslationState.TRANSLATING else initial,
            0, now, utteranceId,
            sourceRevision = 1,
            previewOrigin = if (preview != null) PreviewOrigin.DRAFT else PreviewOrigin.NONE,
            finalPreview = null,
            failureReason = null
        )
        draft = owned?.copy(
            source = original, seq = seq, updatedAt = now, translation = preview,
            revision = maxOf(revision, owned.revision),
            spanId = if (preview != null) owned.spanId else 0,
            requestId = if (preview != null) owned.requestId else 0,
            startByte = if (preview != null) owned.startByte else 0,
            endByte = if (preview != null) owned.endByte else 0
        )
        lastFinalSeq = seq
        finalCount++
        while (entries.size > CAPACITY) {
            val oldest = entries.entries.iterator().next()
            entries.remove(oldest.key)
            if (oldest.value.utteranceId > 0) {
                utterancesToSeq.remove(oldest.value.utteranceId)
                evictedUtteranceFloor = maxOf(evictedUtteranceFloor, oldest.value.utteranceId)
            }
            evictedCount++
            lastEvictedSeq = oldest.key
        }
        touchHistory()
        return true
    }

    @Synchronized
    fun onRefined(seq: Long, original: String, now: Long): Boolean {
        lastRefineChanged = false
        if (closed || engineStopped) return false
        val entry = entries[seq] ?: return false
        if (entry.translationState == TranslationState.COMPLETE) return false
        if (entry.original == original || original.isBlank()) return false
        if (draft?.seq == seq) draft = null
        val state = when (entry.translationState) {
            TranslationState.WAITING, TranslationState.TRANSLATING ->
                if (translationEnabled) TranslationState.WAITING else TranslationState.ORIGINAL_ONLY
            TranslationState.ORIGINAL_ONLY -> TranslationState.ORIGINAL_ONLY
            else -> entry.translationState
        }
        entries[seq] = entry.copy(
            original = original,
            translation = null,
            translationState = state,
            revision = entry.revision + 1,
            updatedAt = now,
            sourceRevision = entry.sourceRevision + 1,
            previewOrigin = PreviewOrigin.NONE,
            finalPreview = null,
            failureReason = null
        )
        lastRefineChanged = true
        touchHistory()
        return true
    }

    @Synchronized
    fun onTranslationPreview(seq: Long, text: String, now: Long): Boolean {
        if (closed || engineStopped || !translationEnabled || text.isBlank()) return false
        val entry = entries[seq] ?: return false
        if (entry.translationState != TranslationState.WAITING &&
            entry.translationState != TranslationState.TRANSLATING
        ) return false
        // 相同文本若来自草稿 V，仍必须记录正式流 T 来源，才能锁住优先级不让慢 V 回滚。
        if (entry.translationState == TranslationState.TRANSLATING &&
            entry.previewOrigin == PreviewOrigin.FINAL && entry.finalPreview == text) return false
        entries[seq] = entry.copy(
            translation = text,
            translationState = TranslationState.TRANSLATING,
            revision = entry.revision + 1,
            updatedAt = now,
            previewOrigin = PreviewOrigin.FINAL,
            finalPreview = text,
            failureReason = null
        )
        // 流式预览只更新实时视图，不重建或更换回看列表版本。
        publishLive()
        return true
    }

    /**
     * V 只更新与当前草稿同段、同源版本且字节范围有效的内存快照。
     * 不创建 CaptionEntry、不增加未读、不改变 200 条历史或其版本；D 移除草稿后迟到的 V 被忽略。
     */
    @Synchronized
    fun onDraftTranslation(
        utteranceId: Long, spanId: Long, revision: Long, requestId: Long,
        startByte: Int, endByte: Int, text: String, now: Long
    ): Boolean {
        lastDraftAccepted = false
        if (closed || engineStopped || !translationEnabled || text.isBlank()) return false
        val current = draft ?: return false
        if (current.utteranceId != utteranceId || current.revision != revision) return false
        if (spanId <= 0 || spanId < current.spanId || requestId < current.requestId) return false
        val bytes = current.source.toByteArray(Charsets.UTF_8).size
        if (startByte < 0 || endByte < startByte || endByte > bytes) return false
        val translation = CaptionText.clamp(text)
        if (translation.isBlank()) return false
        if (spanId == current.spanId && requestId == current.requestId &&
            translation == current.translation) return false
        val next = current.copy(
            spanId = spanId, requestId = requestId, startByte = startByte, endByte = endByte,
            translation = translation, updatedAt = now
        )
        val seq = current.seq
        if (seq != null) {
            val entry = entries[seq] ?: return false
            if (entry.translationState != TranslationState.WAITING &&
                entry.translationState != TranslationState.TRANSLATING
            ) return false
            // 正式翻译流 T 已到达时，迟到/较慢的草稿 V 不得覆盖它；D 更受保护。
            if (entry.finalPreview != null || entry.previewOrigin == PreviewOrigin.FINAL) {
                lastDraftAccepted = false
                return false
            }
            entries[seq] = entry.copy(
                translation = next.translation,
                translationState = TranslationState.TRANSLATING,
                revision = entry.revision + 1,
                updatedAt = now,
                previewOrigin = PreviewOrigin.DRAFT,
                failureReason = null
            )
            draft = next
            lastDraftAccepted = true
            touchHistory()
            return true
        }
        draft = next
        partialRevision++
        lastDraftAccepted = true
        publishLive()
        return true
    }

    @Synchronized
    fun onTranslationStatus(seq: Long, code: String, now: Long): Boolean {
        if (closed || engineStopped) return false
        val entry = entries[seq] ?: return false
        if (entry.translationState == TranslationState.COMPLETE) return false
        if (entry.translationState == TranslationState.MISSING ||
            entry.translationState == TranslationState.UNAVAILABLE ||
            entry.translationState == TranslationState.CANCELLED ||
            entry.translationState == TranslationState.ORIGINAL_ONLY
        ) return false
        val terminal = when (code) {
            "missing" -> TranslationState.MISSING
            "unavailable" -> TranslationState.UNAVAILABLE
            "off", "disabled" -> TranslationState.ORIGINAL_ONLY
            "queue_overflow", "draft_failed", "incomplete", "incomplete_steps",
            "incomplete_timeout", "incomplete_input", "incomplete_decode" -> TranslationState.UNAVAILABLE
            else -> null
        }
        if (terminal != null) {
            if (!translationEnabled && terminal != TranslationState.ORIGINAL_ONLY) return false
            val reason = if (terminal == TranslationState.UNAVAILABLE) code else null
            if (entry.translationState == terminal && entry.translation == null && entry.failureReason == reason) return false
            entries[seq] = entry.copy(
                translation = null,
                translationState = terminal,
                revision = entry.revision + 1,
                updatedAt = now,
                previewOrigin = PreviewOrigin.NONE,
                finalPreview = null,
                failureReason = reason
            )
            if (draft?.seq == seq) draft = null
            touchHistory()
            return true
        }
        if (code != "loading" && code != "translating") {
            // cache/offline/cloud/fallback 是成功来源，不是正文；只有 D 才能原子完成译文。
            return false
        }
        if (!translationEnabled ||
            (entry.translationState != TranslationState.WAITING &&
                entry.translationState != TranslationState.TRANSLATING)
        ) return false
        if (entry.translationState == TranslationState.TRANSLATING && entry.translation == null) return false
        if (entry.translationState == TranslationState.TRANSLATING &&
            entry.previewOrigin == PreviewOrigin.DRAFT) {
            // 本地重试/回退的进度不丢掉合法草稿 V；仅在已有正式 T 时清失败/切换尝试的 T。
            if (entry.finalPreview != null || entry.previewOrigin == PreviewOrigin.DRAFT) {
                entries[seq] = entry.copy(
                    translationState = TranslationState.TRANSLATING,
                    revision = entry.revision + 1,
                    updatedAt = now,
                    previewOrigin = PreviewOrigin.DRAFT,
                    finalPreview = null,
                    failureReason = null
                )
                touchHistory()
                return true
            }
        }
        val fallback = draft?.takeIf { it.seq == seq && it.translation != null }?.translation
        entries[seq] = entry.copy(
            translation = fallback,
            translationState = TranslationState.TRANSLATING,
            revision = entry.revision + 1,
            updatedAt = now,
            previewOrigin = if (fallback != null) PreviewOrigin.DRAFT else PreviewOrigin.NONE,
            finalPreview = null,
            failureReason = null
        )
        touchHistory()
        return true
    }

    @Synchronized
    fun onTranslationDone(seq: Long, text: String, now: Long): Boolean {
        if (closed || engineStopped || !translationEnabled || text.isBlank()) return false
        val entry = entries[seq] ?: return false
        if (entry.translationState != TranslationState.WAITING &&
            entry.translationState != TranslationState.TRANSLATING
        ) return false
        entries[seq] = entry.copy(
            translation = text,
            translationState = TranslationState.COMPLETE,
            revision = entry.revision + 1,
            updatedAt = now,
            previewOrigin = PreviewOrigin.NONE,
            finalPreview = null,
            failureReason = null
        )
        if (draft?.seq == seq) draft = null
        touchHistory()
        return true
    }

    @Synchronized
    fun onEngineStopped(now: Long) {
        if (closed || engineStopped) return
        engineStopped = true
        var changed = false
        if (partial.isNotEmpty()) {
            partial = ""
            partialRevision++
            changed = true
        }
        draft = null
        for ((seq, entry) in entries.toList()) {
            if (entry.translationState == TranslationState.WAITING ||
                entry.translationState == TranslationState.TRANSLATING
            ) {
                entries[seq] = entry.copy(
                    translation = null,
                    translationState = TranslationState.UNAVAILABLE,
                    revision = entry.revision + 1,
                    updatedAt = now,
                    previewOrigin = PreviewOrigin.NONE,
                    finalPreview = null,
                    failureReason = "engine_stopped"
                )
                changed = true
            }
        }
        if (changed) touchHistory() else publishLiveAndView()
    }

    @Synchronized
    fun onOverflow(dropped: Long, firstSeq: Long?, lastSeq: Long?, now: Long) {
        if (closed || engineStopped || dropped <= overflowDropped) return
        overflowDropped = dropped
        overflowFirstSeq = listOfNotNull(overflowFirstSeq, firstSeq).minOrNull()
        overflowLastSeq = listOfNotNull(overflowLastSeq, lastSeq).maxOrNull()
        publishLive()
    }

    /** 停止、移除任务或权限/投影结束时调用；清空并拒绝随后任何迟到事件。 */
    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        entries.clear()
        draft = null
        utterancesToSeq.clear()
        maxUtteranceId = 0L
        evictedUtteranceFloor = 0L
        partial = ""
        lastFinalSeq = 0L
        finalCount = 0L
        evictedCount = 0
        lastEvictedSeq = null
        overflowDropped = 0L
        overflowFirstSeq = null
        overflowLastSeq = null
        engineStopped = false
        lastDraftAccepted = false
        utterancesToSeq.clear()
        version++
        listView = buildView()
        liveSnapshot = buildLive()
    }

    private fun touchHistory() {
        version++
        listView = buildView()
        liveSnapshot = buildLive()
    }

    private fun publishLiveAndView() {
        listView = buildView()
        liveSnapshot = buildLive()
    }

    private fun publishLive() {
        liveSnapshot = buildLive()
    }

    private fun buildView(): CaptionListView = CaptionListView(
        sessionId = sessionId,
        version = version,
        entries = entries.values.toList(),
        oldestSeq = entries.keys.firstOrNull(),
        newestSeq = entries.keys.lastOrNull(),
        evictedCount = evictedCount,
        lastEvictedSeq = lastEvictedSeq,
        engineStopped = engineStopped,
        closed = closed
    )

    private fun buildLive(): CaptionLiveSnapshot = CaptionLiveSnapshot(
        sessionId = sessionId,
        partial = partial,
        partialRevision = partialRevision,
        finalEntry = entries[lastFinalSeq],
        finalCount = finalCount,
        historyVersion = version,
        size = entries.size,
        oldestSeq = entries.keys.firstOrNull(),
        newestSeq = entries.keys.lastOrNull(),
        evictedCount = evictedCount,
        lastEvictedSeq = lastEvictedSeq,
        overflowDropped = overflowDropped,
        overflowFirstSeq = overflowFirstSeq,
        overflowLastSeq = overflowLastSeq,
        engineStopped = engineStopped,
        closed = closed,
        liveDraft = draft,
        translationEnabled = translationEnabled,
        showTranslation = showTranslation
    )

    /** 按原始字节半开区间比较两个版本的已覆盖片段；边界必须是 UTF-8 char 边界。 */
    private fun utf8RangeEquals(old: String, new: String, startByte: Int, endByte: Int): Boolean {
        if (startByte < 0 || endByte < startByte) return false
        val oldBytes = old.toByteArray(Charsets.UTF_8)
        val newBytes = new.toByteArray(Charsets.UTF_8)
        if (endByte > oldBytes.size || endByte > newBytes.size) return false
        for (i in startByte until endByte) if (oldBytes[i] != newBytes[i]) return false
        return true
    }
}
