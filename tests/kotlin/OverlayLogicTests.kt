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
            expect(emptyList<GestureEffect>(), g.onMove(7, targetX, 102f), "claim horizontal swipe")
            expect(emptyList<GestureEffect>(), g.onLongPress(2000L), "horizontal swipe cancels long press")
            expect(listOf(GestureEffect.Swipe(if (right) SwipeDirection.OLDER else SwipeDirection.NEWER)),
                g.onUp(7, targetX, 102f), "one swipe $index")
        }
        val vertical = detector(GestureMode.DIRECT)
        vertical.onDown(1, 100f, 100f, 0)
        vertical.onMove(1, 101f, 130f)
        expect(emptyList<GestureEffect>(), vertical.onLongPress(1000L), "failed vertical move cancels long press")
        expect(emptyList<GestureEffect>(), vertical.onUp(1, 101f, 130f), "vertical move neither drags nor taps")
        val cancelled = detector(GestureMode.DIRECT)
        cancelled.onDown(1, 100f, 100f, 0)
        cancelled.onMove(1, 130f, 100f)
        expect(emptyList<GestureEffect>(), cancelled.cancel(), "system cancel releases claimed swipe without action")
        expect(emptyList<GestureEffect>(), cancelled.onUp(1, 130f, 100f), "late up after cancel does nothing")
    }
    test("A4 固定只翻段零位移，移动态无需长按即拖且本次只拖一次") {
        repeat(10) { index ->
            val fixed = detector(GestureMode.FIXED)
            fixed.onDown(3, 200f, 100f, 5000L)
            fixed.onMove(3, 240f, 104f)
            expect(emptyList<GestureEffect>(), fixed.onLongPress(6000L), "fixed never haptics or starts drag")
            expect(listOf(GestureEffect.Swipe(SwipeDirection.OLDER)), fixed.onUp(3, 240f, 104f), "fixed swipe $index")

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
        check(!state.mainVisible && !state.controlsVisible, "empty session no window")
        timeline.wire("P\tHELLO. i AM", 1_000)
        state = reader.observe(1_000)
        check(state.mainVisible && state.showLivePartial && state.livePartial == "Hello. I am", "first partial shown formatted")
        check(!state.onlyExpandButton && state.displayedEntry == null, "no history from P")
        check(reader.observe(7_999).mainVisible, "just before 7s")
        state = reader.observe(8_000)
        check(!state.mainVisible && !state.controlsVisible, "exact expiry with no history hides all")
        timeline.wire("P\tHELLO THERE", 9_000)
        state = reader.observe(9_000)
        check(state.showLivePartial && state.livePartial == "Hello there", "new partial restarts own timer")
        timeline.wire("F\t1\tFIRST.", 10_000)
        state = reader.observe(10_000)
        check(state.mainVisible && !state.showLivePartial && state.displayedEntry?.original == "First.", "F replaces partial")
        check(reader.observe(16_999).mainVisible, "final pair before expiry")
        state = reader.observe(17_000)
        check(!state.mainVisible && state.onlyExpandButton && state.controlsVisible, "silent keeps amplify with history")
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

fun main() {
    gestureTests()
    readerBasicTimers()
    readerReadingAndEviction()
    geometryTests()
    finishTests("overlay-logic")
}
