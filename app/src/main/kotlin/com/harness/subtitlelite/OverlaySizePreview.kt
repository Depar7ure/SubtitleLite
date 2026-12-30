package com.harness.subtitlelite

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.View
import android.view.WindowInsets
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 实窗与预览共用行内上下留白、行间距、原译组间距；外层不再叠加纵向留白。 */
internal object OverlayCaptionMeasure {
    const val LIGHT_STRIP = 0x550C1015
    fun dp(value: Int, metrics: DisplayMetrics): Int = (value * metrics.density).roundToInt()

    fun spacing(metrics: DisplayMetrics) = StripSpacing(dp(1, metrics), dp(4, metrics), dp(9, metrics))

    fun width(safeWidth: Int, percent: Int, metrics: DisplayMetrics): Int =
        AdaptiveOverlaySizing.widthLimit((safeWidth - dp(32, metrics)).coerceAtLeast(safeWidth / 2), percent)

    fun textSizePx(fontSp: Int, metrics: DisplayMetrics): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSp.toFloat(), metrics)

    fun lineHeightPx(typeface: Typeface, fontSp: Int, metrics: DisplayMetrics): Float {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        paint.typeface = typeface
        paint.textSize = textSizePx(fontSp, metrics)
        val fm = paint.fontMetricsInt
        return (fm.descent - fm.ascent).toFloat()
    }

    fun requiredViewportHeight(
        sourceLineHeightPx: Float,
        translationLineHeightPx: Float,
        showTranslation: Boolean,
        metrics: DisplayMetrics
    ): Int = spacing(metrics).required(
        sourceLineHeightPx.roundToInt(), if (showTranslation) translationLineHeightPx.roundToInt() else 0
    )
}

/** 样式框预览的显示几何：只读当前窗口/安全区，不需要也不检查悬浮窗授权。 */
internal object OverlayPreviewDisplay {
    @Suppress("DEPRECATION")
    fun geometry(activity: Activity): DisplayGeometry {
        val fallbackMetrics = activity.resources.displayMetrics
        val fallbackWidth = fallbackMetrics.widthPixels.coerceAtLeast(1)
        val fallbackHeight = fallbackMetrics.heightPixels.coerceAtLeast(1)
        val fallback = DisplayGeometry(
            ScreenRect(0, 0, fallbackWidth, fallbackHeight),
            ScreenRect(0, 0, fallbackWidth, fallbackHeight)
        )
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                val windowMetrics = activity.windowManager.maximumWindowMetrics
                val b = windowMetrics.bounds
                val bounds = ScreenRect(b.left, b.top, b.right, b.bottom)
                if (bounds.width <= 0 || bounds.height <= 0) {
                    fallback
                } else {
                    val insets = activity.window.decorView.rootWindowInsets?.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                    ) ?: windowMetrics.windowInsets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                    )
                    val safe = ScreenRect(
                        bounds.left + insets.left,
                        bounds.top + insets.top,
                        bounds.right - insets.right,
                        bounds.bottom - insets.bottom
                    )
                    if (safe.width > 0 && safe.height > 0) DisplayGeometry(bounds, safe)
                    else DisplayGeometry(bounds, bounds)
                }
            } else {
                val metrics = DisplayMetrics()
                activity.windowManager.defaultDisplay.getRealMetrics(metrics)
                val bounds = ScreenRect(0, 0, metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
                val root = activity.window.decorView.rootWindowInsets
                if (root == null) {
                    DisplayGeometry(bounds, bounds)
                } else {
                    val left = max(root.systemWindowInsetLeft, root.displayCutout?.safeInsetLeft ?: 0)
                    val top = max(root.systemWindowInsetTop, root.displayCutout?.safeInsetTop ?: 0)
                    val right = max(root.systemWindowInsetRight, root.displayCutout?.safeInsetRight ?: 0)
                    val bottom = max(root.systemWindowInsetBottom, root.displayCutout?.safeInsetBottom ?: 0)
                    val safe = ScreenRect(
                        bounds.left + left, bounds.top + top,
                        bounds.right - right, bounds.bottom - bottom
                    )
                    if (safe.width > 0 && safe.height > 0) DisplayGeometry(bounds, safe)
                    else DisplayGeometry(bounds, bounds)
                }
            }
        } catch (_: RuntimeException) {
            fallback
        }
    }
}

internal data class OverlaySizePreviewMetrics(
    val explicit: Boolean,
    val range: AdaptiveHeightRange,
    /** 显式或自动模式下允许增长到的高度，均非固定窗高。 */
    val resolvedHeightPx: Int,
    val autoMinHeightPx: Int,
    val widthPx: Int,
    val requiredWindowPx: Int
) {
    val previewMaxHeightPx: Int get() = resolvedHeightPx
}

/**
 * 样式框的屏幕缩略图：与真实主窗共用 AdaptiveOverlaySizing.heightRange/resolveHeight、
 * widthLimit/heightLimit 与 OverlayGeometry 排位；绘制缩略轮廓与当前字体/译文显隐的示意文字。
 * 纯本地绘制，取消对话框不写盘，不读取 OverlaySettings.allowed。
 */
internal class OverlaySizePreviewView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private var display: DisplayGeometry? = null
    private var visual: OverlayVisualStyle = OverlayVisualStyle.defaults
    private var showTranslation = false
    private var position = OverlaySettings.BOTTOM
    private var metrics: OverlaySizePreviewMetrics? = null
    private var sourceTypeface: Typeface = Typeface.DEFAULT
    private var translationTypeface: Typeface = Typeface.DEFAULT
    private var sourceLineHeight = 0f
    private var translationLineHeight = 0f
    private var cachedSourceFontKey: String? = null
    private var cachedTranslationFontKey: String? = null
    private var cachedSourceFontSp = -1
    private var cachedTranslationFontSp = -1
    private var cachedFontDensity = -1f
    private var cachedFontScaledDensity = -1f
    private var labelText = ""
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    @Suppress("DEPRECATION")
    fun update(
        display: DisplayGeometry,
        visual: OverlayVisualStyle,
        showTranslation: Boolean,
        position: Int
    ): OverlaySizePreviewMetrics {
        val dm = resources.displayMetrics
        val fontMetricsChanged = cachedFontDensity != dm.density || cachedFontScaledDensity != dm.scaledDensity ||
            this.visual.lightStrips != visual.lightStrips
        val sourceKey = OverlayStyleRules.sanitizeFontKey(visual.source.fontKey)
        val sourceSp = visual.source.fontSp
        if (fontMetricsChanged || cachedSourceFontKey != sourceKey || cachedSourceFontSp != sourceSp) {
            sourceTypeface = OverlayFonts.resolve(context, sourceKey, regular = visual.lightStrips)
            sourceLineHeight = OverlayCaptionMeasure.lineHeightPx(sourceTypeface, sourceSp, dm)
            cachedSourceFontKey = sourceKey
            cachedSourceFontSp = sourceSp
        }
        val translationKey = OverlayStyleRules.sanitizeFontKey(visual.translation.fontKey)
        val translationSp = visual.translation.fontSp
        if (fontMetricsChanged || cachedTranslationFontKey != translationKey || cachedTranslationFontSp != translationSp) {
            translationTypeface = OverlayFonts.resolve(context, translationKey, regular = visual.lightStrips)
            translationLineHeight = OverlayCaptionMeasure.lineHeightPx(translationTypeface, translationSp, dm)
            cachedTranslationFontKey = translationKey
            cachedTranslationFontSp = translationSp
        }
        cachedFontDensity = dm.density
        cachedFontScaledDensity = dm.scaledDensity
        val sourceLine = sourceLineHeight
        val translationLine = translationLineHeight
        val viewportRequired = OverlayCaptionMeasure.requiredViewportHeight(
            sourceLine, translationLine, showTranslation, dm
        )
        val range = AdaptiveOverlaySizing.heightRange(display.bounds, display.safe, viewportRequired)
        val requiredWindow = viewportRequired
        val autoMin = OverlayCaptionMeasure.requiredViewportHeight(sourceLine, translationLine, false, dm)
            .coerceAtMost(range.maximum)
        val width = OverlayCaptionMeasure.width(display.safe.width, visual.widthPercent, dm)
        val progress = visual.heightProgress
        val resolved = AdaptiveOverlaySizing.compactCap(display.bounds, range, visual)
        val next = OverlaySizePreviewMetrics(
            explicit = progress != null,
            range = range,
            resolvedHeightPx = resolved,
            autoMinHeightPx = autoMin,
            widthPx = width,
            requiredWindowPx = requiredWindow
        )
        this.display = display
        this.visual = visual
        this.showTranslation = showTranslation
        this.position = position
        this.metrics = next
        val where = when (position) {
            0 -> "顶部"
            1 -> "居中"
            else -> "底部"
        }
        contentDescription = if (next.explicit) {
            "屏幕缩略图：${where}浮窗，宽度最大 ${width}px，高度上限 ${resolved}px；" +
                "当前字体可调范围 ${range.minimum} 到 ${range.maximum}px。"
        } else {
            "屏幕缩略图：${where}浮窗，宽度最大 ${width}px；自动高度可用 ${autoMin} 到 ${resolved}px。"
        }
        labelText = when {
            autoMin == resolved -> "${autoMin} px"
            else -> "${autoMin}–${resolved} px"
        }
        invalidate()
        return next
    }

    /** 与真实收起态排位共用 initialAnchor/layoutControls；位置=顶部/居中/底部及上下原有留白。 */
    private fun captionRect(display: DisplayGeometry, width: Int, height: Int, position: Int): ScreenRect {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val topMargin = (22 * density).roundToInt()
        val bottomMargin = ((if (landscape) 32 else 64) * density).roundToInt()
        val anchor = OverlayGeometry.initialAnchor(position, width, height, display.safe, topMargin, bottomMargin)
        return OverlayGeometry.layoutControls(display, anchor, width, height, emptyList(), 0).caption
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val shownDisplay = display ?: return
        val shownMetrics = metrics ?: return
        val shownVisual = visual
        if (width <= 0 || height <= 0) return
        val roles = AppTheme.roles(context, shownVisual.themeMode)
        val colors = ThemeRules.overlayColors(roles, shownVisual.glass)
        val w = width.toFloat()
        val h = height.toFloat()
        val labelSpace = 15f * density
        val pad = 3f * density
        val scale = min(
            (w - 2f * pad) / shownDisplay.bounds.width,
            (h - labelSpace - 2f * pad) / shownDisplay.bounds.height
        )
        if (scale <= 0f) return
        val originX = (w - shownDisplay.bounds.width * scale) / 2f - shownDisplay.bounds.left * scale
        val originY = (h - labelSpace - shownDisplay.bounds.height * scale) / 2f - shownDisplay.bounds.top * scale
        fun toView(rect: ScreenRect): RectF = RectF(
            rect.left * scale + originX,
            rect.top * scale + originY,
            rect.right * scale + originX,
            rect.bottom * scale + originY
        )
        val screen = toView(shownDisplay.bounds)
        val safe = toView(shownDisplay.safe)
        val screenRadius = 7f * density
        fillPaint.shader = null
        fillPaint.color = OverlayStyleRules.mix(roles.surfaceVariant, roles.surface, 0.45)
        fillPaint.alpha = 255
        canvas.drawRoundRect(screen, screenRadius, screenRadius, fillPaint)
        fillPaint.color = OverlayStyleRules.mix(roles.surfaceVariant, roles.surface, 0.20)
        canvas.drawRoundRect(safe, screenRadius * 0.65f, screenRadius * 0.65f, fillPaint)
        strokePaint.shader = null
        strokePaint.pathEffect = null
        strokePaint.color = roles.outline
        strokePaint.alpha = 200
        strokePaint.strokeWidth = max(1f, density * 0.8f)
        canvas.drawRoundRect(screen, screenRadius, screenRadius, strokePaint)
        strokePaint.color = roles.outline
        strokePaint.alpha = 110
        strokePaint.pathEffect = DashPathEffect(floatArrayOf(3f * density, 2.5f * density), 0f)
        canvas.drawRoundRect(safe, screenRadius * 0.65f, screenRadius * 0.65f, strokePaint)
        strokePaint.pathEffect = null

        val solidHeight = shownMetrics.range.minimum
        val solidRect = toView(captionRect(shownDisplay, shownMetrics.widthPx, solidHeight, position))
        val boxRadius = 4f * density
        val maxHeight = shownMetrics.previewMaxHeightPx
        if (maxHeight > solidHeight) {
            val maxRect = toView(captionRect(shownDisplay, shownMetrics.widthPx, maxHeight, position))
            fillPaint.shader = null
            fillPaint.color = colors.panelBottom
            fillPaint.alpha = 70
            canvas.drawRoundRect(maxRect, boxRadius, boxRadius, fillPaint)
            fillPaint.alpha = 255
            strokePaint.color = colors.accent
            strokePaint.alpha = 210
            strokePaint.strokeWidth = max(1f, density * 1.1f)
            strokePaint.pathEffect = DashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
            canvas.drawRoundRect(maxRect, boxRadius, boxRadius, strokePaint)
            strokePaint.pathEffect = null
        }

        fillPaint.alpha = 255
        fillPaint.color = colors.panelBottom
        fillPaint.shader = if (colors.panelTop != colors.panelBottom) {
            LinearGradient(
                solidRect.left, solidRect.top, solidRect.left, solidRect.bottom,
                colors.panelTop, colors.panelBottom, Shader.TileMode.CLAMP
            )
        } else null
        canvas.drawRoundRect(solidRect, boxRadius, boxRadius, fillPaint)
        fillPaint.shader = null
        strokePaint.color = colors.accent
        strokePaint.alpha = 255
        strokePaint.strokeWidth = max(1f, density * 1.2f)
        canvas.drawRoundRect(solidRect, boxRadius, boxRadius, strokePaint)

        // 示意文字使用与真实浮窗相同的字体、字色对比校正、行距和译文显隐。
        val dm = resources.displayMetrics
        val spacing = OverlayCaptionMeasure.spacing(dm)
        val gap = (spacing.groupGap + 2 * spacing.inset).toFloat()
        val linesHeight = (sourceLineHeight +
            if (showTranslation) gap + translationLineHeight else 0f) * scale
        if (linesHeight <= solidRect.height() + 0.5f) {
            val sourcePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = sourceTypeface
                textSize = OverlayCaptionMeasure.textSizePx(shownVisual.source.fontSp, dm) * scale
                color = OverlayStyleRules.readable(shownVisual.source.colorArgb, colors.contrastBase, 3.0)
            }
            val translationPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = translationTypeface
                textSize = OverlayCaptionMeasure.textSizePx(shownVisual.translation.fontSp, dm) * scale
                color = OverlayStyleRules.readable(shownVisual.translation.colorArgb, colors.contrastBase, 3.0)
            }
            val blockTop = solidRect.top + (solidRect.height() - linesHeight) / 2f
            val textLeft = solidRect.left + OverlayCaptionMeasure.dp(14, dm) * scale
            canvas.save()
            canvas.clipRect(solidRect)
            canvas.drawText(
                "原文示例 Aa 你好", textLeft,
                blockTop - sourcePaint.fontMetrics.ascent, sourcePaint
            )
            if (showTranslation) {
                val translationTop = blockTop + (sourceLineHeight + gap) * scale
                canvas.drawText(
                    "译文示例 Hello 你好", textLeft,
                    translationTop - translationPaint.fontMetrics.ascent, translationPaint
                )
            }
            canvas.restore()
        }

        labelPaint.textSize = 9.5f * density
        labelPaint.color = roles.primary
        val labelWidth = labelPaint.measureText(labelText)
        canvas.drawText(labelText, (w - labelWidth) / 2f, h - 3.5f * density, labelPaint)
    }
}
