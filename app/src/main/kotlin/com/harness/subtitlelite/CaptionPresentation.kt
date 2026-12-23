package com.harness.subtitlelite

/** 译文行的可观察含义；preview 明确只是半截预览，hint 是状态而不是译文正文。 */
internal data class TranslationPresentation(
    val text: String?,
    val preview: Boolean,
    val hint: String?
)

internal object CaptionPresentation {
    fun translation(entry: CaptionEntry?, showTranslation: Boolean): TranslationPresentation {
        if (!showTranslation || entry == null) return TranslationPresentation(null, false, null)
        return when (entry.translationState) {
            TranslationState.COMPLETE -> TranslationPresentation(entry.translation, false, null)
            TranslationState.TRANSLATING -> if (entry.translation != null) {
                TranslationPresentation(entry.translation, true, "翻译中（预览）")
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
}
