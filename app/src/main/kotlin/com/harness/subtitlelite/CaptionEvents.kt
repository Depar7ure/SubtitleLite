package com.harness.subtitlelite

/** 文本截取只按 UTF-16 单元计数；截断处若会把代理对拆开，则保留完整字符。 */
internal object CaptionText {
    const val MAX_UNITS = 2000

    fun clamp(value: String, maxUnits: Int = MAX_UNITS): String {
        if (value.length <= maxUnits) return value
        var end = maxUnits
        if (end > 0 && Character.isHighSurrogate(value[end - 1]) &&
            Character.isLowSurrogate(value[end])
        ) end--
        return value.substring(0, end)
    }
}

/** NativeCapture.pollAsr 的线协议；正文允许包含制表符，只能拆固定数量的分隔符。 */
internal sealed interface NativeEvent {
    data class Partial(val text: String, val utteranceId: Long = 0, val revision: Long = 0) : NativeEvent
    data class Final(val seq: Long, val text: String, val utteranceId: Long = 0, val revision: Long = 0) : NativeEvent
    data class Refine(val seq: Long, val text: String) : NativeEvent
    data class Preview(val seq: Long, val text: String) : NativeEvent
    data class Status(val seq: Long, val code: String) : NativeEvent
    data class Done(val seq: Long, val provider: String, val text: String) : NativeEvent
    /** C 线协议：`C\tseq\tsourceCode\ttargetCode\ttext`；方向已由 Rust 解析且必须通过云端能力门。 */
    data class CloudRequest(val seq: Long, val direction: TranslationDirection, val text: String) : NativeEvent
    data class EngineError(val code: String) : NativeEvent
    data class Overflow(val dropped: Long, val firstSeq: Long?, val lastSeq: Long?) : NativeEvent
    data class Draft(
        val utteranceId: Long, val spanId: Long, val revision: Long, val requestId: Long,
        val startByte: Int, val endByte: Int, val text: String
    ) : NativeEvent
    data class DraftCloudRequest(
        val requestId: Long, val utteranceId: Long, val revision: Long,
        val direction: TranslationDirection, val startByte: Int, val endByte: Int, val text: String
    ) : NativeEvent
    /** Rust 已对超时预译请求收尾，要求取消对应真实 HTTP 传输；旧回包随后在 Rust 被忽略。 */
    data class DraftCancel(val requestId: Long, val reason: String) : NativeEvent
}

internal object CaptionProtocol {
    const val MAX_EVENT_BYTES = 8192

    fun decode(line: String): NativeEvent? {
        if (line.length < 2 || line[1] != '\t') return null
        val payload = line.substring(2)
        return when (line[0]) {
            'P' -> {
                if (payload.startsWith("u=")) {
                    val split = payload.split('\t', limit = 3)
                    if (split.size != 3) return null
                    val utterance = split[0].removePrefix("u=").toLongOrNull() ?: return null
                    val revision = split[1].removePrefix("r=").toLongOrNull() ?: return null
                    if (utterance <= 0 || revision < 0) return null
                    NativeEvent.Partial(split[2], utterance, revision)
                } else NativeEvent.Partial(payload)
            }
            'E' -> NativeEvent.EngineError(payload)
            'V' -> {
                val f = payload.split('\t', limit = 7)
                if (f.size != 7) return null
                val utterance = f[0].toLongOrNull() ?: return null
                val span = f[1].toLongOrNull() ?: return null
                val revision = f[2].toLongOrNull() ?: return null
                val request = f[3].toLongOrNull() ?: return null
                val start = f[4].toIntOrNull() ?: return null
                val end = f[5].toIntOrNull() ?: return null
                if (utterance <= 0 || span <= 0 || revision < 0 || request <= 0 ||
                    start < 0 || end < start || f[6].isBlank()) return null
                NativeEvent.Draft(utterance, span, revision, request, start, end, f[6])
            }
            'Q' -> {
                val f = payload.split('\t', limit = 8)
                if (f.size != 8) return null
                val request = f[0].toLongOrNull() ?: return null
                val utterance = f[1].toLongOrNull() ?: return null
                val revision = f[2].toLongOrNull() ?: return null
                val from = LanguageCode.fromWire(f[3]) ?: return null
                val to = LanguageCode.fromWire(f[4]) ?: return null
                val direction = TranslationDirection(from, to)
                val start = f[5].toIntOrNull() ?: return null
                val end = f[6].toIntOrNull() ?: return null
                if (request <= 0 || utterance <= 0 || revision < 0 || start < 0 || end < start ||
                    f[7].isBlank() || !TranslationCapabilities.cloudSupports(direction)) return null
                NativeEvent.DraftCloudRequest(request, utterance, revision, direction, start, end, f[7])
            }
            'F', 'R', 'T', 'S', 'D', 'C' -> {
                val seqEnd = payload.indexOf('\t')
                if (seqEnd <= 0) return null
                val seq = payload.substring(0, seqEnd).toLongOrNull() ?: return null
                if (seq <= 0) return null
                val rest = payload.substring(seqEnd + 1)
                when (line[0]) {
                    'F' -> if (rest.startsWith("u=")) {
                        val split = rest.split('\t', limit = 3)
                        if (split.size != 3 || !split[1].startsWith("r=")) return null
                        val utterance = split[0].removePrefix("u=").toLongOrNull() ?: return null
                        val revision = split[1].removePrefix("r=").toLongOrNull() ?: return null
                        if (utterance <= 0 || revision < 0) return null
                        NativeEvent.Final(seq, split[2], utterance, revision)
                    } else NativeEvent.Final(seq, rest)
                    'R' -> NativeEvent.Refine(seq, rest)
                    'T' -> NativeEvent.Preview(seq, rest)
                    'S' -> NativeEvent.Status(seq, rest)
                    'D' -> {
                        val providerEnd = rest.indexOf('\t')
                        if (providerEnd <= 0) return null
                        val provider = rest.substring(0, providerEnd)
                        NativeEvent.Done(seq, provider, rest.substring(providerEnd + 1))
                    }
                    else -> {
                        val fields = rest.split('\t', limit = 3)
                        if (fields.size != 3) return null
                        val from = LanguageCode.fromWire(fields[0]) ?: return null
                        val to = LanguageCode.fromWire(fields[1]) ?: return null
                        val direction = TranslationDirection(from, to)
                        if (fields[2].isBlank() || !TranslationCapabilities.cloudSupports(direction)) return null
                        NativeEvent.CloudRequest(seq, direction, fields[2])
                    }
                }
            }
            'O' -> {
                val fields = payload.split('\t', limit = 3)
                if (fields.size != 3) return null
                val dropped = fields[0].toLongOrNull() ?: return null
                if (dropped <= 0) return null
                val first = fields[1].takeUnless { it == "-" }?.toLongOrNull()
                val last = fields[2].takeUnless { it == "-" }?.toLongOrNull()
                if (fields[1] != "-" && first == null) return null
                if (fields[2] != "-" && last == null) return null
                NativeEvent.Overflow(dropped, first, last)
            }
            'X' -> {
                val fields = payload.split('\t', limit = 2)
                val request = fields[0].toLongOrNull() ?: return null
                if (request <= 0) return null
                NativeEvent.DraftCancel(request, fields.getOrElse(1) { "" })
            }
            else -> null
        }
    }
}

internal enum class DraftRoute { NONE, LOCAL, CLOUD }

/** 预译路由的授权边界：关闭翻译绝不发请求；旧云端授权永远不发送临时原文。 */
internal object DraftRouting {
    fun route(mode: Int, hasLocalModel: Boolean, cloudDraftConsent: Boolean): DraftRoute = when {
        mode == 0 -> DraftRoute.NONE
        hasLocalModel -> DraftRoute.LOCAL
        mode == 2 && cloudDraftConsent -> DraftRoute.CLOUD
        else -> DraftRoute.NONE
    }

    fun mayTransmitDraft(route: DraftRoute, cloudEnabled: Boolean, consentStillBound: Boolean): Boolean =
        route == DraftRoute.CLOUD && cloudEnabled && consentStillBound
}

/** 一次事件经解析、限长与显示格式化后得到的单一结果，采集线程据此更新会话元数据。 */
internal sealed interface CaptionEffect {
    data class PartialAccepted(val units: Int) : CaptionEffect
    data class FinalAccepted(val seq: Long) : CaptionEffect
    data class RefineApplied(val seq: Long, val changed: Boolean) : CaptionEffect
    data class PreviewApplied(val seq: Long) : CaptionEffect
    data class StatusApplied(val seq: Long, val code: String) : CaptionEffect
    data class DoneApplied(val seq: Long, val provider: String) : CaptionEffect
    data class CloudRequested(val seq: Long, val direction: TranslationDirection, val text: String) : CaptionEffect
    data class EngineStopped(val code: String) : CaptionEffect
    data class OverflowReported(val dropped: Long, val firstSeq: Long?, val lastSeq: Long?) : CaptionEffect
    data class DraftApplied(val utteranceId: Long, val spanId: Long) : CaptionEffect
    data class DraftCloudRequested(
        val requestId: Long, val utteranceId: Long, val direction: TranslationDirection, val text: String
    ) : CaptionEffect
    data class DraftCancelRequested(val requestId: Long, val reason: String) : CaptionEffect
    data object Ignored : CaptionEffect
}

/**
 * 纯 Kotlin 的字幕入口：原文只在 P/F/R 的非空完整候选上格式化和限长一次，
 * 译文只限长不格式化；翻译状态与文本在同一个历史对象中配对。
 */
internal class CaptionTimeline(translationEnabled: Boolean, showTranslation: Boolean = true) {
    val history = CaptionHistory(translationEnabled, showTranslation)

    fun setTranslationEnabled(enabled: Boolean) {
        history.setTranslationEnabled(enabled)
    }

    fun apply(event: NativeEvent, now: Long): CaptionEffect = when (event) {
        is NativeEvent.Partial -> {
            val original = CaptionFormatter.format(CaptionText.clamp(event.text))
            if (original.isBlank()) CaptionEffect.Ignored
            else if (history.onPartial(original, now, event.utteranceId, event.revision)) CaptionEffect.PartialAccepted(original.length)
            else CaptionEffect.Ignored
        }
        is NativeEvent.Final -> {
            val original = CaptionFormatter.format(CaptionText.clamp(event.text))
            if (original.isBlank()) CaptionEffect.Ignored
            else if (history.onFinal(event.seq, original, now, event.utteranceId, event.revision)) CaptionEffect.FinalAccepted(event.seq)
            else CaptionEffect.Ignored
        }
        is NativeEvent.Refine -> {
            val original = CaptionFormatter.format(CaptionText.clamp(event.text))
            if (original.isBlank()) CaptionEffect.Ignored
            else if (history.onRefined(event.seq, original, now)) {
                CaptionEffect.RefineApplied(event.seq, history.lastRefineChanged)
            } else CaptionEffect.Ignored
        }
        is NativeEvent.Preview -> {
            val text = CaptionText.clamp(event.text)
            if (text.isBlank()) CaptionEffect.Ignored
            else if (history.onTranslationPreview(event.seq, text, now)) CaptionEffect.PreviewApplied(event.seq)
            else CaptionEffect.Ignored
        }
        is NativeEvent.Status -> {
            if (history.onTranslationStatus(event.seq, event.code, now))
                CaptionEffect.StatusApplied(event.seq, event.code)
            else CaptionEffect.Ignored
        }
        is NativeEvent.Done -> {
            val provider = event.provider.trim().takeIf { it.isNotEmpty() }?.take(32) ?: return CaptionEffect.Ignored
            val text = CaptionText.clamp(event.text)
            if (text.isBlank()) CaptionEffect.Ignored
            else if (history.onTranslationDone(event.seq, text, now)) CaptionEffect.DoneApplied(event.seq, provider)
            else CaptionEffect.Ignored
        }
        is NativeEvent.CloudRequest -> CaptionEffect.CloudRequested(event.seq, event.direction, event.text)
        is NativeEvent.EngineError -> {
            history.onEngineStopped(now)
            CaptionEffect.EngineStopped(event.code)
        }
        is NativeEvent.Overflow -> {
            history.onOverflow(event.dropped, event.firstSeq, event.lastSeq, now)
            CaptionEffect.OverflowReported(event.dropped, event.firstSeq, event.lastSeq)
        }
        is NativeEvent.Draft -> {
            if (history.onDraftTranslation(event.utteranceId, event.spanId, event.revision,
                    event.requestId, event.startByte, event.endByte, event.text, now))
                CaptionEffect.DraftApplied(event.utteranceId, event.spanId)
            else CaptionEffect.Ignored
        }
        is NativeEvent.DraftCloudRequest ->
            CaptionEffect.DraftCloudRequested(event.requestId, event.utteranceId, event.direction, event.text)
        is NativeEvent.DraftCancel -> CaptionEffect.DraftCancelRequested(event.requestId, event.reason)
    }
}
