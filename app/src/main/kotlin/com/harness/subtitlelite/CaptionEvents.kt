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
    data class Partial(val text: String) : NativeEvent
    data class Final(val seq: Long, val text: String) : NativeEvent
    data class Refine(val seq: Long, val text: String) : NativeEvent
    data class Preview(val seq: Long, val text: String) : NativeEvent
    data class Status(val seq: Long, val code: String) : NativeEvent
    data class Done(val seq: Long, val provider: String, val text: String) : NativeEvent
    data class CloudRequest(val seq: Long, val target: Int, val source: String) : NativeEvent
    data class EngineError(val code: String) : NativeEvent
    data class Overflow(val dropped: Long, val firstSeq: Long?, val lastSeq: Long?) : NativeEvent
}

internal object CaptionProtocol {
    const val MAX_EVENT_BYTES = 8192

    fun decode(line: String): NativeEvent? {
        if (line.length < 2 || line[1] != '\t') return null
        val payload = line.substring(2)
        return when (line[0]) {
            'P' -> NativeEvent.Partial(payload)
            'E' -> NativeEvent.EngineError(payload)
            'F', 'R', 'T', 'S', 'D', 'C' -> {
                val seqEnd = payload.indexOf('\t')
                if (seqEnd <= 0) return null
                val seq = payload.substring(0, seqEnd).toLongOrNull() ?: return null
                if (seq <= 0) return null
                val rest = payload.substring(seqEnd + 1)
                when (line[0]) {
                    'F' -> NativeEvent.Final(seq, rest)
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
                        val targetEnd = rest.indexOf('\t')
                        if (targetEnd <= 0) return null
                        val target = rest.substring(0, targetEnd).toIntOrNull() ?: return null
                        NativeEvent.CloudRequest(seq, target, rest.substring(targetEnd + 1))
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
            else -> null
        }
    }
}

/** 一次事件经解析、限长与显示格式化后得到的单一结果，采集线程据此更新会话元数据。 */
internal sealed interface CaptionEffect {
    data class PartialAccepted(val units: Int) : CaptionEffect
    data class FinalAccepted(val seq: Long) : CaptionEffect
    data class RefineApplied(val seq: Long, val changed: Boolean) : CaptionEffect
    data class PreviewApplied(val seq: Long) : CaptionEffect
    data class StatusApplied(val seq: Long, val code: String) : CaptionEffect
    data class DoneApplied(val seq: Long, val provider: String) : CaptionEffect
    data class CloudRequested(val seq: Long, val target: Int, val source: String) : CaptionEffect
    data class EngineStopped(val code: String) : CaptionEffect
    data class OverflowReported(val dropped: Long, val firstSeq: Long?, val lastSeq: Long?) : CaptionEffect
    data object Ignored : CaptionEffect
}

/**
 * 纯 Kotlin 的字幕入口：原文只在 P/F/R 的非空完整候选上格式化和限长一次，
 * 译文只限长不格式化；翻译状态与文本在同一个历史对象中配对。
 */
internal class CaptionTimeline(translationEnabled: Boolean) {
    val history = CaptionHistory(translationEnabled)

    fun setTranslationEnabled(enabled: Boolean) {
        history.setTranslationEnabled(enabled)
    }

    fun apply(event: NativeEvent, now: Long): CaptionEffect = when (event) {
        is NativeEvent.Partial -> {
            val original = CaptionFormatter.format(CaptionText.clamp(event.text))
            if (original.isBlank()) CaptionEffect.Ignored
            else if (history.onPartial(original, now)) CaptionEffect.PartialAccepted(original.length)
            else CaptionEffect.Ignored
        }
        is NativeEvent.Final -> {
            val original = CaptionFormatter.format(CaptionText.clamp(event.text))
            if (original.isBlank()) CaptionEffect.Ignored
            else if (history.onFinal(event.seq, original, now)) CaptionEffect.FinalAccepted(event.seq)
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
            history.onTranslationStatus(event.seq, event.code, now)
            CaptionEffect.StatusApplied(event.seq, event.code)
        }
        is NativeEvent.Done -> {
            val provider = event.provider.trim().takeIf { it.isNotEmpty() }?.take(32) ?: return CaptionEffect.Ignored
            val text = CaptionText.clamp(event.text)
            if (text.isBlank()) CaptionEffect.Ignored
            else if (history.onTranslationDone(event.seq, text, now)) CaptionEffect.DoneApplied(event.seq, provider)
            else CaptionEffect.Ignored
        }
        is NativeEvent.CloudRequest -> CaptionEffect.CloudRequested(event.seq, event.target, event.source)
        is NativeEvent.EngineError -> {
            history.onEngineStopped(now)
            CaptionEffect.EngineStopped(event.code)
        }
        is NativeEvent.Overflow -> {
            history.onOverflow(event.dropped, event.firstSeq, event.lastSeq, now)
            CaptionEffect.OverflowReported(event.dropped, event.firstSeq, event.lastSeq)
        }
    }
}
