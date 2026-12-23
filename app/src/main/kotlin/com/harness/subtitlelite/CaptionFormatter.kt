package com.harness.subtitlelite

/**
 * 只改显示原文的 ASCII 字母大小写，不补标点，不依赖地区设置，也不接触译文或翻译输入。
 * 每次传入一个完整候选片段；临时结果会整体重算，因此相同输入总是得到相同输出。
 */
internal object CaptionFormatter {
    private val contractions = setOf("m", "ve", "d", "ll")

    // 句首这些标点不“占位”，后续英文仍按句首处理。保留原字形，只用于判断。
    private val transparent = setOf(
        '"', '\'', '“', '”', '‘', '’', '«', '»', '‹', '›',
        '(', ')', '[', ']', '{', '}', '<', '>', '（', '）', '［', '］', '｛', '｝',
        '「', '」', '『', '』', '《', '》', '〈', '〉', '【', '】', '〔', '〕', '〖', '〗',
        '＂', '＇', '｢', '｣'
    )

    fun format(input: String): String {
        if (input.isEmpty()) return input
        val out = StringBuilder(input.length)
        var awaitingSentenceStart = true
        var i = 0
        while (i < input.length) {
            val c = input[i]
            val isSentenceTerminal = when (c) {
                '。', '！', '？', '!', '?' -> true
                '.' -> !(i > 0 && i + 1 < input.length && input[i - 1].isAsciiDigit() && input[i + 1].isAsciiDigit())
                else -> false
            }
            when {
                c == '\n' || c == '\r' -> {
                    out.append(c)
                    awaitingSentenceStart = true
                }
                c.isAsciiLetter() -> {
                    val first = awaitingSentenceStart
                    awaitingSentenceStart = false
                    val upper = first || isIPronounAt(input, i)
                    out.append(if (upper) c.uppercaseChar() else c.lowercaseChar())
                }
                isSentenceTerminal -> {
                    out.append(c)
                    awaitingSentenceStart = true
                }
                c.isWhitespace() || c in transparent -> {
                    out.append(c)
                }
                else -> {
                    // 汉字、数字、普通逗号、表情等开始或延续句子，后续英文不自动大写。
                    out.append(c)
                    awaitingSentenceStart = false
                }
            }
            if (Character.isHighSurrogate(c) && i + 1 < input.length && Character.isLowSurrogate(input[i + 1])) {
                out.append(input[i + 1])
                i++
            }
            i++
        }
        return out.toString()
    }

    /** 独立代词 i 与常见缩写；只把该代词自身改成大写，其余字母仍按所在句处理。 */
    private fun isIPronounAt(text: String, at: Int): Boolean {
        if (text[at] != 'i' && text[at] != 'I') return false
        if (at > 0 && text[at - 1].isAsciiLetter()) return false
        val next = at + 1
        if (next >= text.length) return true
        val following = text[next]
        if (following.isAsciiLetter()) return false
        if (following != '\'' && following != '’') return true
        var end = next + 1
        while (end < text.length && text[end].isAsciiLetter()) end++
        val suffix = text.substring(next + 1, end).lowercase()
        if (suffix !in contractions) return false
        return end == text.length || !text[end].isAsciiLetter()
    }

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
}
