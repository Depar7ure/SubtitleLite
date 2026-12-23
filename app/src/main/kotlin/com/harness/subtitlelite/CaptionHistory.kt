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

/** 每段只保留阅读所需的不可变数据；不保存翻译提供方、原文输入、日志或任何持久化引用。 */
internal data class CaptionEntry(
    val seq: Long,
    val original: String,
    val translation: String?,
    val translationState: TranslationState,
    val revision: Long,
    val updatedAt: Long,
    val utteranceId: Long = 0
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
    val liveDraft: CaptionDraft? = null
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
internal class CaptionHistory(translationEnabled: Boolean) {
    companion object {
        const val CAPACITY = 200
        private val nextSessionId = AtomicLong(1)
    }

    val sessionId: Long = nextSessionId.getAndIncrement()
    private var translationEnabled = translationEnabled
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
                        updatedAt = entry.updatedAt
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
            if (utterancesToSeq.containsKey(utteranceId)) return false
            val current = draft
            if (current != null && current.utteranceId == utteranceId) {
                if (revision < current.revision) return false
                if (revision == current.revision && text == current.source) return false
                // 新词追加时上一前缀译文仍可显示，等整句新前缀结果到达再原位替换；
                // 只有已译前缀被改词/删除时才清空，避免旧译文挂到不同原文上。
                val prefixGrew = current.translation != null && text.startsWith(current.source)
                draft = current.copy(
                    source = text, revision = revision,
                    translation = if (revision == current.revision || prefixGrew) current.translation else null,
                    updatedAt = now
                )
            } else {
                draft = CaptionDraft(utteranceId, revision, text, null, 0, 0, 0, 0, now)
            }
        } else {
            if (text == partial) return false
            draft = null
        }
        partial = text
        partialRevision++
        publishLive()
        return true
    }

    @Synchronized
    fun onFinal(seq: Long, original: String, now: Long, utteranceId: Long = 0, revision: Long = 0): Boolean {
        if (closed || engineStopped || seq <= lastFinalSeq || original.isBlank()) return false
        entries[lastFinalSeq]?.let { previous ->
            if (previous.translationState == TranslationState.WAITING ||
                previous.translationState == TranslationState.TRANSLATING
            ) {
                entries[lastFinalSeq] = previous.copy(
                    translation = null,
                    translationState = TranslationState.CANCELLED,
                    revision = previous.revision + 1,
                    updatedAt = now
                )
            }
        }
        if (partial.isNotEmpty()) {
            partial = ""
            partialRevision++
        }
        val owned = if (utteranceId > 0) {
            draft?.takeIf { it.utteranceId == utteranceId }
                ?: CaptionDraft(utteranceId, revision, original, null, 0, 0, 0, 0, now, seq)
        } else null
        if (utteranceId > 0) utterancesToSeq[utteranceId] = seq
        val initial = if (translationEnabled) TranslationState.WAITING else TranslationState.ORIGINAL_ONLY
        val preview = owned?.translation?.takeIf {
            translationEnabled && (revision == 0L || revision == owned.revision)
        }
        entries[seq] = CaptionEntry(
            seq, original, preview,
            if (preview != null) TranslationState.TRANSLATING else initial,
            0, now, utteranceId
        )
        draft = owned?.copy(
            source = original, seq = seq, updatedAt = now, translation = preview,
            revision = if (revision > owned.revision) revision else owned.revision
        )
        lastFinalSeq = seq
        finalCount++
        while (entries.size > CAPACITY) {
            val oldest = entries.entries.iterator().next()
            entries.remove(oldest.key)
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
            updatedAt = now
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
        if (entry.translationState == TranslationState.TRANSLATING && entry.translation == text) return false
        entries[seq] = entry.copy(
            translation = text,
            translationState = TranslationState.TRANSLATING,
            revision = entry.revision + 1,
            updatedAt = now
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
            entries[seq] = entry.copy(
                translation = next.translation,
                translationState = TranslationState.TRANSLATING,
                revision = entry.revision + 1,
                updatedAt = now
            )
        }
        draft = next
        lastDraftAccepted = true
        if (seq != null) touchHistory() else publishLive()
        return true
    }

    @Synchronized
    fun onTranslationStatus(seq: Long, code: String, now: Long): Boolean {
        if (closed || engineStopped) return false
        val entry = entries[seq] ?: return false
        if (entry.translationState == TranslationState.COMPLETE) return false
        val terminal = when (code) {
            "missing" -> TranslationState.MISSING
            "unavailable" -> TranslationState.UNAVAILABLE
            "off", "disabled" -> TranslationState.ORIGINAL_ONLY
            else -> null
        }
        if (terminal != null) {
            if (!translationEnabled && terminal != TranslationState.ORIGINAL_ONLY) return false
            if (entry.translationState == terminal && entry.translation == null) return false
            if (entry.translationState == TranslationState.CANCELLED) return false
            entries[seq] = entry.copy(
                translation = null,
                translationState = terminal,
                revision = entry.revision + 1,
                updatedAt = now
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
        entries[seq] = entry.copy(
            translation = null,
            translationState = TranslationState.TRANSLATING,
            revision = entry.revision + 1,
            updatedAt = now
        )
        touchHistory()
        return true
    }

    @Synchronized
    fun onTranslationDone(seq: Long, text: String, now: Long): Boolean {
        if (closed || engineStopped || !translationEnabled || text.isBlank()) return false
        val entry = entries[seq] ?: return false
        if (entry.translationState == TranslationState.COMPLETE) return false
        entries[seq] = entry.copy(
            translation = text,
            translationState = TranslationState.COMPLETE,
            revision = entry.revision + 1,
            updatedAt = now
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
                    updatedAt = now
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
        liveDraft = draft
    )
}
