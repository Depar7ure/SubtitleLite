package com.harness.subtitlelite

import java.text.BreakIterator
import java.util.Locale

/** 只在显示层断行。不拆分识别事件、翻译任务或会话记录。 */
internal object CaptionLineBreaker {
    const val UNITS = 48 // 半角预算；中日韩文字、全角符号按两格计。
    private const val CLOSING = "，。！？；：、…,.!?:;%）】》〉」』”’)]}"
    private const val OPENING = "（【《〈「『“‘([{"
    private const val TERMINAL = "。！？!?"
    private const val CLAUSE = "，、；：,;:"

    private fun units(cp: Int): Int = when (cp) {
        in 0x2E80..0xA4CF, in 0xAC00..0xD7A3, in 0xF900..0xFAFF,
        in 0xFE10..0xFE6F, in 0xFF01..0xFF60, in 0x1F000..0x1FAFF,
        in 0x20000..0x3FFFF -> 2
        else -> 1
    }

    /** 字素边界是硬切兜底，普通换行使用系统分行机会。width 回调测量原串 [start,end)。 */
    fun lines(text: String, maxPx: Int, width: (Int, Int) -> Float): List<String> {
        if (text.isBlank()) return emptyList()
        val chars = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
        val breaks = BreakIterator.getLineInstance(Locale.ROOT).apply { setText(text) }
        val ends = IntArray(UNITS + 1)
        val result = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            if (text[start].isWhitespace()) { start++; continue }
            var used = 0
            var count = 0
            var pos = start
            var sentenceEnd = false
            ends[0] = start
            while (pos < text.length && text[pos] != '\n' && text[pos] != '\r') {
                if (sentenceEnd && text[pos] !in CLOSING) break
                used += units(text.codePointAt(pos))
                if (used > UNITS) break
                val next = chars.following(pos)
                if (text[pos] in TERMINAL || (text[pos] == '.' &&
                        (next == text.length || text[next].isWhitespace() || text[next] in "”’)]}"))) {
                    sentenceEnd = true
                }
                ends[++count] = next
                pos = next
            }
            // 候选最多 48 个字素。整段测量保留字偶距，二分避免按每个前缀重复排版。
            var fit = count
            if (width(start, ends[fit]) > maxPx) {
                var high = fit
                fit = 1 // 即使一个字素比视口还宽，也必须向前推进。
                while (fit + 1 < high) {
                    val mid = (fit + high) / 2
                    if (width(start, ends[mid]) <= maxPx) fit = mid else high = mid
                }
            }
            var end = ends[fit]
            if (fit < count || (!sentenceEnd && end < text.length && text[end] !in "\r\n")) {
                var natural = -1
                var safe = -1
                var clause = -1
                for (i in fit downTo 1) {
                    val at = ends[i]
                    if (text[at] in CLOSING || text[at - 1] in OPENING) continue
                    if (safe < 0) safe = at
                    if (!text[at].isWhitespace() && !breaks.isBoundary(at)) continue
                    if (natural < 0) natural = at
                    if (i * 5 < fit * 3) break
                    var last = at - 1
                    while (last > start && text[last].isWhitespace()) last--
                    if (text[last] in CLAUSE) { clause = at; break }
                }
                end = when {
                    // 若提前到逗号处会把本可两行读完的字幕撑成三行，则保留较晚的词界。
                    clause > start && (clause == natural || !fitsTail(text, natural, maxPx, width) ||
                        fitsTail(text, clause, maxPx, width)) -> clause
                    natural > start -> natural
                    safe > start -> safe
                    else -> end
                }
            }
            result += text.substring(start, end).trimEnd()
            start = end
        }
        return result
    }

    private fun fitsTail(text: String, after: Int, maxPx: Int, width: (Int, Int) -> Float): Boolean {
        var start = after
        while (start < text.length && text[start].isWhitespace()) start++
        var budget = UNITS
        var pos = start
        while (pos < text.length) {
            val cp = text.codePointAt(pos)
            budget -= units(cp)
            if (budget < 0) return false
            pos += Character.charCount(cp)
        }
        return width(start, text.length) <= maxPx
    }
}

/** 超高时按整行保留每种语言的末尾；完整文本仍可横滑或展开阅读。 */
internal data class StripRows(val source: Int, val target: Int, val height: Int)

internal data class StripSpacing(val inset: Int, val rowGap: Int, val groupGap: Int) {
    fun required(sourceHeight: Int, targetHeight: Int = 0): Int =
        sourceHeight + 2 * inset + if (targetHeight > 0) groupGap + targetHeight + 2 * inset else 0

    fun fit(source: List<Int>, target: List<Int>, limit: Int, hardLimit: Int = limit): StripRows {
        if (source.isEmpty()) return StripRows(0, 0, 1)
        var s = 1
        var t = if (target.isEmpty()) 0 else 1
        var h = required(source.last(), target.lastOrNull() ?: 0)
        // 中文等回退字体可能比 Paint 的主字体更高。允许最末行撑开软上限，不能越过半屏/安全区。
        val cap = maxOf(h, limit).coerceAtMost(hardLimit.coerceAtLeast(1))
        while (h < cap) {
            val extraS = source.getOrNull(source.lastIndex - s)?.plus(2 * inset + rowGap)
            val extraT = target.getOrNull(target.lastIndex - t)?.plus(2 * inset + rowGap)
            val canS = extraS != null && extraS <= cap - h
            val canT = extraT != null && extraT <= cap - h
            when {
                canS && (!canT || s <= t) -> { s++; h += extraS }
                canT -> { t++; h += extraT }
                else -> break
            }
        }
        return StripRows(s, t, minOf(h, cap))
    }
}
