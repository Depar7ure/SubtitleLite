package com.harness.subtitlelite

import kotlin.math.ceil

internal data class AdaptiveOverlayBounds(
    val width: Int,
    val height: Int,
    val alpha: Float,
    val idle: Boolean
)

/**
 * 收起态自适应悬浮窗的纯尺寸策略。宽高均按主窗像素计算：
 * 无字目标 2085×100、低 Alpha；有字按实际文本宽度/换行高度增长并提高 Alpha。
 * 宽最多 2085 且不能超过安全区；竖屏高最多 695，横屏高最多 316。
 */
internal object AdaptiveOverlaySizing {
    const val TARGET_WIDTH_PX = 2085
    const val IDLE_HEIGHT_PX = 100
    const val PORTRAIT_MAX_HEIGHT_PX = 695
    const val LANDSCAPE_MAX_HEIGHT_PX = 316
    const val IDLE_ALPHA = 0.10f

    fun isLandscape(bounds: ScreenRect): Boolean = bounds.width > bounds.height

    fun heightLimit(bounds: ScreenRect): Int =
        if (isLandscape(bounds)) LANDSCAPE_MAX_HEIGHT_PX else PORTRAIT_MAX_HEIGHT_PX

    fun widthLimit(safeWidth: Int): Int = minOf(TARGET_WIDTH_PX, safeWidth.coerceAtLeast(1))

    fun idle(safe: ScreenRect, bounds: ScreenRect): AdaptiveOverlayBounds {
        val width = widthLimit(safe.width)
        val height = minOf(IDLE_HEIGHT_PX, safe.height)
        return AdaptiveOverlayBounds(width, height, IDLE_ALPHA, idle = true)
    }

    fun activeWidth(
        safeWidth: Int,
        naturalTextWidthPx: Float,
        horizontalPaddingPx: Int,
        minWindowWidthPx: Int
    ): Int {
        val limit = widthLimit(safeWidth)
        val desired = ceil(naturalTextWidthPx.coerceAtLeast(0f)).toInt() +
            horizontalPaddingPx.coerceAtLeast(0)
        val floor = minOf(minWindowWidthPx.coerceAtLeast(1), limit)
        return desired.coerceIn(floor, limit)
    }

    fun activeHeight(
        safe: ScreenRect,
        bounds: ScreenRect,
        contentHeightPx: Int,
        verticalPaddingPx: Int,
        minWindowHeightPx: Int = IDLE_HEIGHT_PX
    ): Int {
        val limit = minOf(heightLimit(bounds), safe.height)
        val floor = minOf(minWindowHeightPx.coerceAtLeast(1), limit)
        return (contentHeightPx.coerceAtLeast(0) + verticalPaddingPx.coerceAtLeast(0))
            .coerceIn(floor, limit)
    }

    fun alpha(idle: Boolean, configuredAlpha: Float, maxTouchAlpha: Float): Float {
        if (idle) return IDLE_ALPHA
        val allowed = maxTouchAlpha.coerceAtMost(0.78f)
        return maxOf(configuredAlpha, IDLE_ALPHA + 0.20f).coerceAtMost(allowed)
    }
}
