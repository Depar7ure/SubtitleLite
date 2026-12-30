package com.harness.subtitlelite

import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class AdaptiveOverlayBounds(
    val width: Int,
    val height: Int,
    val alpha: Float,
    val idle: Boolean
)

/** 用户明确设置高度时，有字主窗窗口像素高度的可选范围（已含窗口上下内边距）。 */
internal data class AdaptiveHeightRange(val minimum: Int, val maximum: Int) {
    init {
        require(minimum > 0 && maximum >= minimum) { "invalid height range" }
    }

    val span: Int get() = maximum - minimum
}

/**
 * 收起态自适应悬浮窗的纯尺寸策略。宽高均按主窗像素计算：
 * 无字目标 2085×100、低 Alpha；有字按实际文本宽度/换行高度增长并提高 Alpha。
 * 宽最多 2085 且不能超过安全区；旧版/自动高度竖屏上限 695、横屏上限 316。
 * heightProgress 指定的是上限而非填满高度，双语至少允许原译各一行，实际高度只计已出现的行。
 */
internal object AdaptiveOverlaySizing {
    const val TARGET_WIDTH_PX = 2085
    const val IDLE_HEIGHT_PX = 100
    const val PORTRAIT_MAX_HEIGHT_PX = 695
    const val LANDSCAPE_MAX_HEIGHT_PX = 316
    const val IDLE_ALPHA = 0.10f
    const val HEIGHT_PROGRESS_MAX = 1000

    fun isLandscape(bounds: ScreenRect): Boolean = bounds.width > bounds.height

    private fun scaled(base: Int, percent: Int): Int {
        val p = OverlayStyleRules.clampPercent(percent)
        return ((base.toLong() * p + 50L) / 100L).toInt().coerceAtLeast(1)
    }

    fun scaledIdleHeight(percent: Int = 100): Int = maxOf(64, scaled(IDLE_HEIGHT_PX, percent))

    fun heightLimit(bounds: ScreenRect, heightPercent: Int = 100): Int =
        scaled(if (isLandscape(bounds)) LANDSCAPE_MAX_HEIGHT_PX else PORTRAIT_MAX_HEIGHT_PX, heightPercent)

    fun widthLimit(safeWidth: Int, widthPercent: Int = 100): Int =
        minOf(scaled(TARGET_WIDTH_PX, widthPercent), safeWidth.coerceAtLeast(1))

    fun idle(safe: ScreenRect, bounds: ScreenRect, widthPercent: Int = 100, heightPercent: Int = 100): AdaptiveOverlayBounds {
        val width = widthLimit(safe.width, widthPercent)
        val height = minOf(scaledIdleHeight(heightPercent), safe.height)
        return AdaptiveOverlayBounds(width, height, IDLE_ALPHA, idle = true)
    }

    fun activeWidth(
        safeWidth: Int,
        naturalTextWidthPx: Float,
        horizontalPaddingPx: Int,
        minWindowWidthPx: Int,
        widthPercent: Int = 100
    ): Int {
        val limit = widthLimit(safeWidth, widthPercent)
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
        minWindowHeightPx: Int = 1,
        heightPercent: Int = 100
    ): Int {
        val limit = minOf(heightLimit(bounds, heightPercent), safe.height)
        val floor = minOf(minWindowHeightPx.coerceAtLeast(1), limit)
        return (contentHeightPx.coerceAtLeast(0) + verticalPaddingPx.coerceAtLeast(0))
            .coerceIn(floor, limit)
    }

    fun alpha(idle: Boolean, configuredAlpha: Float, maxTouchAlpha: Float): Float {
        if (idle) return IDLE_ALPHA
        val allowed = maxTouchAlpha.coerceAtMost(0.78f)
        return maxOf(configuredAlpha, IDLE_ALPHA + 0.20f).coerceAtMost(allowed)
    }

    /**
     * 当前字体一行原文/译文字形高度加上行距、内部留白所需的最小视口高度。
     * 双语时译文再占一行，隐藏译文不为空行留白。返回四舍五入后的像素值。
     */
    fun requiredViewportHeight(
        sourceLineHeightPx: Float,
        translationLineHeightPx: Float,
        showTranslation: Boolean,
        lineGapPx: Float,
        innerInsetPx: Float
    ): Int {
        val lines = sourceLineHeightPx.coerceAtLeast(0f) +
            if (showTranslation) translationLineHeightPx.coerceAtLeast(0f) + lineGapPx.coerceAtLeast(0f) else 0f
        return (lines + innerInsetPx.coerceAtLeast(0f)).roundToInt().coerceAtLeast(1)
    }

    /**
     * 新高度范围：下限是当前字体与译文显隐下两行不裁字所需窗口高度（视口需求 + 窗口垂直内边距），
     * 上限是 min(安全区高度, 窗口高度/2)。极小窗口两者都夹到可用上限，不会超过安全区或半屏。
     */
    fun heightRange(
        bounds: ScreenRect,
        safe: ScreenRect,
        requiredViewportHeightPx: Int,
        verticalPaddingPx: Int = 0
    ): AdaptiveHeightRange {
        val safeHeight = safe.height.coerceAtLeast(1)
        val half = (bounds.height / 2).coerceAtLeast(1)
        val limit = minOf(safeHeight, half).coerceAtLeast(1)
        val required = (requiredViewportHeightPx.coerceAtLeast(1).toLong() +
            verticalPaddingPx.coerceAtLeast(0).toLong()).coerceAtMost(limit.toLong()).toInt().coerceAtLeast(1)
        return AdaptiveHeightRange(required, limit)
    }

    /** 0..1000 连续线性插值：0=当前内容所需高度，1000=半屏/安全区上限；越界夹取。 */
    fun resolveHeight(progress: Int, range: AdaptiveHeightRange): Int {
        val p = progress.coerceIn(0, HEIGHT_PROGRESS_MAX)
        val span = (range.maximum - range.minimum).toLong().coerceAtLeast(0L)
        val offset = (span * p + HEIGHT_PROGRESS_MAX / 2) / HEIGHT_PROGRESS_MAX
        return range.minimum + offset.toInt()
    }

    /** 把像素高度映射回 0..1000 进度（自动模式滑块回显）；零跨度时固定 0。 */
    fun progressForHeight(heightPx: Int, range: AdaptiveHeightRange): Int {
        val span = range.maximum - range.minimum
        if (span <= 0) return 0
        val offset = (heightPx.toLong() - range.minimum.toLong()).coerceIn(0L, span.toLong())
        return ((offset * HEIGHT_PROGRESS_MAX + span / 2) / span).toInt().coerceIn(0, HEIGHT_PROGRESS_MAX)
    }

    fun compactCap(bounds: ScreenRect, range: AdaptiveHeightRange, visual: OverlayVisualStyle): Int =
        visual.heightProgress?.let { resolveHeight(it, range) }
            ?: heightLimit(bounds, visual.heightPercent).coerceIn(range.minimum, range.maximum)
}
