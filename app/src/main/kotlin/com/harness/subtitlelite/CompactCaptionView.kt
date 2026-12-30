package com.harness.subtitlelite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import android.widget.OverScroller
import kotlin.math.roundToInt

internal data class CompactCaptionItem(
    val key: String,
    val source: String,
    val translation: String?,
    val draft: Boolean
)

internal data class AdaptiveCaptionViewport(val width: Int, val height: Int)

/**
 * 实时使用逐行底色和实测行高。横滑后才进入跨句连续横向阅读，原始文本和锚点不受断行影响。
 */
internal class CompactCaptionView(context: Context) : View(context) {
    private val sourcePaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val targetPaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(170, 255, 227)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val draftPaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(170, 255, 227)
        typeface = Typeface.create("sans-serif-medium", Typeface.ITALIC)
    }
    private val state = CompactViewportState(1f, dp(12))
    private val scroller = OverScroller(context)
    private var items: List<CompactCaptionItem> = emptyList()
    private val spacing = OverlayCaptionMeasure.spacing(resources.displayMetrics)
    private val insetX = dp(7).roundToInt()
    private val strip = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1) }
    private var sourceMetricsHeight = 0
    private var targetMetricsHeight = 0
    private var contentHeight = 0
    private data class Row(val layout: StaticLayout, val line: Int, val y: Int, val height: Int)
    private val rows = mutableListOf<Row>()
    private var adaptiveMaxWidth = -1
    private var adaptiveMaxHeight = -1
    private var adaptiveHardLimit = -1
    private var adaptiveResult: AdaptiveCaptionViewport? = null
    private var lastSource: CaptionTextStyle? = null
    private var lastTranslation: CaptionTextStyle? = null
    private var lastShowTranslation = false
    var onReadingChanged: ((Boolean) -> Unit)? = null
    var onReturnedLive: (() -> Unit)? = null

    init {
        isClickable = false
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "连续字幕，可左右滑动查看原文与译文"
    }

    private fun dp(value: Int): Float = value * resources.displayMetrics.density

    fun setStripColors(colors: OverlayColors, visual: OverlayVisualStyle) {
        strip.color = if (visual.lightStrips) OverlayCaptionMeasure.LIGHT_STRIP else colors.panelBottom
        rim.color = if (visual.glass && !visual.lightStrips) colors.stroke else Color.TRANSPARENT
        for (paint in listOf(sourcePaint, targetPaint, draftPaint)) {
            paint.setShadowLayer(dp(1), 0f, dp(1) * 0.4f, 0xD0000000.toInt())
        }
        invalidate()
    }

    fun bind(
        items: List<CompactCaptionItem>,
        source: CaptionTextStyle,
        translation: CaptionTextStyle,
        sourceTypeface: Typeface,
        translationTypeface: Typeface,
        showTranslation: Boolean
    ) {
        val sourceSize = OverlayCaptionMeasure.textSizePx(source.fontSp, resources.displayMetrics)
        val targetSize = OverlayCaptionMeasure.textSizePx(translation.fontSp, resources.displayMetrics)
        if (this.items == items && lastSource == source && lastTranslation == translation &&
            lastShowTranslation == showTranslation && sourcePaint.textSize == sourceSize &&
            targetPaint.textSize == targetSize && sourcePaint.typeface == sourceTypeface &&
            targetPaint.typeface == translationTypeface) return
        this.items = items
        adaptiveResult = null
        lastSource = source
        lastTranslation = translation
        lastShowTranslation = showTranslation
        sourcePaint.textSize = sourceSize
        targetPaint.textSize = targetSize
        draftPaint.textSize = targetPaint.textSize
        sourcePaint.color = source.colorArgb
        targetPaint.color = translation.colorArgb
        draftPaint.color = translation.colorArgb
        sourcePaint.typeface = sourceTypeface
        targetPaint.typeface = translationTypeface
        draftPaint.typeface = Typeface.create(translationTypeface, Typeface.ITALIC)
        val available = (width - 2 * insetX).coerceAtLeast(1).toFloat()
        state.resize(available)
        val measured = items.map { item ->
            val target = if (showTranslation) item.translation.orEmpty() else ""
            CompactBlock(
                key = item.key,
                sourceWidth = sourcePaint.measureText(item.source),
                targetWidth = (if (item.draft) draftPaint else targetPaint).measureText(target)
            )
        }
        state.update(measured)
        val fm = sourcePaint.fontMetricsInt
        sourceMetricsHeight = fm.descent - fm.ascent
        val tm = targetPaint.fontMetricsInt
        targetMetricsHeight = tm.descent - tm.ascent
        contentDescription = if (items.isEmpty()) "连续字幕" else buildString {
            append("连续字幕：")
            items.lastOrNull()?.let {
                append(it.source)
                if (showTranslation) it.translation?.let { value -> append("，译文 "); append(value) }
            }
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        state.resize((w - 2 * insetX).coerceAtLeast(1).toFloat())
    }

    /**
     * View.getDefaultSize 会把 AT_MOST 直接当作 specSize，导致根布局处于 wrap_content
     * 测量时本视图占满整个安全区高度。这里只按两行字体高度取内容值，上限才用父约束。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSizeAndState(suggestedMinimumWidth, widthMeasureSpec, 0),
            resolveSizeAndState(contentHeight, heightMeasureSpec, 0)
        )
    }

    private fun setHeightPx(px: Int) {
        if (contentHeight != px) {
            contentHeight = px
            requestLayout()
        }
    }

    /** 仅用于计算滑杆允许的上限，不能拿它给未到达的译文占位。 */
    fun requiredViewportHeight(): Int = spacing.required(sourceMetricsHeight,
        if (lastShowTranslation) targetMetricsHeight else 0)

    fun singleRowHeight(): Int = spacing.required(sourceMetricsHeight)

    fun readFrom(entry: CaptionEntry) {
        stopFling()
        state.readFrom(CaptionDisplaySelector.entryKey(entry))
        invalidate()
    }

    fun prepareHorizontal(viewportWidth: Int, viewportHeight: Int) {
        if (rows.isEmpty() && contentHeight == viewportHeight && width == viewportWidth) return
        rows.clear()
        adaptiveResult = null
        setHeightPx(viewportHeight.coerceAtLeast(1))
        state.resize((viewportWidth - 2 * insetX).coerceAtLeast(1).toFloat())
        invalidate()
    }

    /** 一种语言只建一个布局。行高取实际 fallback 字体排版结果，行距和底色由同一份行表决定。 */
    fun prepareAdaptive(maxW: Int, maxH: Int, hardLimit: Int): AdaptiveCaptionViewport {
        if (adaptiveMaxWidth == maxW && adaptiveMaxHeight == maxH && adaptiveHardLimit == hardLimit)
            adaptiveResult?.let { return it }
        rows.clear()
        val latest = items.lastOrNull()
        val measured = state.blocks().lastOrNull()
        val desiredWidth = AdaptiveOverlaySizing.activeWidth(maxW,
            maxOf(measured?.sourceWidth ?: 0f, measured?.targetWidth ?: 0f), 2 * insetX, dp(160).roundToInt())
        val textWidth = (desiredWidth - 2 * insetX).coerceAtLeast(1)
        val source = layoutLines(latest?.source, sourcePaint, textWidth)
        val target = layoutLines(latest?.takeIf { lastShowTranslation }?.translation,
            if (latest?.draft == true) draftPaint else targetPaint, textWidth)
        fun heights(layout: StaticLayout?) = if (layout == null) emptyList() else
            List(layout.lineCount) { layout.getLineBottom(it) - layout.getLineTop(it) }
        val sourceHeights = heights(source)
        val targetHeights = heights(target)
        val selection = spacing.fit(sourceHeights, targetHeights, maxH, hardLimit)
        var y = 0
        fun append(layout: StaticLayout?, heights: List<Int>, count: Int) {
            if (layout == null) return
            val first = layout.lineCount - count
            for (i in first until layout.lineCount) {
                if (y > 0) y += if (i == first) spacing.groupGap else spacing.rowGap
                val h = heights[i] + 2 * spacing.inset
                rows += Row(layout, i, y, h)
                y += h
            }
        }
        append(source, sourceHeights, selection.source)
        append(target, targetHeights, selection.target)
        setHeightPx(selection.height)
        adaptiveMaxWidth = maxW
        adaptiveMaxHeight = maxH
        adaptiveHardLimit = hardLimit
        invalidate()
        return AdaptiveCaptionViewport(desiredWidth, selection.height).also { adaptiveResult = it }
    }

    private fun layoutLines(text: String?, paint: TextPaint, width: Int): StaticLayout? {
        if (text.isNullOrBlank()) return null
        val wrapped = CaptionLineBreaker.lines(text, width) { start, end -> paint.measureText(text, start, end) }
            .joinToString("\n")
        return StaticLayout.Builder.obtain(wrapped, 0, wrapped.length, paint, width)
            .setIncludePad(false).setUseLineSpacingFromFallbacks(true)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .build()
    }

    fun beginUserScroll(deltaX: Float) {
        scroller.forceFinished(true)
        val wasFollowing = state.following
        state.beginUserScroll()
        state.scrollBy(deltaX)
        if (wasFollowing) onReadingChanged?.invoke(false)
        postInvalidateOnAnimation()
    }

    fun scrollBy(deltaX: Float) {
        scroller.forceFinished(true)
        state.scrollBy(deltaX)
        postInvalidateOnAnimation()
    }

    fun endUserScroll(velocityX: Float) {
        state.endUserScroll()
        if (state.following) {
            onReturnedLive?.invoke()
            postInvalidateOnAnimation()
            return
        }
        val max = state.maximum.roundToInt()
        if (max > 0 && kotlin.math.abs(velocityX) > dp(40)) {
            scroller.fling(state.offset.roundToInt(), 0, (-velocityX).roundToInt(), 0, 0, max, 0, 0)
            postInvalidateOnAnimation()
        }
    }

    fun cancelUserScroll() {
        scroller.forceFinished(true)
        state.cancelUserScroll()
        postInvalidateOnAnimation()
    }

    fun stopFling() {
        if (!scroller.isFinished) {
            scroller.forceFinished(true)
            postInvalidateOnAnimation()
        }
    }

    fun returnLive() {
        scroller.forceFinished(true)
        state.returnLive()
        postInvalidateOnAnimation()
    }

    fun advanceSmooth(): Boolean {
        scroller.forceFinished(true)
        val target = state.nextSegmentStart() ?: return false
        val wasFollowing = state.following
        state.beginUserScroll()
        if (wasFollowing) onReadingChanged?.invoke(false)
        scroller.startScroll(state.offset.roundToInt(), 0,
            (target - state.offset).roundToInt(), 0, 180)
        postInvalidateOnAnimation()
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val next = scroller.currX.toFloat()
            state.scrollBy(state.offset - next)
            postInvalidateOnAnimation()
        }
    }

    private fun drawStrip(canvas: Canvas, y: Int, h: Int) {
        val r = minOf(dp(7), h * 0.3f)
        canvas.drawRoundRect(0f, y.toFloat(), width.toFloat(), (y + h).toFloat(), r, r, strip)
        if (rim.color != Color.TRANSPARENT) {
            val d = rim.strokeWidth / 2
            canvas.drawRoundRect(d, y + d, width - d, y + h - d, r, r, rim)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (items.isEmpty()) return
        if (rows.isNotEmpty()) {
            for (row in rows) {
                drawStrip(canvas, row.y, row.height)
                canvas.save()
                val top = row.y + spacing.inset
                canvas.clipRect(0, top, width, row.y + row.height - spacing.inset)
                canvas.translate(insetX.toFloat(), (top - row.layout.getLineTop(row.line)).toFloat())
                row.layout.draw(canvas)
                canvas.restore()
            }
            return
        }
        val placements = state.placements()
        val secondTop = singleRowHeight() + spacing.groupGap
        drawStrip(canvas, 0, singleRowHeight())
        if (lastShowTranslation && placements.any { !items[it.index].translation.isNullOrBlank() }) {
            drawStrip(canvas, secondTop, spacing.required(targetMetricsHeight))
        }
        canvas.save()
        canvas.clipRect(insetX, 0, width - insetX, height)
        val firstBaseline = spacing.inset - sourcePaint.fontMetrics.ascent
        for (placement in placements) {
            val item = items.getOrNull(placement.index) ?: continue
            val left = insetX.toFloat()
            canvas.drawText(item.source, left + placement.sourceX, firstBaseline, sourcePaint)
            if (lastShowTranslation && !item.translation.isNullOrBlank()) {
                val paint = if (item.draft) draftPaint else targetPaint
                val secondBaseline = secondTop + spacing.inset - paint.fontMetrics.ascent
                canvas.drawText(item.translation, left + placement.targetX, secondBaseline, paint)
            }
        }
        canvas.restore()
    }
}
