package com.harness.subtitlelite

import kotlin.math.abs
import kotlin.math.round

private val gestureConfig = GestureConfig(longPressTimeoutMs = 400L, touchSlop = 8)

private fun detector(mode: GestureMode, surface: GestureSurface = GestureSurface.COLLAPSED_BODY) =
    OverlayGestureDetector(gestureConfig, mode, surface)

private fun gestureTests() {
    test("A4 默认轻点十次只点按，不拖不滑") {
        repeat(10) { index ->
            val g = detector(GestureMode.DIRECT)
            g.onDown(1, 100f, 100f, 1000L + index * 100)
            expect(emptyList<GestureEffect>(), g.onMove(1, 102f, 101f), "within slop")
            expect(listOf(GestureEffect.TapAdvance), g.onUp(1, 102f, 101f), "tap $index")
        }
        // 恰好等于 scaledTouchSlop 不算越过阈值。
        val edge = detector(GestureMode.DIRECT)
        edge.onDown(1, 100f, 100f, 0)
        expect(emptyList<GestureEffect>(), edge.onMove(1, 108f, 100f), "slop equality still pressing")
        expect(listOf(GestureEffect.TapAdvance), edge.onUp(1, 108f, 100f), "slop equality still tap")
    }
    test("A4 直接长按成立后拖动十次，一次轻反馈且不翻段") {
        repeat(10) { index ->
            val g = detector(GestureMode.DIRECT)
            g.onDown(1, 100f, 100f, 1000L)
            expect(emptyList<GestureEffect>(), g.onMove(1, 103f, 102f), "below slop")
            expect(emptyList<GestureEffect>(), g.onLongPress(1399L), "not timeout yet")
            expect(listOf(GestureEffect.Haptic, GestureEffect.StartDrag), g.onLongPress(1400L), "exact timeout $index")
            expect(listOf(GestureEffect.Drag(-15, 30)), g.onMove(1, 85f, 130f), "drag after long press")
            val up = g.onUp(1, 85f, 130f)
            check(GestureEffect.EndDrag in up, "drag end")
            check(GestureEffect.TapAdvance !in up && up.none { it is GestureEffect.Swipe }, "no click or swipe after drag")
            expect(emptyList<GestureEffect>(), g.onLongPress(2000L), "no second haptic")
        }
    }
    test("A4 长按前先横滑快速翻段，左右方向与取消") {
        repeat(10) { index ->
            val right = index % 2 == 0
            val g = detector(GestureMode.DIRECT)
            g.onDown(7, 300f, 100f, 1000L)
            val targetX = if (right) 330f else 270f
            expect(listOf(GestureEffect.ScrollStart(targetX - 300f)), g.onMove(7, targetX, 102f), "claim continuous horizontal scroll")
            expect(emptyList<GestureEffect>(), g.onLongPress(2000L), "horizontal swipe cancels long press")
            expect(listOf(GestureEffect.ScrollEnd), g.onUp(7, targetX, 102f), "continue after claim $index")
        }
        val vertical = detector(GestureMode.DIRECT)
        vertical.onDown(1, 100f, 100f, 0)
        vertical.onMove(1, 101f, 130f)
        expect(emptyList<GestureEffect>(), vertical.onLongPress(1000L), "failed vertical move cancels long press")
        expect(emptyList<GestureEffect>(), vertical.onUp(1, 101f, 130f), "vertical move neither drags nor taps")
        val cancelled = detector(GestureMode.DIRECT)
        cancelled.onDown(1, 100f, 100f, 0)
        cancelled.onMove(1, 130f, 100f)
        expect(listOf(GestureEffect.ScrollCancel), cancelled.cancel(), "system cancel releases claimed scroll without action")
        expect(emptyList<GestureEffect>(), cancelled.onUp(1, 130f, 100f), "late up after cancel does nothing")
    }
    test("A4 固定只翻段零位移，移动态无需长按即拖且本次只拖一次") {
        repeat(10) { index ->
            val fixed = detector(GestureMode.FIXED)
            fixed.onDown(3, 200f, 100f, 5000L)
            expect(listOf(GestureEffect.ScrollStart(40f)), fixed.onMove(3, 240f, 104f), "fixed scroll claim $index")
            expect(emptyList<GestureEffect>(), fixed.onLongPress(6000L), "fixed never haptics or starts drag")
            expect(listOf(GestureEffect.ScrollEnd), fixed.onUp(3, 240f, 104f), "fixed scroll ends $index")

            val held = detector(GestureMode.FIXED)
            held.onDown(3, 200f, 100f, 0)
            held.onLongPress(500L)
            held.onMove(3, 200f, 160f)
            expect(emptyList<GestureEffect>(), held.onUp(3, 200f, 160f), "fixed hold and vertical drag do nothing")
        }
        repeat(10) { index ->
            val moving = detector(GestureMode.MOVING)
            moving.onDown(2, 100f, 100f, 0)
            expect(emptyList<GestureEffect>(), moving.onMove(2, 104f, 104f), "still within slop")
            val started = moving.onMove(2, 130f, 106f)
            expect(GestureEffect.Haptic, started.firstOrNull(), "move drag feedback")
            check(GestureEffect.StartDrag in started && started.any { it is GestureEffect.Drag }, "direct move starts drag")
            expect(emptyList<GestureEffect>(), moving.onLongPress(5000L), "long press timer does not re-enter drag")
            val up = moving.onUp(2, 130f, 106f)
            check(GestureEffect.EndDrag in up, "moving drag ends")
            check(GestureEffect.TapAdvance !in up && up.none { it is GestureEffect.Swipe }, "moving drag never flips $index")
        }
    }
    test("A4 展开标题把手：默认长按、移动直接拖、固定不移，点标题不翻段") {
        val direct = detector(GestureMode.DIRECT, GestureSurface.EXPANDED_HEADER)
        direct.onDown(1, 100f, 50f, 0)
        direct.onMove(1, 140f, 52f)
        expect(emptyList<GestureEffect>(), direct.onLongPress(500L), "early horizontal move cancels long press on header")
        expect(emptyList<GestureEffect>(), direct.onUp(1, 140f, 52f), "header has no swipe")
        direct.onDown(1, 100f, 50f, 1000)
        direct.onLongPress(1400)
        val headerMove = direct.onMove(1, 100f, 75f)
        check(GestureEffect.Drag(0, 25) in headerMove, "header accepts any direction after long press")
        direct.onUp(1, 100f, 75f)
        val headerTap = detector(GestureMode.DIRECT, GestureSurface.EXPANDED_HEADER)
        headerTap.onDown(1, 100f, 50f, 0)
        expect(emptyList<GestureEffect>(), headerTap.onUp(1, 100f, 50f), "header tap does nothing")
        val fixed = detector(GestureMode.FIXED, GestureSurface.EXPANDED_HEADER)
        fixed.onDown(1, 100f, 50f, 0)
        fixed.onLongPress(400)
        fixed.onMove(1, 170f, 80f)
        expect(emptyList<GestureEffect>(), fixed.onUp(1, 170f, 80f), "fixed expanded header never moves")
        val moving = detector(GestureMode.MOVING, GestureSurface.EXPANDED_HEADER)
        moving.onDown(4, 100f, 50f, 0)
        val effects = moving.onMove(4, 120f, 70f)
        check(GestureEffect.StartDrag in effects && effects.any { it is GestureEffect.Drag }, "moving expanded header direct drag")
    }
    test("A4 多指/系统取消取消拖动态，之后新单指手势仍可点") {
        repeat(10) { index ->
            val g = detector(GestureMode.DIRECT)
            g.onDown(1, 100f, 100f, 0)
            g.onLongPress(400)
            g.onMove(1, 130f, 120f)
            expect(listOf(GestureEffect.CancelDrag), g.cancel(), "cancel drag $index")
            expect(emptyList<GestureEffect>(), g.onMove(1, 140f, 120f), "old pointer ignored")
            expect(emptyList<GestureEffect>(), g.onUp(1, 140f, 120f), "no fake tap after cancel")
            g.onDown(9, 100f, 100f, 1000L)
            expect(listOf(GestureEffect.TapAdvance), g.onUp(9, 100f, 100f), "fresh gesture works")
        }
    }
}

private fun readerBasicTimers() {
    test("A6 7 秒两组计时、P 不续定稿计时、过期静默放大入口与重开") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history, 7_000L)
        var state = reader.observe(1_000)
        check(!state.mainVisible && state.onlyExpandButton && state.controlsVisible,
            "empty valid session exposes only the history toggle")
        check(state.idleVisible, "empty session shows near-transparent adaptive idle panel")
        timeline.wire("P\tHELLO. i AM", 1_000)
        state = reader.observe(1_000)
        check(state.mainVisible && state.showLivePartial && state.livePartial == "Hello. I am", "first partial shown formatted")
        check(!state.idleVisible, "text replaces idle state")
        check(!state.onlyExpandButton && state.displayedEntry == null, "no history from P")
        check(reader.observe(7_999).mainVisible, "just before 7s")
        state = reader.observe(8_000)
        check(!state.mainVisible && state.onlyExpandButton && state.controlsVisible,
            "exact expiry with no history keeps only the history toggle")
        check(state.idleVisible, "expiry returns to idle panel")
        timeline.wire("P\tHELLO THERE", 9_000)
        state = reader.observe(9_000)
        check(state.showLivePartial && state.livePartial == "Hello there", "new partial restarts own timer")
        timeline.wire("F\t1\tFIRST.", 10_000)
        state = reader.observe(10_000)
        check(state.mainVisible && !state.showLivePartial && state.displayedEntry?.original == "First.", "F replaces partial")
        check(reader.observe(16_999).mainVisible, "final pair before expiry")
        state = reader.observe(17_000)
        check(!state.mainVisible && state.onlyExpandButton && state.controlsVisible, "silent keeps amplify with history")
        check(state.idleVisible, "silent history state keeps only idle panel and amplify")
        reader.setExpanded(true)
        reader.returnLive()
        state = reader.observe(17_000)
        check(state.mainVisible && state.expanded && state.following && !state.onlyExpandButton, "amplify opens latest expanded history")
        reader.setExpanded(false)
        state = reader.observe(18_000)
        check(state.mainVisible && !state.expanded && state.displayedEntry?.original == "First.", "collapse shows current again")
        check(reader.observe(24_999).mainVisible, "return live restarts expiry")
        check(reader.observe(25_000).onlyExpandButton, "original expiry policy restored")
    }
    test("A6 P 续期不延长上句定稿与译文的配对计时") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history, 7_000L)
        timeline.wire("F\t1\tFIRST.", 1_000)
        reader.observe(1_000)
        timeline.wire("D\t1\tcloud\t第一句译文", 2_000)
        reader.observe(2_000)
        timeline.wire("P\tNEXT WORD", 5_000)
        var state = reader.observe(5_000)
        check(state.showLivePartial && state.displayedEntry?.translation == "第一句译文", "old pair visible with own original")
        timeline.wire("P\tNEXT WORD TWO", 8_000)
        state = reader.observe(9_000)
        check(state.showLivePartial, "partial own timer restarted and still visible")
        check(state.displayedEntry == null, "expired translation not borrowed")
    }
}

private fun readerReadingAndEviction() {
    test("A6 回看不被新句拉走，只有新增 F 计数，放大滚动收起/回实时/静默重开") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history, 7_000L)
        timeline.wire("F\t1\tFIRST.", 1_000)
        timeline.wire("D\t1\tcloud\t第一句", 2_000)
        reader.observe(3_000)
        check(reader.tapAdvance(), "tap from live enters reading")
        var state = reader.observe(3_000)
        check(!state.following && state.anchorSeq == 1L && state.displayedEntry?.translation == "第一句", "tap shows finalized previous")
        timeline.wire("F\t2\tSECOND.", 4_000)
        timeline.wire("R\t2\tSECOND, REFINED.", 4_100)
        timeline.wire("T\t2\t预览", 4_200)
        timeline.wire("D\t2\tcloud\t第二句", 4_300)
        state = reader.observe(4_300)
        check(state.displayedEntry?.seq == 1L && state.unreadFinals == 1, "new sentence, refine, preview, final do not pull reader")
        timeline.wire("F\t3\tTHIRD.", 5_000)
        reader.observe(5_000)
        timeline.wire("F\t4\tFOURTH.", 6_000)
        state = reader.observe(6_000)
        expect(3, state.unreadFinals, "three new finals")
        timeline.wire("T\t4\t预览", 6_100)
        timeline.wire("D\t4\tcloud\t第四句", 6_200)
        state = reader.observe(20_000)
        check(state.mainVisible && !state.following && state.unreadFinals == 3, "waiting 10 seconds does not expire reading or add count")
        expect(1L, state.anchorSeq, "reading anchor retained")
        expect(1L, state.displayedEntry?.seq, "still first sentence")
        reader.setExpanded(true)
        state = reader.observe(20_000)
        check(state.expanded && state.mainVisible && state.anchorSeq == 1L && state.unreadFinals == 3, "expand keeps anchor and count")
        reader.anchorAt(2)
        state = reader.observe(20_001)
        check(state.anchorSeq == 2L && state.unreadFinals == 3 && state.following.not(), "tap row anchors without losing count")
        reader.setExpanded(false)
        state = reader.observe(20_002)
        check(!state.expanded && state.displayedEntry?.seq == 2L && state.unreadFinals == 3, "collapse keeps reading state")
        reader.returnLive()
        state = reader.observe(30_000)
        check(state.following && state.unreadFinals == 0 && state.displayedEntry?.seq == 4L && !state.expanded, "return live reaches latest")
        state = reader.observe(37_000)
        check(state.onlyExpandButton && !state.mainVisible, "live expires again after 7 seconds")
        reader.setExpanded(true)
        reader.returnLive()
        state = reader.observe(37_001)
        check(state.expanded && state.mainVisible && state.following && state.anchorSeq == null, "silent amplify opens expanded latest")
    }
    test("A6 横滑边界不循环：右更早、左更新、越过最新回实时；点按逐段") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history)
        timeline.wire("F\t1\tONE.", 1)
        timeline.wire("F\t2\tTWO.", 2)
        timeline.wire("F\t3\tTHREE.", 3)
        reader.observe(4)
        check(!reader.swipeNewer(), "already live, left swipe beyond latest is no-op")
        check(reader.swipeOlder(), "right swipe from live shows newest final")
        expect(3L, reader.anchorSeq, "live -> newest")
        check(reader.swipeOlder() && reader.anchorSeq == 2L, "newest -> older")
        check(reader.swipeOlder() && reader.anchorSeq == 1L, "older")
        check(!reader.swipeOlder() && reader.anchorSeq == 1L, "oldest never wraps")
        check(reader.swipeNewer() && reader.anchorSeq == 2L, "left -> newer")
        check(reader.swipeNewer() && reader.anchorSeq == 3L, "left -> newest")
        check(reader.swipeNewer() && reader.following && reader.anchorSeq == null, "left beyond newest returns live")
        check(reader.tapAdvance() && reader.anchorSeq == 3L, "tap from live locates newest final")
        check(!reader.tapAdvance() && reader.anchorSeq == 3L, "tap at newest has no next segment")
        reader.swipeOlder()
        check(reader.tapAdvance() && reader.anchorSeq == 3L, "tap advances one newer segment")
        reader.setExpanded(true)
        check(!reader.tapAdvance() && !reader.swipeOlder(), "expanded body uses list scrolling and row anchors")
        reader.anchorAt(1)
        expect(1L, reader.anchorSeq, "expanded row anchors")
    }
    test("A7 第201段淘汰时读者从第1段重定位到第2段并提示") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history, 7_000L)
        timeline.wire("F\t1\tSENTENCE 1.", 10)
        reader.observe(10)
        check(reader.tapAdvance(), "read oldest")
        expect(1L, reader.anchorSeq, "initially first")
        for (seq in 2..201) timeline.wire("F\t$seq\tSENTENCE $seq.", 100L + seq)
        timeline.wire("D\t2\tcloud\t第二句译文", 400)
        val state = reader.observe(500)
        expect(200, state.size, "capacity")
        expect(2L, state.oldestSeq, "first evicted")
        expect(2L, state.anchorSeq, "relocated to remaining oldest")
        expect("Sentence 2.", state.displayedEntry?.original, "display follows new anchor")
        expect("第二句译文", state.displayedEntry?.translation, "paired translation follows anchor")
        check(state.notice?.contains("更早字幕已移出缓存") == true, "eviction notice")
        expect(200, state.unreadFinals, "new finals still counted while reading")
        check(state.mainVisible && !state.onlyExpandButton, "reading never auto-expires")
        reader.returnLive()
        expect(null, reader.observe(501).notice, "returning live clears transient eviction notice")
    }
    test("A3 溢出报告与回看不产生新历史版本，不发送网络请求") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history)
        timeline.wire("F\t1\tONE.", 1)
        timeline.wire("D\t1\tcloud\t第一句", 2)
        reader.observe(3)
        val before = timeline.history.read()
        val effect = timeline.wire("O\t5\t2\t9", 4)
        check(effect is CaptionEffect.OverflowReported, "O effect")
        val state = reader.observe(4)
        check(state.notice?.contains("部分内容可能缺失") == true, "overflow observable in overlay notice")
        expect(before.view.version, timeline.history.view().version, "overflow does not rebuild list")
        reader.tapAdvance(); reader.swipeOlder(); reader.tapAdvance(); reader.swipeNewer()
        reader.setExpanded(true); reader.anchorAt(1); reader.setExpanded(false); reader.returnLive()
        expect(before.live.finalCount, timeline.history.snapshot().finalCount, "reread appends nothing")
        expect(before.view.entries, timeline.history.view().entries, "reread does not mutate entries")
    }
}

private val touchPx = 144
private val gapPx = 18
private val bothButtons = listOf(ButtonKind.MOVE, ButtonKind.EXPAND)

private fun display(height: Int, width: Int = 1080, top: Int = 100, bottom: Int = 100): DisplayGeometry {
    val bounds = ScreenRect(0, 0, width, height)
    return DisplayGeometry(bounds, ScreenRect(0, top, width, height - bottom))
}

private fun bothFrame(
    display: DisplayGeometry,
    anchor: OverlayAnchor,
    width: Int = 360,
    height: Int = 120,
    kinds: List<ButtonKind> = bothButtons
): OverlayFrame = OverlayGeometry.layout(display, anchor, width, height, kinds, touchPx, gapPx)

private fun verifyFrame(frame: OverlayFrame, display: DisplayGeometry, kinds: List<ButtonKind>) {
    val safe = display.safe
    val caption = frame.caption
    check(caption.left >= safe.left && caption.top >= safe.top && caption.right <= safe.right && caption.bottom <= safe.bottom,
        "caption inside safe: $caption safe=$safe")
    check(frame.controlsFit, "controls should fit for normal geometry: $frame")
    expect(kinds, frame.buttons.map { it.kind }, "button order")
    for (button in frame.buttons) {
        val r = button.rect
        expect(touchPx, r.width, "touch width")
        expect(touchPx, r.height, "touch height")
        check(r.left >= safe.left && r.top >= safe.top && r.right <= safe.right && r.bottom <= safe.bottom,
            "button inside safe: $r safe=$safe")
        check(!r.intersects(caption), "button window must not cover text: $r vs $caption")
    }
    if (frame.buttons.isNotEmpty()) {
        val upper = 3L * (2L * caption.top + caption.height - 2L * display.bounds.top) < 2L * display.bounds.height
        expect(upper, frame.captionCenterInUpperThird, "upper-third predicate")
        expect(!upper, frame.rowAboveCaption, "upper third -> buttons below; otherwise above")
        val expectedTop = if (frame.rowAboveCaption) caption.top - gapPx - touchPx else caption.bottom + gapPx
        frame.buttons.forEach { expect(expectedTop, it.rect.top, "button row side") }
    }
}

private fun geometryTests() {
    test("A5 展开高度按 round(2H/5)，2400→960、1080→432") {
        expect(960, OverlayGeometry.expandedHeight(2400), "2400")
        expect(432, OverlayGeometry.expandedHeight(1080), "1080")
        for (height in 500..3000) {
            check(abs(OverlayGeometry.expandedHeight(height) - round(0.4 * height).toInt()) <= 1, "rounding bound at $height")
        }
        val portrait = OverlayGeometry.expandedHeightFor(2400, 2200, touchPx, gapPx)
        expect(960, portrait.height, "portrait expanded height")
        expect(null, portrait.clampReason, "normal portrait no clamp")
        val landscape = OverlayGeometry.expandedHeightFor(1080, 1032, touchPx, gapPx)
        expect(432, landscape.height, "landscape expanded height")
        expect(null, landscape.clampReason, "normal landscape no clamp")
        val thick = OverlayGeometry.expandedHeightFor(1080, 400, touchPx, gapPx)
        expect(238, thick.height, "extreme only clamps for external controls")
        expect("insufficient_space_for_external_controls", thick.clampReason, "recorded clamp reason")
        val narrow = OverlayGeometry.expandedHeightFor(1080, 150, touchPx, gapPx)
        expect(150, narrow.height, "tiny safe area clamps to safe height")
        expect("safe_area_shorter_than_two_fifths", narrow.clampReason, "recorded safe reason")
    }
    test("A5 1/3 分界 799 左下、800 左上，且整个区间都守换侧规则") {
        val d = display(2400)
        val below = bothFrame(d, OverlayGeometry.anchorFromCenter(540.0, 799.0, d.safe))
        expect(799.0, below.caption.centerY, "cy 799")
        check(below.captionCenterInUpperThird && !below.rowAboveCaption, "cy 799 buttons below caption")
        expect(below.caption.left, below.buttons.first().rect.left, "row aligns caption left")
        check(below.buttons.first().rect.top > below.caption.bottom, "buttons below without overlap")
        val above = bothFrame(d, OverlayGeometry.anchorFromCenter(540.0, 800.0, d.safe))
        expect(800.0, above.caption.centerY, "cy 800")
        check(!above.captionCenterInUpperThird && above.rowAboveCaption, "cy 800 buttons above caption")
        check(above.buttons.first().rect.bottom < above.caption.top, "buttons above without overlap")
        for (step in 0..20) {
            val frame = bothFrame(d, OverlayAnchor(0.5, step / 20.0), width = 900, height = 960)
            verifyFrame(frame, d, bothButtons)
        }
    }
    test("A5 四边拖动/最大字号长句：主窗和所有圆键都在安全区且不重叠") {
        val anchors = listOf(
            OverlayAnchor(0.0, 0.0), OverlayAnchor(0.0, 1.0), OverlayAnchor(1.0, 0.0), OverlayAnchor(1.0, 1.0),
            OverlayAnchor(0.0, 0.5), OverlayAnchor(1.0, 0.5), OverlayAnchor(0.5, 0.0), OverlayAnchor(0.5, 1.0)
        )
        for (height in listOf(120, 360, 960)) {
            for (anchor in anchors) {
                verifyFrame(OverlayGeometry.layout(display(2400), anchor, 900, height, bothButtons, touchPx, gapPx), display(2400), bothButtons)
            }
        }
        val direct = listOf(ButtonKind.EXPAND)
        for (anchor in anchors) {
            verifyFrame(OverlayGeometry.layout(display(2400), anchor, 900, 360, direct, touchPx, gapPx), display(2400), direct)
        }
        verifyFrame(bothFrame(display(1080), OverlayAnchor(0.5, 0.5), width = 900, height = 432), display(1080), bothButtons)
    }
    test("A5 右缘整行平移、不裁掉圆键；左缘与正文对齐") {
        val d = display(2400)
        val right = bothFrame(d, OverlayAnchor(1.0, 0.5), width = 300, height = 120)
        verifyFrame(right, d, bothButtons)
        check(right.buttons.first().rect.left < right.caption.left, "row shifts left near right edge")
        expect(d.safe.right, right.buttons.last().rect.right, "rightmost button flush with safe edge")
        val left = OverlayGeometry.layout(d, OverlayAnchor(0.5, 0.5), 600, 120, bothButtons, touchPx, gapPx)
        expect(left.caption.left, left.buttons.first().rect.left, "normal row starts at caption left")
        for ((i, slot) in left.buttons.withIndex()) {
            expect(left.caption.left + i * (touchPx + gapPx), slot.rect.left, "button gap $i")
        }
    }
    test("A5 旋转按归一化锚点重算，展开高度跟随新屏高，阅读序号不参与几何") {
        val portrait = display(2400)
        val landscape = display(1080, width = 2400, top = 40, bottom = 40)
        val anchor = OverlayAnchor(0.5, 0.4)
        val p = bothFrame(portrait, anchor, width = 900, height = 960)
        val l = bothFrame(landscape, anchor, width = 900, height = 432)
        verifyFrame(p, portrait, bothButtons)
        verifyFrame(l, landscape, bothButtons)
        expect(960, p.caption.height, "portrait expanded px")
        expect(432, l.caption.height, "rotated expanded px")
        near(anchor.x, (l.caption.centerX - landscape.safe.left) / landscape.safe.width, 0.02, "normalized x retained")
        near(anchor.y, (l.caption.centerY - landscape.safe.top) / landscape.safe.height, 0.02, "normalized y retained")
        near(0.5, (p.caption.centerX - portrait.safe.left) / portrait.safe.width, 0.02, "portrait normalized x")
    }
    test("A5 展开优先保持中心，收起恢复原位置；拖过展开窗后收起用新中心限位") {
        val d = display(2400)
        val anchor = OverlayAnchor(0.5, 0.35)
        val original = bothFrame(d, anchor, width = 360, height = 120)
        val expanded = bothFrame(d, anchor, width = 900, height = 960)
        near(original.caption.centerX, expanded.caption.centerX, 1.0, "expand keeps center x")
        near(original.caption.centerY, expanded.caption.centerY, 1.0, "expand keeps center y")
        val collapsedAgain = bothFrame(d, anchor, width = 360, height = 120)
        expect(original.caption, collapsedAgain.caption, "collapse without drag restores original rect")
        val draggedAnchor = OverlayAnchor(0.45, 0.4)
        val draggedExpanded = bothFrame(d, draggedAnchor, width = 900, height = 960)
        val derived = OverlayGeometry.anchorFromRect(draggedExpanded.caption, d.safe)
        val collapsedAfterDrag = bothFrame(d, derived, width = 360, height = 120)
        near(draggedExpanded.caption.centerX, collapsedAfterDrag.caption.centerX, 1.0, "collapse after dragged expanded keeps new center x")
        near(draggedExpanded.caption.centerY, collapsedAfterDrag.caption.centerY, 1.0, "collapse after dragged expanded keeps new center y")
        near(0.45, derived.x, 0.02, "derived normalized x")
        near(0.4, derived.y, 0.02, "derived normalized y")
        verifyFrame(collapsedAfterDrag, d, bothButtons)
    }
}

private fun compactViewportTests() {
    test("U1 双行按实际测量宽度比例联动，可停在25/50/75%并可反向") {
        val viewport = CompactViewportState(width = 900f, gap = 12f)
        viewport.update(listOf(CompactBlock("u:1", sourceWidth = 2100f, targetWidth = 1200f)))
        expect(1200f, viewport.maximum, "L=max(2100-900,1200-900)")
        viewport.beginUserScroll()
        for ((offset, source, target) in listOf(
            Triple(300f, -300f, -75f),
            Triple(600f, -600f, -150f),
            Triple(900f, -900f, -225f),
            Triple(1200f, -1200f, -300f)
        )) {
            viewport.scrollBy(viewport.offset - offset)
            val placement = viewport.placements().single()
            near(source, placement.sourceX, 0.01f, "source at $offset")
            near(target, placement.targetX, 0.01f, "target follows proportion at $offset")
        }
        viewport.scrollBy(-600f) // finger left -> reveal newer content; already at end stays bounded
        near(1200f, viewport.offset, 0.01f, "bounded end")
        viewport.scrollBy(600f) // right -> back to middle, not snapped to sentence start
        near(600f, viewport.offset, 0.01f, "reverse to middle")
        viewport.scrollBy(650f)
        near(0f, viewport.offset, 0.01f, "older end bounded non-looping")
        viewport.scrollBy(-310f)
        near(310f, viewport.offset, 0.01f, "arbitrary position not sentence start")
    }

    test("U1 短译文不先出屏，跨多段共同平移无空白，反向往返不丢字") {
        val blocks = listOf(
            CompactBlock("a", 1000f, 500f),
            CompactBlock("b", 1400f, 1300f),
            CompactBlock("c", 300f, 1000f)
        )
        val viewport = CompactViewportState(900f, 12f)
        viewport.update(blocks)
        expect(724f, viewport.maximum, "L1=100 gap12 L2=500 gap12 L3=100")
        viewport.beginUserScroll()
        viewport.scrollBy(viewport.offset - 108f) // near end of first block's shared cross-gap
        val crossing = viewport.placements()
        expect(2, crossing.size, "only neighbor crosses")
        check(crossing.any { it.index == 0 && it.inCrossGap } && crossing.any { it.index == 1 && it.inCrossGap }, "both old and new visible")
        near(900f, crossing.first { it.index == 1 }.sourceX, 8f, "next enters from right without blank")
        for (offset in listOf(50f, 99f, 106f, 112f, 250f, 500f, 612f, 620f, 700f, 724f)) {
            viewport.scrollBy(viewport.offset - offset)
            val p = viewport.placements()
            check(p.isNotEmpty() && p.size <= 2, "bounded placements at $offset: $p")
            check(p.all { it.index in blocks.indices }, "valid block index")
            check(p.any { it.sourceX < 900f && it.sourceX + blocks[it.index].sourceWidth > 0f }, "no empty viewport at $offset")
        }
        viewport.scrollBy(viewport.offset - 500f)
        val forward = viewport.snapshot()
        viewport.scrollBy(320f)
        viewport.scrollBy(-320f)
        val back = viewport.snapshot()
        near(forward.offset, back.offset, 0.01f, "reverse returns exact coordinate")
        expect(forward.placements.map { it.index }.toSet(), back.placements.map { it.index }.toSet(), "same glyph window")
    }

    test("U1 长度0.5/1/3/10视口及零行程短段连续衔接") {
        for (factor in listOf(0.5f, 1f, 3f, 10f)) {
            val viewport = CompactViewportState(900f, 12f)
            val source = 900f * factor
            viewport.update(listOf(CompactBlock("x", source, source * 0.6f)))
            expect(maxOf(0f, source - 900f), viewport.maximum, "factor $factor")
            if (source > 900f) {
                viewport.beginUserScroll()
                viewport.scrollBy(viewport.offset - viewport.maximum / 2f)
                check(viewport.offset > 0f && viewport.offset < viewport.maximum, "middle readable $factor")
            }
        }
        val v = CompactViewportState(900f, 12f)
        v.update(listOf(CompactBlock("short", 300f, 200f), CompactBlock("long", 1800f, 0f)))
        expect(912f, v.maximum, "short block adds zero travel, no forced dwell")
        v.beginUserScroll()
        v.scrollBy(v.offset)
        near(0f, v.placements().single().sourceX, 0.01f, "short segment visible at its coordinate")
        v.scrollBy(-6f)
        val gap = v.placements()
        expect(2, gap.size, "short -> long cross gap keeps both")
        check(gap.any { it.inCrossGap }, "cross-gap state")
    }

    test("U2/U4 手动回看不被更新拉回；P→F 同键；定稿与宽度变化保持段内比例") {
        val viewport = CompactViewportState(900f, 12f)
        viewport.update(listOf(
            CompactBlock("older", 1600f, 1200f),
            CompactBlock("u:4", 2000f, 1400f)
        ))
        check(viewport.following, "starts following")
        val max = viewport.maximum
        viewport.beginUserScroll()
        // 第二段起点 = 第一段行程700 + gap12；目标在第二段行程的中点。
        val target = 712f + (maxOf(2000f, 1400f) - 900f) * 0.5f
        viewport.scrollBy(viewport.offset - target)
        val held = viewport.snapshot()
        expect("u:4", held.anchorKey, "glyph anchor in current draft")
        near(0.5f, held.anchorFraction, 0.01f, "mid-segment fraction")
        // 新 V 增长译宽、更多 P 更新原宽，以及 F 将同一 u:4 转正式段，都不抢位。
        viewport.update(listOf(
            CompactBlock("older", 1600f, 1200f),
            CompactBlock("u:4", 2300f, 1800f),
            CompactBlock("u:5", 1600f, 1200f)
        ))
        check(!viewport.following, "update never turns manual following back on")
        expect("u:4", viewport.snapshot().anchorKey, "same key P->F")
        near(0.5f, viewport.snapshot().anchorFraction, 0.01f, "anchor fraction retained after width growth")
        val before = viewport.offset
        viewport.resize(650f)
        near(0.5f, viewport.snapshot().anchorFraction, 0.01f, "resize keeps glyph fraction")
        check(before != viewport.offset, "layout recomputed by actual width")
        // 新数据使最大 offset 增大也不会把手动读者拉回末端。
        check(viewport.offset < viewport.maximum, "still in middle")
        viewport.returnLive()
        check(viewport.following && kotlin.math.abs(viewport.offset - viewport.maximum) < 0.01f, "return live reaches tail")
    }

    test("U2 到末端不等于回实时：继续向更新方向滑并抬手才恢复；淘汰锚点定位最旧") {
        val viewport = CompactViewportState(900f, 12f)
        val one = listOf(CompactBlock("first", 1800f, 1500f))
        viewport.update(one)
        viewport.beginUserScroll()
        viewport.scrollBy(viewport.offset - 400f)
        check(!viewport.following, "middle manual")
        viewport.scrollBy(-(viewport.maximum - 400f))
        near(viewport.maximum, viewport.offset, 0.01f, "reached end")
        viewport.endUserScroll()
        check(!viewport.following, "reaching end does not auto follow")
        viewport.update(listOf(
            CompactBlock("evicted", 1600f, 1600f),
            CompactBlock("remaining-oldest", 1200f, 500f),
            CompactBlock("latest", 2200f, 0f)
        ))
        expect("evicted", viewport.snapshot().anchorKey, "missing anchor moves to remaining oldest")
        check(!viewport.following, "eviction does not jump to live")
        // 在末端主动继续向更新方向滑，然后抬手恢复实时。
        viewport.scrollBy(0.1f) // move older a little
        viewport.scrollBy(-(viewport.maximum - viewport.offset) - 8f) // intentionally overscroll newer
        near(viewport.maximum, viewport.offset, 0.01f, "clamped at end")
        viewport.endUserScroll()
        check(viewport.following, "continued newer pull then release returns live")
    }
}

private fun continuousGestureTests() {
    test("U3 横滑认领后连续位移、途中反向、取消不补点按或移窗") {
        val g = detector(GestureMode.DIRECT)
        g.onDown(1, 300f, 100f, 1000)
        expect(listOf(GestureEffect.ScrollStart(-20f)), g.onMove(1, 280f, 101f), "claim")
        expect(listOf(GestureEffect.ScrollBy(-30f)), g.onMove(1, 250f, 101f), "continuous displacement")
        expect(listOf(GestureEffect.ScrollBy(45f)), g.onMove(1, 295f, 101f), "reverse mid-gesture")
        expect(emptyList<GestureEffect>(), g.onLongPress(5000), "long press timer cancelled")
        expect(listOf(GestureEffect.ScrollEnd), g.onUp(1, 295f, 101f), "end only, no swipe/tap")
        expect(listOf(GestureEffect.ScrollCancel), {"x"}.let { _ -> g.onDown(2, 100f, 100f, 1); g.onMove(2, 80f, 100f); g.cancel() }, "cancel")
        check(g.onUp(2, 80f, 100f).isEmpty(), "late up has no effect")
    }
}

private fun adaptiveOverlayPolicyTests() {
    test("自适应悬浮窗：无字2085×100近透明；屏幕限宽、竖屏高≤695/横屏≤316") {
        val portrait = DisplayGeometry(ScreenRect(0, 0, 1264, 2780), ScreenRect(0, 140, 1264, 2724))
        val landscape = DisplayGeometry(ScreenRect(0, 0, 2780, 1264), ScreenRect(0, 0, 2780, 1264))
        val idlePortrait = AdaptiveOverlaySizing.idle(portrait.safe, portrait.bounds)
        expect(1264, idlePortrait.width, "portrait idle target clamps 2085 to usable width")
        expect(100, idlePortrait.height, "idle height")
        near(0.10f, idlePortrait.alpha, 0.0001f, "near-transparent idle alpha")
        check(idlePortrait.idle, "idle flag")
        val idleLandscape = AdaptiveOverlaySizing.idle(landscape.safe, landscape.bounds)
        expect(2085, idleLandscape.width, "landscape idle uses 2085 target")
        expect(100, idleLandscape.height, "landscape idle height")
        near(0.10f, idleLandscape.alpha, 0.0001f, "landscape idle alpha")
        expect(2000, AdaptiveOverlaySizing.idle(ScreenRect(0, 0, 2000, 1200), landscape.bounds).width,
            "real usable width narrower than 2085 still wins")
        expect(100, AdaptiveOverlaySizing.idle(ScreenRect(0, 0, 1264, 200), portrait.bounds).height,
            "idle height remains 100 when safe area permits")
        expect(60, AdaptiveOverlaySizing.idle(ScreenRect(0, 0, 1264, 60), portrait.bounds).height,
            "tiny safe height clamps idle")

        expect(695, AdaptiveOverlaySizing.heightLimit(portrait.bounds), "portrait height cap")
        expect(316, AdaptiveOverlaySizing.heightLimit(landscape.bounds), "landscape height cap")
    }
    test("自适应悬浮窗：文本长→宽高增长，Alpha提高，超过上限仍受约束") {
        val portrait = DisplayGeometry(ScreenRect(0, 0, 1264, 2780), ScreenRect(0, 140, 1264, 2724))
        val landscape = DisplayGeometry(ScreenRect(0, 0, 2780, 1264), ScreenRect(0, 0, 2780, 1264))
        val shortW = AdaptiveOverlaySizing.activeWidth(portrait.safe.width, 24f, 98, 560)
        val mediumW = AdaptiveOverlaySizing.activeWidth(portrait.safe.width, 700f, 98, 560)
        val longW = AdaptiveOverlaySizing.activeWidth(portrait.safe.width, 3000f, 98, 560)
        expect(560, shortW, "short sentence shrinks to min readable width")
        expect(798, mediumW, "medium sentence grows by measured width")
        expect(1264, longW, "portrait width never exceeds screen")
        expect(2085, AdaptiveOverlaySizing.activeWidth(landscape.safe.width, 5000f, 98, 560),
            "landscape width never exceeds 2085")
        expect(166, AdaptiveOverlaySizing.activeHeight(portrait.safe, portrait.bounds, 144, 22), "short active height")
        expect(375, AdaptiveOverlaySizing.activeHeight(portrait.safe, portrait.bounds, 353, 22),
            "more wrapped lines grow height")
        expect(695, AdaptiveOverlaySizing.activeHeight(portrait.safe, portrait.bounds, 2000, 22),
            "portrait max height")
        expect(316, AdaptiveOverlaySizing.activeHeight(landscape.safe, landscape.bounds, 2000, 22),
            "landscape max height")
        expect(30, AdaptiveOverlaySizing.activeHeight(portrait.safe, portrait.bounds, 20, 10), "no idle floor")
        near(0.78f, AdaptiveOverlaySizing.alpha(false, 0.78f, 0.80f), 0.0001f, "default active alpha")
        near(0.50f, AdaptiveOverlaySizing.alpha(false, 0.50f, 0.78f), 0.0001f, "configured lower active alpha still raised")
        near(0.60f, AdaptiveOverlaySizing.alpha(false, 0.78f, 0.60f), 0.0001f, "touch obscuring cap respected")
        near(0.10f, AdaptiveOverlaySizing.alpha(true, 0.78f, 0.78f), 0.0001f, "idle dominant alpha")
        check(AdaptiveOverlaySizing.alpha(false, 0.50f, 0.78f) >
            AdaptiveOverlaySizing.alpha(true, 0.50f, 0.78f), "input raises Alpha")
    }
}

private fun repairOverlayControlsTests() {
    test("V101-F 可变宽独立控件：按规格取宽高、不重叠、不移动或缩放主窗") {
        val d = display(2400)
        val anchor = OverlayAnchor(0.5, 0.4)
        val specs = listOf(
            ControlSpec(ButtonKind.MOVE, 144, 144),
            ControlSpec(ButtonKind.EXPAND, 144, 144),
            ControlSpec(ButtonKind.RETURN_LIVE, 214, 144),
            ControlSpec(ButtonKind.READ_STATUS, 330, 102)
        )
        val base = OverlayGeometry.layoutControls(
            d, anchor, 600, 180, listOf(ControlSpec(ButtonKind.EXPAND, 144, 144)), gapPx
        )
        val frame = OverlayGeometry.layoutControls(d, anchor, 600, 180, specs, gapPx)
        expect(base.caption, frame.caption, "adding controls leaves caption rectangle unchanged")
        check(frame.controlsFit, "normal portrait must fit all four controls")
        expect(specs.map { it.kind }, frame.buttons.map { it.kind }, "same-level independent order")
        for ((spec, slot) in specs.zip(frame.buttons)) {
            expect(spec.width, slot.rect.width, "actual slot width ${spec.kind}")
            expect(spec.height, slot.rect.height, "actual slot height ${spec.kind}")
            check(slot.rect.left >= d.safe.left && slot.rect.top >= d.safe.top &&
                slot.rect.right <= d.safe.right && slot.rect.bottom <= d.safe.bottom, "slot inside safe ${slot.rect}")
            check(!slot.rect.intersects(frame.caption), "slot does not cover text ${slot.rect}")
        }
        for (i in frame.buttons.indices) for (j in i + 1 until frame.buttons.size) {
            check(!frame.buttons[i].rect.intersects(frame.buttons[j].rect), "slots $i/$j do not overlap")
        }
        val centerY = frame.buttons.first().rect.centerY
        for (slot in frame.buttons) near(centerY, slot.rect.centerY, 0.51, "same row centers align")
        // 不同阅读/通知状态只增少控件，主窗矩形与几何仍保持一致。
        val onlyExpand = OverlayGeometry.layoutControls(
            d, anchor, 600, 180, listOf(ControlSpec(ButtonKind.EXPAND, 144, 144)), gapPx
        )
        expect(frame.caption, onlyExpand.caption, "removing reading controls leaves main rect unchanged")
        for (y in listOf(0.0, 0.2, 0.4, 0.6, 0.8, 1.0)) {
            val a = OverlayAnchor(0.5, y)
            val one = OverlayGeometry.layoutControls(d, a, 600, 180, specs.take(1), gapPx)
            val all = OverlayGeometry.layoutControls(d, a, 600, 180, specs, gapPx)
            expect(one.caption, all.caption, "anchor y=$y caption fixed before external controls")
        }
    }

    test("V101-F 窄屏状态缩短/换行/翻边/优先降级，controlsFit=false 仍不留越界窗") {
        expect("回看", CaptionPresentation.statusControlLabel(false, 0, null, false), "zero unread")
        expect("回看 · 3 条新字幕", CaptionPresentation.statusControlLabel(false, 3, null, false), "full status")
        expect("回看 +3", CaptionPresentation.statusControlLabel(false, 3, null, compact = true), "compact unread status")
        expect("部分字幕可能缺失",
            CaptionPresentation.statusControlLabel(true, 0, "字幕事件积压，部分内容可能缺失", compact = true),
            "short notice label")
        check(CaptionPresentation.statusControlLabel(false, 3, "字幕事件积压，部分内容可能缺失", false)!!
            .contains("回看 · 3 条新字幕"), "full accessibility/expanded text keeps count")

        val specs = listOf(
            ControlSpec(ButtonKind.MOVE, 72, 72),
            ControlSpec(ButtonKind.EXPAND, 72, 72),
            ControlSpec(ButtonKind.RETURN_LIVE, 140, 72),
            ControlSpec(ButtonKind.READ_STATUS, 220, 54)
        )
        val narrow = DisplayGeometry(ScreenRect(0, 0, 360, 400), ScreenRect(0, 0, 360, 400))
        val wrapped = OverlayGeometry.layoutControls(narrow, OverlayAnchor(0.5, 0.5), 300, 60, specs, 6)
        check(wrapped.controlsFit, "narrow but enough height wraps outside caption")
        expect(specs.map { it.kind }, wrapped.buttons.map { it.kind }, "all controls retained")
        check(wrapped.buttons.map { it.rect.top }.distinct().size >= 2, "actual external wrapping into rows")
        verifyIndependentSlots(wrapped, narrow, specs)

        val short = DisplayGeometry(ScreenRect(0, 0, 360, 320), ScreenRect(0, 0, 360, 320))
        val degraded = OverlayGeometry.layoutControls(short, OverlayAnchor(0.5, 0.5), 300, 60, specs, 6)
        check(!degraded.controlsFit, "dropping controls must be reported, not silently marked fit")
        val kept = degraded.buttons.map { it.kind }
        check(ButtonKind.RETURN_LIVE in kept && ButtonKind.EXPAND in kept, "keep return-live and expand first")
        check(ButtonKind.READ_STATUS !in kept, "read-only status is first degraded")
        verifyIndependentSlots(degraded, short, degraded.buttons.mapNotNull { slot -> specs.firstOrNull { it.kind == slot.kind } })

        for (height in listOf(160, 200, 240, 280, 320)) {
            val tiny = DisplayGeometry(ScreenRect(0, 0, 360, height), ScreenRect(0, 0, 360, height))
            for (anchor in listOf(OverlayAnchor(0.0, 0.0), OverlayAnchor(0.5, 0.5), OverlayAnchor(1.0, 1.0))) {
                val frame = OverlayGeometry.layoutControls(tiny, anchor, 300, 60, specs, 6)
                // 无论 controlsFit true/false，实际返回的每个 slot 都必须合法；不可用时宁可不挂。
                for (slot in frame.buttons) {
                    check(slot.rect.left >= 0 && slot.rect.top >= 0 &&
                        slot.rect.right <= 360 && slot.rect.bottom <= height, "no out-of-screen slot $slot")
                    check(!slot.rect.intersects(frame.caption), "no slot covers caption $slot")
                }
                verifyIndependentSlots(frame, tiny, frame.buttons.mapNotNull { slot -> specs.firstOrNull { it.kind == slot.kind } })
            }
        }
    }
}

private fun verifyIndependentSlots(frame: OverlayFrame, display: DisplayGeometry, specs: List<ControlSpec>) {
    expect(frame.buttons.size, specs.size, "reported slots match specs")
    for ((spec, slot) in specs.zip(frame.buttons)) {
        expect(spec.kind, slot.kind, "kind order")
        expect(spec.width, slot.rect.width, "width ${spec.kind}")
        expect(spec.height, slot.rect.height, "height ${spec.kind}")
        val r = slot.rect
        check(r.left >= display.safe.left && r.top >= display.safe.top &&
            r.right <= display.safe.right && r.bottom <= display.safe.bottom, "slot inside safe $r")
        check(!r.intersects(frame.caption), "slot does not intersect caption $r")
    }
    for (i in frame.buttons.indices) for (j in i + 1 until frame.buttons.size) {
        check(!frame.buttons[i].rect.intersects(frame.buttons[j].rect), "independent windows must not overlap")
    }
}

private fun alpha3ControlTests() {
    test("A3 有效会话无历史也给独立 ⇅ 与空态历史，收起回到静默，关闭/停止后无键无底板") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history, 7_000L)
        var state = reader.observe(1_000)
        check(!state.mainVisible && state.onlyExpandButton && state.controlsVisible,
            "empty valid session offers the history toggle")
        check(state.idleVisible, "empty valid session keeps the low-alpha idle panel")
        expect(listOf(ButtonKind.EXPAND), OverlayControlPolicy.buttonKinds(state, buttonMoveMode = true),
            "idle boundary exposes only the toggle even in button mode")
        check(!OverlayControlPolicy.panelAcceptsTouch(state.idleVisible), "idle base plate releases touches")
        expect("⇅", OverlayControlPolicy.operationSymbol(ButtonKind.EXPAND, moveFixed = true).symbol, "toggle symbol")
        expect("展开字幕历史",
            OverlayControlPolicy.operationDescription(ButtonKind.EXPAND, state.expanded, moveFixed = true),
            "collapsed toggle description")

        reader.setExpanded(true)
        state = reader.observe(1_100)
        check(state.expanded && state.mainVisible && !state.onlyExpandButton && !state.idleVisible,
            "expand from empty history opens the list area")
        expect(0, state.size, "no history yet")
        expect(emptyList<CaptionEntry>(), reader.entries(), "empty history view shown")
        expect(emptyList<ButtonKind>(), OverlayControlPolicy.buttonKinds(state, buttonMoveMode = true),
            "expanded move and collapse actions are inside the header")
        expect(emptyList<ButtonKind>(), OverlayControlPolicy.buttonKinds(state, buttonMoveMode = false),
            "direct mode has no duplicate collapse key outside")
        expect("收起字幕历史",
            OverlayControlPolicy.operationDescription(ButtonKind.EXPAND, state.expanded, moveFixed = true),
            "expanded toggle description")
        check(OverlayControlPolicy.panelAcceptsTouch(state.idleVisible), "expanded history accepts touches")
        state = reader.observe(120_000)
        check(state.expanded && state.mainVisible && !state.idleVisible,
            "expanded empty history never falls to the idle timer")

        reader.setExpanded(false)
        state = reader.observe(120_001)
        check(!state.mainVisible && state.onlyExpandButton && state.controlsVisible && state.idleVisible,
            "collapse returns the empty session to silent toggle + idle plate")

        timeline.history.close()
        state = reader.observe(120_100)
        check(!state.mainVisible && !state.controlsVisible && !state.onlyExpandButton && !state.idleVisible,
            "closed session retires panel, toggle and controls")
        expect(emptyList<ButtonKind>(), OverlayControlPolicy.buttonKinds(state, buttonMoveMode = true),
            "closed session exposes no controls")

        val stopped = CaptionTimeline(true)
        val stoppedReader = OverlayReader(stopped.history, 7_000L)
        stopped.wire("F\t1\tFIRST.", 10)
        var stoppedState = stoppedReader.observe(10)
        check(stoppedState.mainVisible && stoppedState.controlsVisible, "live before engine stop")
        stopped.wire("E\tstopped", 20)
        stoppedState = stoppedReader.observe(20)
        check(!stoppedState.mainVisible && !stoppedState.controlsVisible &&
            !stoppedState.onlyExpandButton && !stoppedState.idleVisible,
            "engine stop retires every window control")
    }

    test("A3 空态展开中原孤立即新字幕：只更新历史列表，锚点/计时不被打断") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history, 7_000L)
        reader.observe(0)
        reader.setExpanded(true)
        var state = reader.observe(10)
        check(state.expanded && state.mainVisible && state.size == 0, "empty expanded history")
        timeline.wire("P\tHELLO", 20)
        state = reader.observe(20)
        check(state.expanded && state.mainVisible && !state.showLivePartial && state.size == 0,
            "expanded history does not insert a partial as a history row")
        timeline.wire("F\t1\tFIRST.", 30)
        state = reader.observe(30)
        check(state.expanded && state.mainVisible && state.following && state.size == 1 && state.anchorSeq == null,
            "following expanded view tracks the first final without leaving history")
        reader.lockUserScroll(1)
        state = reader.observe(31)
        check(state.expanded && !state.following && state.anchorSeq == 1L, "manual scroll can lock expanded history")
        timeline.wire("F\t2\tSECOND.", 40)
        state = reader.observe(40)
        check(state.expanded && state.mainVisible && state.anchorSeq == 1L && state.unreadFinals == 1,
            "new final does not pull locked expanded history")
        state = reader.observe(500_000)
        check(state.expanded && state.mainVisible && !state.idleVisible && state.anchorSeq == 1L,
            "timer never interrupts expanded history reading")
    }

    test("A3 静默边界只留 ⇅；回看/展开历史不被计时与新字幕打断，收起恢复所读段") {
        val timeline = CaptionTimeline(true)
        val reader = OverlayReader(timeline.history, 7_000L)
        timeline.wire("P\tHELLO", 1_000)
        var state = reader.observe(1_000)
        check(state.mainVisible && !state.idleVisible && !state.onlyExpandButton, "partial shows on active panel")
        expect(listOf(ButtonKind.MOVE, ButtonKind.EXPAND),
            OverlayControlPolicy.buttonKinds(state, buttonMoveMode = true), "live with move button mode")
        check(OverlayControlPolicy.panelAcceptsTouch(state.idleVisible), "active panel accepts touches")
        state = reader.observe(7_999)
        check(state.mainVisible && !state.onlyExpandButton, "live text still visible just before 7s")
        state = reader.observe(8_000)
        check(!state.mainVisible && state.onlyExpandButton && state.controlsVisible && state.idleVisible,
            "exact 7s boundary leaves only the toggle + idle plate")
        expect(listOf(ButtonKind.EXPAND), OverlayControlPolicy.buttonKinds(state, buttonMoveMode = true),
            "silent boundary drops move and status keys")
        check(!OverlayControlPolicy.panelAcceptsTouch(state.idleVisible), "silent boundary releases panel touches")

        timeline.wire("P\tHELLO AGAIN", 9_000)
        state = reader.observe(9_000)
        check(state.mainVisible && !state.idleVisible && !state.onlyExpandButton, "new partial wakes the active panel")
        check(OverlayControlPolicy.panelAcceptsTouch(state.idleVisible), "woken active panel accepts touches again")
        timeline.wire("F\t1\tFIRST.", 10_000)
        state = reader.observe(10_000)
        check(state.displayedEntry?.seq == 1L && state.mainVisible, "first final")
        state = reader.observe(16_999)
        check(state.mainVisible && !state.onlyExpandButton, "final visible until 7s")
        state = reader.observe(17_000)
        check(state.onlyExpandButton && state.idleVisible && !state.mainVisible, "final expires to idle toggle")
        check(!OverlayControlPolicy.panelAcceptsTouch(state.idleVisible), "idle plate pass-through after final expiry")

        reader.setExpanded(true)
        reader.returnLive()
        state = reader.observe(17_001)
        check(state.expanded && state.mainVisible && state.following && !state.idleVisible, "toggle opens history at latest")
        check(reader.anchorAt(1), "anchor the first history row")
        state = reader.observe(17_010)
        check(state.expanded && state.mainVisible && !state.following && state.anchorSeq == 1L, "expanded reading keeps anchor")
        expect(emptyList<ButtonKind>(), OverlayControlPolicy.buttonKinds(state, buttonMoveMode = true),
            "expanded reading has no external controls")
        state = reader.observe(200_000)
        check(state.expanded && state.mainVisible && !state.idleVisible && state.anchorSeq == 1L,
            "expanded reading never hidden by the 7s timer")
        timeline.wire("F\t2\tSECOND.", 200_100)
        state = reader.observe(200_100)
        check(state.expanded && state.mainVisible && state.anchorSeq == 1L && state.displayedEntry?.seq == 1L,
            "new final does not pull expanded reader away from anchor")
        expect(1, state.unreadFinals, "new final counted while reading expanded history")
        reader.lockUserScroll(2)
        state = reader.observe(200_200)
        check(state.expanded && !state.following && state.anchorSeq == 2L, "manual scroll locks first visible row")
        timeline.wire("F\t3\tTHIRD.", 200_300)
        state = reader.observe(200_300)
        check(state.expanded && state.mainVisible && state.anchorSeq == 2L && state.displayedEntry?.seq == 2L,
            "locked list scroll survives another new final")
        expect(2, state.unreadFinals, "locked scroll still counts unread finals")
        state = reader.observe(900_000)
        check(state.expanded && state.mainVisible && state.anchorSeq == 2L,
            "locked expanded reading survives arbitrary timer delay")

        reader.setExpanded(false)
        state = reader.observe(900_001)
        check(!state.expanded && state.mainVisible && !state.following && state.displayedEntry?.seq == 2L && !state.idleVisible,
            "collapse restores the anchored reading entry")
        check(OverlayControlPolicy.panelAcceptsTouch(state.idleVisible), "restored reading panel stays touchable")
        expect(listOf(ButtonKind.MOVE, ButtonKind.EXPAND, ButtonKind.RETURN_LIVE, ButtonKind.READ_STATUS),
            OverlayControlPolicy.buttonKinds(state, buttonMoveMode = true),
            "collapsed reading exposes return-live + read-only status block")
        state = reader.observe(1_500_000)
        check(state.mainVisible && !state.onlyExpandButton && state.displayedEntry?.seq == 2L,
            "collapsed reading is not interrupted by the 7s timer")
        timeline.wire("F\t4\tFOURTH.", 1_500_100)
        state = reader.observe(1_500_100)
        check(state.displayedEntry?.seq == 2L && state.unreadFinals == 3, "collapsed reading keeps anchor and counts unread")

        check(reader.returnLive(), "return live changes following")
        state = reader.observe(1_500_200)
        check(state.following && state.unreadFinals == 0 && state.mainVisible && state.displayedEntry?.seq == 4L,
            "return live jumps to latest final")
        state = reader.observe(1_507_199)
        check(state.mainVisible && !state.onlyExpandButton, "return live restarts the 7s window")
        state = reader.observe(1_507_200)
        check(!state.mainVisible && state.onlyExpandButton && state.idleVisible, "returned-live content expires again to toggle")
    }

    test("A3 操作键：⇅◬◯↩⇄ 符号与中文说明一致、圆角矩形键面、48dp触区、窄屏保留⇅") {
        for (density in listOf(1f, 2f, 2.625f, 4f)) {
            val (w, h) = OverlayControlPolicy.faceSize(density)
            check(w < 40 * density && w > h && h > 2 * OverlayControlPolicy.CORNER_DP * density,
                "smaller rounded rectangle, not a disc or pill")
        }
        expect("⇅", OverlayControlPolicy.operationSymbol(ButtonKind.EXPAND, moveFixed = true).symbol, "toggle fixed")
        expect("⇅", OverlayControlPolicy.operationSymbol(ButtonKind.EXPAND, moveFixed = false).symbol, "toggle movable")
        expect("◬", OverlayControlPolicy.operationSymbol(ButtonKind.MOVE, moveFixed = true).symbol, "fixed symbol")
        expect("◯", OverlayControlPolicy.operationSymbol(ButtonKind.MOVE, moveFixed = false).symbol, "movable symbol")
        expect("↩", OverlayControlPolicy.operationSymbol(ButtonKind.RETURN_LIVE, moveFixed = true).symbol, "return live symbol")
        expect("◬", ControlSymbol.FIXED.symbol, "symbol labels single source")
        check(OverlayControlPolicy.operationDescription(ButtonKind.MOVE, false, true).contains("固定"), "fixed Chinese description")
        check(OverlayControlPolicy.operationDescription(ButtonKind.MOVE, false, false).contains("可移动"), "movable Chinese description")
        check(OverlayControlPolicy.operationDescription(ButtonKind.RETURN_LIVE, false, true).contains("回到实时"), "return live Chinese description")
        check(OverlayControlPolicy.operationDescription(ButtonKind.EXPAND, false, true).contains("展开"), "expand Chinese description")
        check(OverlayControlPolicy.operationDescription(ButtonKind.EXPAND, true, true).contains("收起"), "collapse Chinese description")
        check(runCatching { OverlayControlPolicy.operationDescription(ButtonKind.READ_STATUS, false, true) }.isFailure,
            "status hint has no operation description")
        check(runCatching { OverlayControlPolicy.operationSpec(ButtonKind.READ_STATUS, touchPx) }.isFailure,
            "status hint is not an operation key spec")
        check(!OverlayControlPolicy.isOperation(ButtonKind.READ_STATUS), "status hint is not an operation")
        check(OverlayControlPolicy.isOperation(ButtonKind.RETURN_LIVE), "return live is an operation")

        expect("↩", OverlayControlPolicy.headerSymbol(HeaderAction.RETURN_LIVE).symbol, "header return uses same symbol")
        expect("⇅", OverlayControlPolicy.headerSymbol(HeaderAction.COLLAPSE).symbol, "header collapse uses toggle symbol")
        expect("⇄", OverlayControlPolicy.headerSymbol(HeaderAction.TRANSLATION).symbol, "translation switch symbol")
        expect("隐藏译文，仅显示原文", OverlayControlPolicy.headerDescription(HeaderAction.TRANSLATION, true), "hide translation description")
        expect("显示原文和译文", OverlayControlPolicy.headerDescription(HeaderAction.TRANSLATION, false), "show translation description")
        expect(OverlayControlPolicy.operationDescription(ButtonKind.RETURN_LIVE, false, true),
            OverlayControlPolicy.headerDescription(HeaderAction.RETURN_LIVE, true), "header and window return-live share description")

        near(0.10f, AdaptiveOverlaySizing.alpha(true, 0.78f, 0.80f), 0.0001f, "idle plate alpha stays 0.10")
        near(0.78f, OverlayControlPolicy.operationAlpha(0.78f, 0.80f), 0.0001f, "keys keep active alpha when idle")
        near(0.60f, OverlayControlPolicy.operationAlpha(0.78f, 0.60f), 0.0001f, "system touch cap respected")
        near(0.25f, OverlayControlPolicy.operationAlpha(0.78f, 0.25f), 0.0001f, "very low system touch cap is never exceeded")
        near(0.50f, OverlayControlPolicy.operationAlpha(0.50f, 0.80f), 0.0001f, "configured visibility respected")
        check(OverlayControlPolicy.operationAlpha(0.78f, 0.80f) > AdaptiveOverlaySizing.alpha(true, 0.78f, 0.80f),
            "independent key never inherits idle 0.10 alpha")
        check(OverlayControlPolicy.operationAlpha(0.20f, 0.80f) >= 0.30f, "operation key never silently fades to idle alpha")
        check(OverlayControlPolicy.panelAcceptsTouch(false), "active/expanded panel takes touches")
        check(!OverlayControlPolicy.panelAcceptsTouch(true), "idle/empty base plate passes touches through")

        for (kind in listOf(ButtonKind.MOVE, ButtonKind.EXPAND, ButtonKind.RETURN_LIVE)) {
            val spec = OverlayControlPolicy.operationSpec(kind, touchPx)
            expect(touchPx, spec.width, "touch width $kind")
            expect(touchPx, spec.height, "touch height $kind")
        }

        val noticeState = OverlayReadState(
            mainVisible = true, expanded = false, onlyExpandButton = false, showLivePartial = false,
            livePartial = "", displayedEntry = null, anchorSeq = null, following = true, unreadFinals = 0,
            notice = "字幕事件积压，部分内容可能缺失", historyVersion = 1, size = 1,
            oldestSeq = 1, newestSeq = 1
        )
        expect(listOf(ButtonKind.EXPAND, ButtonKind.READ_STATUS),
            OverlayControlPolicy.buttonKinds(noticeState, buttonMoveMode = false), "notice adds non-clickable status block")
        expect(listOf(ButtonKind.MOVE, ButtonKind.EXPAND, ButtonKind.READ_STATUS),
            OverlayControlPolicy.buttonKinds(noticeState, buttonMoveMode = true), "notice + move button mode")
        expect(emptyList<ButtonKind>(),
            OverlayControlPolicy.buttonKinds(noticeState.copy(mainVisible = false), buttonMoveMode = true),
            "nothing visible means no controls")

        val narrow = DisplayGeometry(ScreenRect(0, 0, 360, 600), ScreenRect(0, 0, 360, 600))
        val touchSpecs = listOf(ButtonKind.MOVE, ButtonKind.EXPAND, ButtonKind.RETURN_LIVE)
            .map { OverlayControlPolicy.operationSpec(it, 72) }
        val frame = OverlayGeometry.layoutControls(narrow, OverlayAnchor(0.5, 0.5), 300, 60, touchSpecs, 6)
        check(frame.controlsFit, "narrow safe area fits all keys")
        verifyIndependentSlots(frame, narrow, touchSpecs)
        check(frame.buttons.all { it.rect.width == it.rect.height }, "transparent touch targets stay square")

        val withStatus = touchSpecs + ControlSpec(ButtonKind.READ_STATUS, 190, 54)
        val short = DisplayGeometry(ScreenRect(0, 0, 360, 300), ScreenRect(0, 0, 360, 300))
        val degraded = OverlayGeometry.layoutControls(short, OverlayAnchor(0.5, 0.5), 300, 60, withStatus, 6)
        check(!degraded.controlsFit, "short screen reports degraded controls")
        check(ButtonKind.EXPAND in degraded.buttons.map { it.kind }, "toggle key retained under degradation")
        check(ButtonKind.READ_STATUS !in degraded.buttons.map { it.kind }, "read-only status drops before any operation key")
        verifyIndependentSlots(degraded, short, degraded.buttons.mapNotNull { slot -> withStatus.firstOrNull { it.kind == slot.kind } })

        val tinyHeight = DisplayGeometry(ScreenRect(0, 0, 200, 220), ScreenRect(0, 0, 200, 220))
        val onlyToggle = listOf(OverlayControlPolicy.operationSpec(ButtonKind.EXPAND, 72))
        val tinyFrame = OverlayGeometry.layoutControls(tinyHeight, OverlayAnchor(0.5, 0.5), 200, 20, onlyToggle, 6)
        check(tinyFrame.controlsFit, "tiny height still keeps the toggle beside a short caption")
        verifyIndependentSlots(tinyFrame, tinyHeight, onlyToggle)
    }
}

fun main() {
    overlayStripTests()
    gestureTests()
    readerBasicTimers()
    readerReadingAndEviction()
    geometryTests()
    compactViewportTests()
    continuousGestureTests()
    adaptiveOverlayPolicyTests()
    repairOverlayControlsTests()
    alpha3ControlTests()
    finishTests("overlay-logic")
}
