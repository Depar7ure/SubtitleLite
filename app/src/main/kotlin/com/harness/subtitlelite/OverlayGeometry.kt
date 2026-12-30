package com.harness.subtitlelite

import kotlin.math.roundToLong
import kotlin.math.roundToInt

internal data class ScreenRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    init {
        require(right >= left && bottom >= top) { "negative rectangle" }
    }

    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Double get() = (left.toLong() + right.toLong()) / 2.0
    val centerY: Double get() = (top.toLong() + bottom.toLong()) / 2.0

    fun translate(dx: Int, dy: Int): ScreenRect = ScreenRect(left + dx, top + dy, right + dx, bottom + dy)

    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom

    fun intersects(other: ScreenRect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom
}

/** 安全矩形内的归一化中心，旋转后按新安全范围重算。 */
internal data class OverlayAnchor(val x: Double, val y: Double)

internal enum class ButtonKind { MOVE, EXPAND, RETURN_LIVE, READ_STATUS }

/** 每个独立窗口的实际占用宽高（可点击键含至少 48dp 触区；只读状态块按实际视觉大小）。 */
internal data class ControlSpec(val kind: ButtonKind, val width: Int, val height: Int)

internal data class ButtonSlot(val kind: ButtonKind, val rect: ScreenRect)

/**
 * 可点操作键实际绘制的符号（OverlaySymbolControls.kt 的 Canvas 矢量路径按此枚举选形）。
 * `symbol` 同时是 labelFor 返回的文本标签与测试断言值；真实按键不排版该字符，
 * 所以系统字体缺字时也不会出现方框或空白。
 */
internal enum class ControlSymbol(val symbol: String) {
    HISTORY_TOGGLE("⇅"),
    FIXED("◬"),
    MOVABLE("◯"),
    RETURN_LIVE("↩"),
    TRANSLATION("⇄")
}

/** 展开标题内的可点动作。它们与外部独立键共用同一套符号与中文无障碍说明。 */
internal enum class HeaderAction { TRANSLATION, RETURN_LIVE, COLLAPSE }

/**
 * 静默仅留 ⇅，外观与 48dp 的触摸范围解耦。状态提示是只读文字块。
 */
internal object OverlayControlPolicy {
    const val CORNER_DP = 6
    fun faceSize(density: Float) = (32 * density).roundToInt() to (24 * density).roundToInt()

    fun isOperation(kind: ButtonKind): Boolean = kind != ButtonKind.READ_STATUS

    /**
     * 只计算独立窗口：展开时移动和收起均在标题栏，不再外挂第二套按钮；
     * 回看加回到实时与状态块；有通知但仍在跟随时只加状态块。
     */
    fun buttonKinds(state: OverlayReadState, buttonMoveMode: Boolean): List<ButtonKind> {
        if (!state.controlsVisible || state.expanded) return emptyList()
        return buildList {
            if (state.onlyExpandButton) {
                add(ButtonKind.EXPAND)
                return@buildList
            }
            if (buttonMoveMode) add(ButtonKind.MOVE)
            add(ButtonKind.EXPAND)
            if (!state.following) {
                add(ButtonKind.RETURN_LIVE)
                add(ButtonKind.READ_STATUS)
            } else if (state.notice != null) {
                add(ButtonKind.READ_STATUS)
            }
        }
    }

    /** 固定显示 ◬，可移动显示 ◯；⇅ 在展开与收起两态共用，由中文说明表达当前动作。 */
    fun operationSymbol(kind: ButtonKind, moveFixed: Boolean): ControlSymbol = when (kind) {
        ButtonKind.MOVE -> if (moveFixed) ControlSymbol.FIXED else ControlSymbol.MOVABLE
        ButtonKind.EXPAND -> ControlSymbol.HISTORY_TOGGLE
        ButtonKind.RETURN_LIVE -> ControlSymbol.RETURN_LIVE
        ButtonKind.READ_STATUS -> throw IllegalArgumentException("READ_STATUS is not an operation")
    }

    /** 操作键的中文无障碍说明与点按后的状态一致。 */
    fun operationDescription(kind: ButtonKind, expanded: Boolean, moveFixed: Boolean): String = when (kind) {
        ButtonKind.MOVE -> if (moveFixed) "字幕位置固定，点按切换为移动" else "字幕位置可移动，点按切换为固定"
        ButtonKind.EXPAND -> if (expanded) "收起字幕历史" else "展开字幕历史"
        ButtonKind.RETURN_LIVE -> "回到实时字幕并清除未读"
        ButtonKind.READ_STATUS -> throw IllegalArgumentException("READ_STATUS is not an operation")
    }

    /** 外部窗口的透明触区不随可见键面缩小。 */
    fun operationSpec(kind: ButtonKind, touchPx: Int): ControlSpec {
        require(isOperation(kind)) { "READ_STATUS is a read-only status block" }
        val side = touchPx.coerceAtLeast(1)
        return ControlSpec(kind, side, side)
    }

    /** 操作键是独立窗口，不随静默底板降到 0.10；始终取有字态可见 Alpha，并受系统触摸上限约束。 */
    fun operationAlpha(configuredAlpha: Float, maxTouchAlpha: Float): Float =
        AdaptiveOverlaySizing.alpha(idle = false, configuredAlpha = configuredAlpha, maxTouchAlpha = maxTouchAlpha)

    /** 静默/空态的低透明底板不接收触摸；有字主窗与展开历史才接收。 */
    fun panelAcceptsTouch(idleVisible: Boolean): Boolean = !idleVisible

    fun headerSymbol(action: HeaderAction): ControlSymbol = when (action) {
        HeaderAction.TRANSLATION -> ControlSymbol.TRANSLATION
        HeaderAction.RETURN_LIVE -> ControlSymbol.RETURN_LIVE
        HeaderAction.COLLAPSE -> ControlSymbol.HISTORY_TOGGLE
    }

    fun headerDescription(action: HeaderAction, showTranslation: Boolean): String = when (action) {
        HeaderAction.TRANSLATION -> if (showTranslation) "隐藏译文，仅显示原文" else "显示原文和译文"
        HeaderAction.RETURN_LIVE -> "回到实时字幕并清除未读"
        HeaderAction.COLLAPSE -> "收起字幕历史"
    }
}

internal data class OverlayFrame(
    val caption: ScreenRect,
    val buttons: List<ButtonSlot>,
    val rowAboveCaption: Boolean,
    val controlsFit: Boolean,
    val captionCenterInUpperThird: Boolean
)

internal data class DisplayGeometry(val bounds: ScreenRect, val safe: ScreenRect) {
    init {
        require(bounds.width > 0 && bounds.height > 0 && safe.width > 0 && safe.height > 0) { "empty display geometry" }
        require(safe.left >= bounds.left && safe.top >= bounds.top &&
            safe.right <= bounds.right && safe.bottom <= bounds.bottom) { "unsafe safe rectangle" }
    }
}

/**
 * 只做像素坐标计算，不访问 Android 类。先按锚点固定字幕矩形（仅受安全区限幅），
 * 再为每个控件按其实际宽高选位；控件数量、未读数或状态文字变化都不移动/缩放主窗。
 */
internal object OverlayGeometry {
    /** round(2H/5)，四舍五入到最近整数像素。 */
    fun expandedHeight(displayHeight: Int): Int {
        require(displayHeight >= 0)
        return ((2L * displayHeight + 2L) / 5L).toInt()
    }

    data class ExpandedHeightChoice(val height: Int, val clampReason: String?)

    /**
     * 常规屏幕直接取 round(2H/5)。只有安全区或容纳外部控件的极小空间不够时才限高，
     * 原因交给调用方记录元数据，不用字号或行数替代高度。
     */
    fun expandedHeightFor(
        displayHeight: Int,
        safeHeight: Int,
        controlsHeightPx: Int,
        gapPx: Int
    ): ExpandedHeightChoice {
        val target = expandedHeight(displayHeight)
        var actual = minOf(target, safeHeight)
        var reason: String? = if (actual < target) "safe_area_shorter_than_two_fifths" else null
        if (controlsHeightPx > 0) {
            val withControls = safeHeight - controlsHeightPx - gapPx
            if (withControls > 0 && actual > withControls) {
                actual = withControls
                reason = "insufficient_space_for_external_controls"
            }
        }
        return ExpandedHeightChoice(actual.coerceAtLeast(0), reason)
    }

    fun initialAnchor(
        position: Int,
        captionWidth: Int,
        captionHeight: Int,
        safe: ScreenRect,
        topMarginPx: Int,
        bottomMarginPx: Int
    ): OverlayAnchor {
        val centerX = safe.centerX
        val centerY = when (position) {
            0 -> safe.top + topMarginPx + captionHeight / 2.0
            1 -> safe.centerY
            else -> safe.bottom - bottomMarginPx - captionHeight / 2.0
        }
        return anchorFromCenter(centerX, centerY, safe)
    }

    fun anchorFromCenter(centerX: Double, centerY: Double, safe: ScreenRect): OverlayAnchor =
        OverlayAnchor(
            ((centerX - safe.left) / safe.width).coerceIn(0.0, 1.0),
            ((centerY - safe.top) / safe.height).coerceIn(0.0, 1.0)
        )

    fun anchorFromRect(rect: ScreenRect, safe: ScreenRect): OverlayAnchor =
        anchorFromCenter(rect.centerX, rect.centerY, safe)

    /** 兼容等宽方形按键的旧调用；实际窗口层应使用下面的可变宽高 `layoutControls`。 */
    fun layout(
        display: DisplayGeometry,
        anchor: OverlayAnchor,
        captionWidth: Int,
        captionHeight: Int,
        buttonKinds: List<ButtonKind>,
        buttonTouchPx: Int,
        gapPx: Int
    ): OverlayFrame = layoutControls(
        display, anchor, captionWidth, captionHeight,
        buttonKinds.map { ControlSpec(it, buttonTouchPx, buttonTouchPx) }, gapPx
    )

    /**
     * 单个控件排优先放在上部窗下方、下部窗上方；空间不足换边、外部换行/分列。
     * 仍放不下时按 READ_STATUS → MOVE → RETURN_LIVE 顺序降级（优先保留回到实时/放大），
     * 返回的所有 slot 都保证在安全区内且与主窗不相交；被降级时 `controlsFit=false`。
     */
    fun layoutControls(
        display: DisplayGeometry,
        anchor: OverlayAnchor,
        captionWidth: Int,
        captionHeight: Int,
        controls: List<ControlSpec>,
        gapPx: Int
    ): OverlayFrame {
        val safe = display.safe
        val gap = gapPx.coerceAtLeast(0)
        val width = captionWidth.coerceIn(0, safe.width)
        val height = captionHeight.coerceIn(0, safe.height)
        val centerX = safe.left + anchor.x.coerceIn(0.0, 1.0) * safe.width
        val desiredTop = (safe.top + anchor.y.coerceIn(0.0, 1.0) * safe.height) - height / 2.0
        val left = (centerX - width / 2.0).roundToLong()
            .coerceIn(safe.left.toLong(), (safe.right - width).toLong()).toInt()
        val top = desiredTop.roundToLong()
            .coerceIn(safe.top.toLong(), (safe.bottom - height).toLong()).toInt()
        val caption = ScreenRect(left, top, left + width, top + height)
        val upper = upperZone(display, top, height)
        if (controls.isEmpty()) {
            return OverlayFrame(caption, emptyList(), false, true, upper)
        }
        val normalized = controls.map {
            ControlSpec(it.kind, it.width.coerceAtLeast(1), it.height.coerceAtLeast(1))
        }
        val degraded = normalized.toMutableList()
        var dropped = false
        val dropOrder = listOf(ButtonKind.READ_STATUS, ButtonKind.MOVE, ButtonKind.RETURN_LIVE)
        while (true) {
            place(degraded, gap, safe, caption, upper)?.let { layout ->
                return OverlayFrame(caption, layout.slots, layout.above, !dropped, upper)
            }
            val removal = dropOrder.map { kind -> degraded.indexOfFirst { it.kind == kind } }
                .firstOrNull { it >= 0 } ?: break
            degraded.removeAt(removal)
            dropped = true
            if (degraded.isEmpty()) break
        }
        return OverlayFrame(caption, emptyList(), false, false, upper)
    }

    private data class PlaceResult(val slots: List<ButtonSlot>, val above: Boolean)

    private fun place(
        controls: List<ControlSpec>,
        gap: Int,
        safe: ScreenRect,
        caption: ScreenRect,
        upper: Boolean
    ): PlaceResult? {
        if (controls.isEmpty()) return PlaceResult(emptyList(), false)
        if (controls.any { it.width > safe.width || it.height > safe.height }) return null
        // 先按自然顺序贪心装入各行；一行放不下才换行/分列，任何单个控件都不拆开。
        data class Row(val items: List<ControlSpec>, val width: Int, val height: Int)
        val rows = mutableListOf<Row>()
        var current = mutableListOf<ControlSpec>()
        var rowWidth = 0
        var rowHeight = 0
        for (control in controls) {
            val extra = if (current.isEmpty()) control.width else gap + control.width
            if (current.isNotEmpty() && rowWidth + extra > safe.width) {
                rows += Row(current, rowWidth, rowHeight)
                current = mutableListOf()
                rowWidth = 0
                rowHeight = 0
            }
            current += control
            rowWidth += if (current.size == 1) control.width else gap + control.width
            rowHeight = maxOf(rowHeight, control.height)
        }
        if (current.isNotEmpty()) rows += Row(current, rowWidth, rowHeight)
        if (rows.any { it.width > safe.width }) return null
        val totalHeight = rows.sumOf { it.height } + gap * (rows.size - 1)
        val spaceAbove = caption.top - safe.top - gap
        val spaceBelow = safe.bottom - caption.bottom - gap
        val primaryAbove = !upper
        val above = when {
            primaryAbove && totalHeight <= spaceAbove -> true
            !primaryAbove && totalHeight <= spaceBelow -> false
            totalHeight <= spaceAbove -> true
            totalHeight <= spaceBelow -> false
            else -> return null
        }
        if (totalHeight > (if (above) spaceAbove else spaceBelow)) return null
        val slots = ArrayList<ButtonSlot>(controls.size)
        var cursorY = if (above) caption.top - gap else caption.bottom + gap
        for (index in rows.indices) {
            val row = rows[index]
            val rowTop = if (above) cursorY - row.height else cursorY
            val rowLeft = caption.left.coerceIn(safe.left, safe.right - row.width)
            var x = rowLeft
            for (control in row.items) {
                val y = rowTop + (row.height - control.height) / 2
                val rect = ScreenRect(x, y, x + control.width, y + control.height)
                if (rect.left < safe.left || rect.top < safe.top ||
                    rect.right > safe.right || rect.bottom > safe.bottom || rect.intersects(caption)
                ) return null
                slots += ButtonSlot(control.kind, rect)
                x += control.width + gap
            }
            cursorY = if (above) rowTop - gap else rowTop + row.height + gap
        }
        if (slots.any { it.rect.intersects(caption) }) return null
        return PlaceResult(slots, above)
    }

    private fun upperZone(display: DisplayGeometry, top: Int, height: Int): Boolean =
        3L * (2L * top + height - 2L * display.bounds.top) < 2L * display.bounds.height
}
