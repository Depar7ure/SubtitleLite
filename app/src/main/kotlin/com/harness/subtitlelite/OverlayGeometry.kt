package com.harness.subtitlelite

import kotlin.math.abs
import kotlin.math.roundToLong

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

internal enum class ButtonKind { MOVE, EXPAND }

internal data class ButtonSlot(val kind: ButtonKind, val rect: ScreenRect)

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
 * 只做像素坐标计算，不访问 Android 类：屏幕左上为原点，几何范围由调用方从系统
 * 显示器边界和插入量读出；窗口布局偏移在窗口层用同一几何原点换算，避免重复扣边距。
 */
internal object OverlayGeometry {
    /** round(2H/5)，四舍五入到最近整数像素。 */
    fun expandedHeight(displayHeight: Int): Int {
        require(displayHeight >= 0)
        return ((2L * displayHeight + 2L) / 5L).toInt()
    }

    data class ExpandedHeightChoice(val height: Int, val clampReason: String?)

    /**
     * 常规屏幕直接取 round(2H/5)。只有安全区或容纳外部圆键的极小空间不够时才限高，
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

    /**
     * 按锚点与测量尺寸算出主窗和每个独立圆键的屏幕矩形。
     * 静默入口仍用同一锚点与假设的收起尺寸算出唯一放大键的位置，但界面不挂载主窗。
     */
    fun layout(
        display: DisplayGeometry,
        anchor: OverlayAnchor,
        captionWidth: Int,
        captionHeight: Int,
        buttonKinds: List<ButtonKind>,
        buttonTouchPx: Int,
        gapPx: Int
    ): OverlayFrame {
        val safe = display.safe
        val width = captionWidth.coerceIn(0, safe.width)
        val height = captionHeight.coerceIn(0, safe.height)
        val centerX = safe.left + anchor.x.coerceIn(0.0, 1.0) * safe.width
        val desiredTop = (safe.top + anchor.y.coerceIn(0.0, 1.0) * safe.height) - height / 2.0
        val left = (centerX - width / 2.0).roundToLong()
            .coerceIn(safe.left.toLong(), (safe.right - width).toLong()).toInt()
        val hasButtons = buttonKinds.isNotEmpty()
        val rowHeight = if (hasButtons) buttonTouchPx else 0
        val rowWidth = if (hasButtons) buttonTouchPx * buttonKinds.size + gapPx * (buttonKinds.size - 1) else 0
        val fit = rowWidth <= safe.width

        var chosenTop = desiredTop.roundToLong()
        var above = false
        var controlsFit = fit
        if (hasButtons) {
            val upperMaxTop = floorDiv(2L * display.bounds.height + 6L * display.bounds.top - 3L * height - 1L, 6L)
            val lowerMinTop = ceilDiv(2L * display.bounds.height + 6L * display.bounds.top - 3L * height, 6L)
            val belowLo = safe.top.toLong()
            val belowHi = minOf((safe.bottom - height - gapPx - rowHeight).toLong(), upperMaxTop)
            val aboveLo = maxOf((safe.top + gapPx + rowHeight).toLong(), lowerMinTop)
            val aboveHi = (safe.bottom - height).toLong()
            data class Candidate(val top: Long, val above: Boolean, val distance: Double)
            val candidates = mutableListOf<Candidate>()
            if (belowLo <= belowHi) {
                val top = desiredTop.roundToLong().coerceIn(belowLo, belowHi)
                candidates += Candidate(top, false, abs(top + height / 2.0 - (safe.top + anchor.y.coerceIn(0.0, 1.0) * safe.height)))
            }
            if (aboveLo <= aboveHi) {
                val top = desiredTop.roundToLong().coerceIn(aboveLo, aboveHi)
                candidates += Candidate(top, true, abs(top + height / 2.0 - (safe.top + anchor.y.coerceIn(0.0, 1.0) * safe.height)))
            }
            if (candidates.isNotEmpty()) {
                val best = candidates.minWithOrNull(compareBy<Candidate> { it.distance }.thenByDescending { it.above })
                chosenTop = best!!.top
                above = best.above
            } else {
                controlsFit = false
                chosenTop = desiredTop.roundToLong().coerceIn(safe.top.toLong(), (safe.bottom - height).toLong())
                above = upperZone(display, chosenTop.toInt(), height).not()
            }
        } else {
            chosenTop = desiredTop.roundToLong().coerceIn(safe.top.toLong(), (safe.bottom - height).toLong())
        }
        val top = chosenTop.toInt()
        val caption = ScreenRect(left, top, left + width, top + height)
        val upper = upperZone(display, top, height)
        if (!hasButtons) {
            return OverlayFrame(caption, emptyList(), false, true, upper)
        }
        val rowLeft: Int
        if (rowWidth <= safe.width) {
            rowLeft = caption.left.coerceIn(safe.left, safe.right - rowWidth)
        } else {
            rowLeft = safe.left
            controlsFit = false
        }
        val rowTop = if (above) caption.top - gapPx - rowHeight else caption.bottom + gapPx
        val buttons = buttonKinds.mapIndexed { index, kind ->
            val x = rowLeft + index * (buttonTouchPx + gapPx)
            ButtonSlot(kind, ScreenRect(x, rowTop, x + buttonTouchPx, rowTop + rowHeight))
        }
        if (buttons.any { it.rect.left < safe.left || it.rect.top < safe.top || it.rect.right > safe.right || it.rect.bottom > safe.bottom }) {
            controlsFit = false
        }
        if (buttons.any { it.rect.intersects(caption) }) controlsFit = false
        return OverlayFrame(caption, buttons, above, controlsFit, upper)
    }

    private fun upperZone(display: DisplayGeometry, top: Int, height: Int): Boolean =
        3L * (2L * top + height - 2L * display.bounds.top) < 2L * display.bounds.height

    private fun floorDiv(value: Long, divisor: Long): Long {
        var quotient = value / divisor
        val remainder = value % divisor
        if (remainder != 0L && ((remainder < 0) != (divisor < 0))) quotient--
        return quotient
    }

    private fun ceilDiv(value: Long, divisor: Long): Long = -floorDiv(-value, divisor)
}
