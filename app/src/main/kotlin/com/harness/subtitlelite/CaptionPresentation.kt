package com.harness.subtitlelite

/** 译文行的可观察含义；preview 明确只是半截预览，hint 是状态而不是译文正文。 */
internal data class TranslationPresentation(
    val text: String?,
    val preview: Boolean,
    val hint: String?
)

/** 首页与收起悬浮窗共用的不可变绘制行；draft 仅表示该行译文来自可修订草稿 V。 */
internal data class CaptionDisplayLine(
    val key: String,
    val original: String,
    val translation: String?,
    val preview: Boolean,
    val draft: Boolean
)

internal data class HomeCaptionDisplay(
    val partial: CaptionDisplayLine?,
    val final: CaptionDisplayLine?,
    /** 有当前临时原文时 final 是上一条定稿，显示标签必须是“上句/上句译文”。 */
    val finalIsPrevious: Boolean
)

internal object CaptionPresentation {
    fun translation(entry: CaptionEntry?, showTranslation: Boolean): TranslationPresentation {
        if (!showTranslation || entry == null) return TranslationPresentation(null, false, null)
        if (entry.translationState == TranslationState.UNAVAILABLE && entry.failureReason != null) {
            val reason = when (entry.failureReason) {
                "queue_overflow" -> "翻译排队已满，本段未翻译"
                "incomplete_steps" -> "译文生成步数耗尽，未取得完整译文"
                "incomplete_timeout" -> "译文生成超时，未取得完整译文"
                "incomplete_input" -> "长段超出翻译输入预算，未取得完整译文"
                "incomplete_decode" -> "译文解码失败，未取得完整译文"
                "engine_stopped" -> "翻译不可用"
                else -> "翻译不完整或不可用"
            }
            return TranslationPresentation(null, false, reason)
        }
        return when (entry.translationState) {
            TranslationState.COMPLETE -> TranslationPresentation(entry.translation, false, null)
            TranslationState.TRANSLATING -> if (entry.translation != null) {
                TranslationPresentation(
                    entry.translation, true,
                    if (entry.previewOrigin == PreviewOrigin.DRAFT) "翻译中（可修订预览）" else "翻译中（预览）"
                )
            } else TranslationPresentation(null, false, "翻译中…")
            TranslationState.WAITING -> TranslationPresentation(null, false, "等待译文…")
            TranslationState.CANCELLED -> TranslationPresentation(null, false, "翻译未完成")
            TranslationState.MISSING -> TranslationPresentation(null, false, "未安装翻译模型")
            TranslationState.UNAVAILABLE -> TranslationPresentation(null, false, "翻译不可用")
            TranslationState.ORIGINAL_ONLY -> TranslationPresentation(null, false, null)
        }
    }

    fun readingStatus(following: Boolean, unreadFinals: Int, notice: String?): String? {
        val parts = mutableListOf<String>()
        if (!following) {
            parts += if (unreadFinals > 0) "回看 · $unreadFinals 条新字幕" else "回看"
        }
        notice?.let { parts += it }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** 只读状态块短标签；完整说明仍保留在 expanded 标题与无障碍描述中。 */
    fun statusControlLabel(
        following: Boolean,
        unreadFinals: Int,
        notice: String?,
        compact: Boolean
    ): String? {
        if (following) {
            return notice?.let { shortNotice(it, compact) }
        }
        if (compact) return if (unreadFinals > 0) "回看 +$unreadFinals" else "回看"
        return readingStatus(false, unreadFinals, notice) ?: "回看"
    }

    private fun shortNotice(notice: String, compact: Boolean): String {
        if (!compact) return notice
        return when {
            notice.contains("积压") || notice.contains("缺失") -> "部分字幕可能缺失"
            notice.contains("移出缓存") -> "更早字幕已移出缓存"
            notice.length > 12 -> notice.take(11) + "…"
            else -> notice
        }
    }
}

/**
 * 同一帧只消费 `CaptionHistoryRead` 的纯展示选择器。
 * 首页与收起窗必须共用这里的状态优先级：D > 当前正式流 T > 有效草稿 V > 等待；
 * 临时 P 只配对当前草稿，绝不把上一条定稿的译文贴到新轮原文下面。
 */
internal object CaptionDisplaySelector {
    /** 展开态的尾行只在视图中存在；F 到来时由真实条目接管，不占历史容量或未读。 */
    fun expandedPartial(live: CaptionLiveSnapshot, showTranslation: Boolean): CaptionEntry? {
        if (live.partial.isBlank() || live.closed || live.engineStopped) return null
        val line = home(live, showTranslation).partial ?: return null
        return CaptionEntry(Long.MIN_VALUE, line.original, line.translation,
            if (line.translation != null) TranslationState.TRANSLATING else TranslationState.ORIGINAL_ONLY,
            live.partialRevision, 0L, previewOrigin = PreviewOrigin.DRAFT)
    }

    fun entryKey(entry: CaptionEntry): String =
        if (entry.utteranceId > 0) "u:${entry.utteranceId}" else "s:${entry.seq}"

    private fun entryLine(entry: CaptionEntry, showTranslation: Boolean): CaptionDisplayLine {
        val presented = CaptionPresentation.translation(entry, showTranslation)
        return CaptionDisplayLine(
            key = entryKey(entry),
            original = entry.original,
            translation = presented.text,
            preview = presented.preview,
            draft = presented.preview && entry.previewOrigin == PreviewOrigin.DRAFT
        )
    }

    private fun draftLine(
        draft: CaptionDraft,
        original: String,
        enabled: Boolean,
        key: String
    ): CaptionDisplayLine {
        val translation = if (enabled) draft.translation else null
        return CaptionDisplayLine(
            key = key,
            original = original,
            translation = translation,
            preview = translation != null,
            draft = translation != null
        )
    }

    fun home(live: CaptionLiveSnapshot, showTranslation: Boolean): HomeCaptionDisplay {
        val enabled = showTranslation && live.translationEnabled && live.showTranslation
        val partialText = live.partial
        if (partialText.isNotEmpty()) {
            val current = live.liveDraft?.takeIf { it.seq == null && it.source == partialText }
            val line = if (current != null) {
                draftLine(current, partialText, enabled, "u:${current.utteranceId}")
            } else {
                // 未标记草稿的旧 P：只显示当前原文，不借用任何上句或旧段译文。
                CaptionDisplayLine("live", partialText, null, false, true)
            }
            return HomeCaptionDisplay(line, live.finalEntry?.let { entryLine(it, enabled) }, true)
        }
        return HomeCaptionDisplay(null, live.finalEntry?.let { entryLine(it, enabled) }, false)
    }

    /**
     * 收起窗连续条目：列表投影按同 seq 被最新实时 finalEntry 覆盖（T/V 更新可见），
     * 当前临时草稿仅在跟随且未过期，或正在回看时作为末尾独立段显示，不改历史版本。
     */
    fun compact(
        read: CaptionHistoryRead,
        following: Boolean,
        showLivePartial: Boolean,
        showTranslation: Boolean
    ): List<CaptionDisplayLine> {
        val live = read.live
        val enabled = showTranslation && live.translationEnabled && live.showTranslation
        val entries = LinkedHashMap<Long, CaptionEntry>()
        for (entry in read.view.entries) entries[entry.seq] = entry
        live.finalEntry?.let { entries[it.seq] = it }
        val lines = ArrayList<CaptionDisplayLine>(entries.size + 1)
        for (entry in entries.values) lines += entryLine(entry, enabled)
        val draft = live.liveDraft
        if (draft != null) {
            if (draft.seq != null) {
                val seq = draft.seq
                if (entries[seq] == null) {
                    val original = if (live.partial.isNotEmpty()) live.partial else draft.source
                    if (original.isNotEmpty()) lines += draftLine(
                        draft, original, enabled,
                        if (draft.utteranceId > 0) "u:${draft.utteranceId}" else "s:$seq"
                    )
                }
            } else if (!following || showLivePartial) {
                val original = live.partial.ifEmpty { draft.source }
                if (original.isNotEmpty()) {
                    lines += draftLine(draft, original, enabled, "u:${draft.utteranceId}")
                }
            }
        } else if (live.partial.isNotEmpty() && (!following || showLivePartial)) {
            lines += CaptionDisplayLine("live", live.partial, null, false, true)
        }
        return lines
    }
}
