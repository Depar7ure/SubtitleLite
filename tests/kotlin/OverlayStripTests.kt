package com.harness.subtitlelite

internal fun overlayStripTests() {
    fun split(s: String, width: Int = 5000) = CaptionLineBreaker.lines(s, width) { a, b -> (b - a).toFloat() }
    test("STRIP-01 句末和显式换行不合并，连续标点及右引号随句") {
        expect(listOf("今天下雨。", "明天呢？！", "“晴天。”", "Yes!", "Good."),
            split("今天下雨。明天呢？！“晴天。”\r\nYes! Good."), "sentence ends")
        expect(emptyList<String>(), split("  \n "), "no empty strips")
        expect(listOf("Version 1.2.3 costs 3.14."), split("Version 1.2.3 costs 3.14."), "decimal points")
    }
    test("STRIP-02 按预算限行且标点不落行首") {
        expect(listOf(24, 24, 1), split("字".repeat(49)).map { it.length }, "CJK budget")
        expect(listOf(48, 48, 1), split("a".repeat(97)).map { it.length }, "long identifier")
        expect(listOf("字".repeat(23), "字。"), split("字".repeat(24) + "。"), "move one glyph with full stop")
        expect(listOf("abc", "（中文）"), split("abc（中文）", 4), "no dangling open bracket")
    }
    test("STRIP-03 优先词界和靠近行尾的分句，实宽优先于字数") {
        val en = "Even with the curtains closed, some light kept sneaking into my room, making it hard to ignore."
        val lines = split(en, 40)
        expect(en, lines.joinToString(" "), "whole words")
        expect("Even with the curtains closed,", lines.first(), "clause boundary")
        expect(listOf("春风吹过，", "花儿开了"), split("春风吹过，花儿开了", 7), "comma near end")
        val wide = "WWiii"
        expect(listOf("W", "Wiii"), CaptionLineBreaker.lines(wide, 7) { a, b ->
            wide.substring(a, b).sumOf { if (it == 'W') 4L else 1L }.toFloat()
        }, "actual glyph widths")
    }
    test("STRIP-04 极窄屏按字素前进，不切代理对、组合符或连接序列") {
        val clusters = listOf("Á", "𠀀", "👨‍👩‍👧", "B")
        expect(clusters, split(clusters.joinToString(""), 1), "cluster fallback")
        val long = "这是中文 ABC 1.23. hello, world! ".repeat(60)
        for (w in 1..50) {
            val rows = split(long, w)
            check(rows.all { it.length in 1..w }, "fits width $w")
            expect(long.replace(" ", ""), rows.joinToString("").replace(" ", ""), "no lost text $w")
        }
    }
    test("STRIP-05 首词不借用静默高度和译文高度，半屏也只是上限") {
        val spacing = StripSpacing(3, 11, 24)
        val bounds = ScreenRect(0, 0, 1080, 2400)
        val range = AdaptiveOverlaySizing.heightRange(bounds, bounds, spacing.required(58, 60))
        for (progress in listOf(null, 0, 500, 1000)) {
            val cap = AdaptiveOverlaySizing.compactCap(bounds, range, OverlayVisualStyle(heightProgress = progress))
            expect(StripRows(1, 0, 64), spacing.fit(listOf(58), emptyList(), cap), "source only $progress")
            expect(StripRows(1, 1, 154), spacing.fit(listOf(58), listOf(60), cap), "bilingual $progress")
        }
        expect(StripRows(2, 2, 306), spacing.fit(listOf(58, 58), listOf(60, 60), 306), "four rows")
        expect(StripRows(2, 1, 229), spacing.fit(listOf(58, 58), listOf(60, 60), 305), "no partial last row")
    }
    test("STRIP-07 最小档按中文回退字体实高防裁字，硬上限仍有效") {
        val spacing = StripSpacing(3, 11, 24)
        expect(StripRows(1, 1, 165), spacing.fit(listOf(58), listOf(71), 152, 1200), "fallback line height")
        expect(StripRows(1, 0, 77), spacing.fit(listOf(71), emptyList(), 64, 1200), "CJK alone")
        expect(140, spacing.fit(listOf(58), listOf(71), 152, 140).height, "safe area wins")
    }
    test("STRIP-06 展开态临时行不写历史、不借上句译文，定稿后无重复") {
        val h = CaptionHistory(true)
        h.onFinal(1, "Last.", 0)
        h.onTranslationDone(1, "上一句。", 1)
        h.onPartial("New", 2, 2, 1)
        val before = h.read()
        val partial = CaptionDisplaySelector.expandedPartial(before.live, true)
        expect("New", partial?.original, "current partial")
        expect(null, partial?.translation, "no old translation")
        expect(before, h.read(), "display is read-only")
        h.onFinal(2, "New.", 3, 2, 2)
        expect(null, CaptionDisplaySelector.expandedPartial(h.snapshot(), true), "partial retired")
        expect(2, h.view().entries.size, "only finals persisted")
    }
    test("STRIP-08 展开选段后收起、改变宽度和追加字幕仍停在所选句首") {
        val state = CompactViewportState(120f, 12f)
        val lines = (1..4).map { CompactBlock("s:$it", 420f, 260f) }
        state.update(lines)
        check(state.readFrom("s:2"), "select second")
        state.resize(250f)
        state.update(lines + CompactBlock("s:5", 66f, 66f))
        expect("s:2", state.snapshot().anchorKey, "keep exact boundary")
        expect(1, state.placements().single().index, "show second")
        expect(0f, state.snapshot().anchorFraction, "sentence start")
        check(!state.readFrom("gone") && !state.following, "missing key does not steal anchor")
    }
    test("STRIP-09 参考图英文两行足够时不因提前逗号折成三行") {
        val text = "Even with the curtains closed, some light kept sneaking into my room, making it hard to ignore."
        expect(listOf("Even with the curtains closed, some light kept", "sneaking into my room, making it hard to ignore."),
            split(text, 48), "reference sentence")
    }
}
