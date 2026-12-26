package com.harness.subtitlelite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.widget.OverScroller
import kotlin.math.roundToInt

internal data class CompactCaptionItem(
    val key: String,
    val source: String,
    val translation: String?,
    val draft: Boolean
)

internal data class AdaptiveCaptionViewport(
    val width: Int,
    val height: Int,
    val wrapped: Boolean
)

/**
 * 两行、可停在任意字词处的连续横向阅读区。宽度来自 Paint 对当前字体的真实测量；
 * 视口裁剪只发生在 Canvas 绘制，不在正文上设置 ellipsize。惯性由 OverScroller 按显示帧推进。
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
    private var sourceMetricsHeight = 0f
    private var targetMetricsHeight = 0f
    private var contentHeight = 0
    private var wrappedSource: StaticLayout? = null
    private var wrappedTarget: StaticLayout? = null
    private var isWrapped = false
    private var adaptiveItems: List<CompactCaptionItem>? = null
    private var adaptiveSource: CaptionTextStyle? = null
    private var adaptiveTranslation: CaptionTextStyle? = null
    private var adaptiveShowTranslation = false
    private var adaptiveMaxWidth = -1
    private var adaptiveMaxHeight = -1
    private var adaptiveMinHeight = -1
    private var adaptiveMinWidth = -1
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

    val following: Boolean get() = state.following

    fun bind(
        items: List<CompactCaptionItem>,
        source: CaptionTextStyle,
        translation: CaptionTextStyle,
        sourceTypeface: Typeface,
        translationTypeface: Typeface,
        showTranslation: Boolean
    ) {
        if (this.items == items && lastSource == source && lastTranslation == translation &&
            lastShowTranslation == showTranslation && width > 0) return
        this.items = items
        adaptiveItems = null
        adaptiveResult = null
        lastSource = source
        lastTranslation = translation
        lastShowTranslation = showTranslation
        sourcePaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, source.fontSp.toFloat(), resources.displayMetrics
        )
        targetPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, translation.fontSp.toFloat(), resources.displayMetrics
        )
        draftPaint.textSize = targetPaint.textSize
        sourcePaint.color = source.colorArgb
        targetPaint.color = translation.colorArgb
        draftPaint.color = translation.colorArgb
        sourcePaint.typeface = sourceTypeface
        targetPaint.typeface = translationTypeface
        draftPaint.typeface = Typeface.create(translationTypeface, Typeface.ITALIC)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        state.resize(available)
        val measured = items.map { item ->
            val target = if (showTranslation) item.translation.orEmpty() else ""
            CompactBlock(
                key = item.key,
                sourceWidth = sourcePaint.measureText(item.source),
                targetWidth = targetPaint.measureText(target)
            )
        }
        state.update(measured)
        val fm = sourcePaint.fontMetrics
        sourceMetricsHeight = fm.descent - fm.ascent
        val tm = targetPaint.fontMetrics
        targetMetricsHeight = tm.descent - tm.ascent
        // 纯原文只占一行字体度量，不为不存在/被隐藏的译文行留空白或等待提示。
        val desiredHeight = (sourceMetricsHeight + if (showTranslation) targetMetricsHeight + dp(3) else 0f) +
            dp(8) + paddingTop + paddingBottom
        val measuredHeight = desiredHeight.roundToInt()
        contentHeight = measuredHeight
        if (minimumHeight != measuredHeight) minimumHeight = measuredHeight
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
        state.resize((w - paddingLeft - paddingRight).coerceAtLeast(1).toFloat())
    }

    /**
     * View.getDefaultSize 会把 AT_MOST 直接当作 specSize，导致根布局处于 wrap_content
     * 测量时本视图占满整个安全区高度。这里只按两行字体高度取内容值，上限才用父约束。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = maxOf(contentHeight, suggestedMinimumHeight)
        setMeasuredDimension(
            resolveSizeAndState(suggestedMinimumWidth, widthMeasureSpec, 0),
            resolveSizeAndState(desiredHeight, heightMeasureSpec, 0)
        )
    }

    /** 无字底板只保留可计算高度；窗口尺寸仍由外层自适应策略和屏幕安全区决定。 */
    fun prepareIdle(viewportHeight: Int) {
        wrappedSource = null
        wrappedTarget = null
        isWrapped = false
        adaptiveItems = null
        adaptiveResult = null
        contentHeight = viewportHeight.coerceAtLeast(1)
        if (minimumHeight != contentHeight) minimumHeight = contentHeight
        invalidate()
    }

    /** 手动回看时固定进入既有双行横向连续滚动，不因新文本改动并保持锚点。 */
    fun prepareHorizontal(viewportWidth: Int, viewportHeight: Int) {
        wrappedSource = null
        wrappedTarget = null
        isWrapped = false
        adaptiveItems = null
        adaptiveResult = null
        contentHeight = viewportHeight.coerceAtLeast(1)
        if (minimumHeight != contentHeight) minimumHeight = contentHeight
        state.resize((viewportWidth - paddingLeft - paddingRight).coerceAtLeast(1).toFloat())
        invalidate()
    }

    /**
     * 有字时按最新句实际字体宽度增长；短句只占所需宽度，长句在最大宽度内换行增高。
     * 若换行高度超过竖屏 695/横屏 316 上限，则退回既有双行横向连续滚动，不丢内容。
     */
    fun prepareAdaptive(
        maxViewportWidth: Int,
        maxViewportHeight: Int,
        minViewportHeight: Int,
        minViewportWidth: Int
    ): AdaptiveCaptionViewport {
        val maxW = maxViewportWidth.coerceAtLeast(1)
        val maxH = maxViewportHeight.coerceAtLeast(1)
        if (adaptiveResult != null && adaptiveItems == items &&
            adaptiveSource == lastSource && adaptiveTranslation == lastTranslation &&
            adaptiveShowTranslation == lastShowTranslation &&
            adaptiveMaxWidth == maxW && adaptiveMaxHeight == maxH &&
            adaptiveMinHeight == minViewportHeight && adaptiveMinWidth == minViewportWidth
        ) return adaptiveResult!!
        val latest = items.lastOrNull()
        val latestWidth = latest?.let { item ->
            val target = if (lastShowTranslation) item.translation.orEmpty() else ""
            maxOf(sourcePaint.measureText(item.source), targetPaint.measureText(target))
        } ?: 0f
        val minW = minOf(minViewportWidth.coerceAtLeast(1), maxW)
        val desiredWidth = AdaptiveOverlaySizing.activeWidth(maxW, latestWidth, 0, minW)
        val sourceLayout = if (latest != null) {
            staticLayout(latest.source, sourcePaint, desiredWidth)
        } else null
        val targetText = latest?.takeIf { lastShowTranslation }?.translation
        val targetLayout = if (latest != null && !targetText.isNullOrBlank()) {
            staticLayout(targetText, if (latest.draft) draftPaint else targetPaint, desiredWidth)
        } else null
        val rawWrappedHeight = paddingTop + paddingBottom + (sourceLayout?.height ?: 0) +
            if (targetLayout != null) dp(3).roundToInt() + targetLayout.height else 0
        val minH = minOf(minViewportHeight.coerceAtLeast(1), maxH)
        val result = if (latest != null && rawWrappedHeight <= maxH) {
            wrappedSource = sourceLayout
            wrappedTarget = targetLayout
            isWrapped = true
            val h = maxOf(rawWrappedHeight, minH)
            contentHeight = h
            AdaptiveCaptionViewport(desiredWidth, h, wrapped = true)
        } else {
            wrappedSource = null
            wrappedTarget = null
            isWrapped = false
            val fallbackHeight = (sourceMetricsHeight +
                (if (lastShowTranslation) targetMetricsHeight + dp(3) else 0f) + dp(8) +
                paddingTop + paddingBottom).roundToInt().coerceIn(minH, maxH)
            contentHeight = fallbackHeight
            AdaptiveCaptionViewport(maxW, fallbackHeight, wrapped = false)
        }
        if (minimumHeight != contentHeight) minimumHeight = contentHeight
        adaptiveItems = items
        adaptiveSource = lastSource
        adaptiveTranslation = lastTranslation
        adaptiveShowTranslation = lastShowTranslation
        adaptiveMaxWidth = maxW
        adaptiveMaxHeight = maxH
        adaptiveMinHeight = minViewportHeight
        adaptiveMinWidth = minViewportWidth
        adaptiveResult = result
        invalidate()
        return result
    }

    private fun staticLayout(text: String, paint: TextPaint, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setIncludePad(false)
            .setLineSpacing(dp(2), 1f)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .build()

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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val snapshot = state.blocks()
        if (snapshot.isEmpty() || items.isEmpty()) return
        canvas.save()
        canvas.clipRect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
        if (isWrapped) {
            val source = wrappedSource
            val target = wrappedTarget
            val wrappedHeight = (source?.height ?: 0) +
                if (target != null) dp(3).roundToInt() + target.height else 0
            val top = paddingTop + ((height - paddingTop - paddingBottom - wrappedHeight)
                .coerceAtLeast(0)) / 2f
            canvas.translate(paddingLeft.toFloat(), top)
            source?.draw(canvas)
            if (target != null) {
                canvas.translate(0f, (source?.height ?: 0) + dp(3))
                target.draw(canvas)
            }
            canvas.restore()
            return
        }
        val firstBaseline = paddingTop - sourcePaint.fontMetrics.ascent
        val secondBaseline = paddingTop + sourceMetricsHeight + dp(3) - targetPaint.fontMetrics.ascent
        for (placement in state.placements()) {
            val item = items.getOrNull(placement.index) ?: continue
            val left = paddingLeft.toFloat()
            canvas.drawText(item.source, left + placement.sourceX, firstBaseline, sourcePaint)
            if (lastShowTranslation && !item.translation.isNullOrBlank()) {
                val paint = if (item.draft) draftPaint else targetPaint
                canvas.drawText(item.translation, left + placement.targetX, secondBaseline, paint)
                if (item.draft) {
                    // 斜体与文字旁的细小预译标记同时提示可修订，终译到达时原位正交替换。
                }
            }
        }
        canvas.restore()
    }
}
