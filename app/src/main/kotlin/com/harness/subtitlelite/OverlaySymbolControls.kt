package com.harness.subtitlelite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout

/**
 * 操作键符号的纯 Canvas 矢量绘制：⇅ ◬ ◯ ↩ ⇄ 全部由圆、折线与笔画组成。
 * 不经过字体排版，所以系统字体缺这些 Unicode 字形时也不会出现方框或空白；
 * Unicode 文本只作为 [OverlayControlPolicy] 的标签与无障碍语义的对照，不参与按键绘制。
 */
internal class OverlaySymbolView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()

    var symbol: ControlSymbol? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var faceColor: Int = Color.TRANSPARENT
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var symbolColor: Int = Color.WHITE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var rimColor: Int? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var rimWidthPx: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setBackgroundColor(Color.TRANSPARENT)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = minOf(width, height).toFloat()
        if (side <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val radius = side / 2f
        val corner = minOf(resources.displayMetrics.density * OverlayControlPolicy.CORNER_DP, side * 0.3f)
        fill.color = faceColor
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), corner, corner, fill)
        val outline = rimColor
        val rimWidth = rimWidthPx.coerceIn(0f, radius)
        if (outline != null && rimWidth > 0f) {
            rim.color = outline
            rim.strokeWidth = rimWidth
            val d = rimWidth / 2f
            canvas.drawRoundRect(d, d, width - d, height - d, corner, corner, rim)
        }
        val glyph = symbol ?: return
        stroke.color = symbolColor
        stroke.strokeWidth = maxOf(radius * 0.15f, 1f)
        drawGlyph(canvas, glyph, cx, cy, radius * 1.22f)
    }

    private fun drawGlyph(canvas: Canvas, glyph: ControlSymbol, cx: Float, cy: Float, r: Float) {
        path.reset()
        when (glyph) {
            ControlSymbol.HISTORY_TOGGLE -> {
                // 左箭头向上、右箭头向下，合起来就是 ⇅；展开与收起共用同一个符号。
                val x1 = cx - 0.34f * r
                val x2 = cx + 0.34f * r
                val top = cy - 0.46f * r
                val bottom = cy + 0.46f * r
                path.moveTo(x1, bottom)
                path.lineTo(x1, top)
                path.moveTo(x1 - 0.24f * r, top + 0.28f * r)
                path.lineTo(x1, top)
                path.lineTo(x1 + 0.24f * r, top + 0.28f * r)
                path.moveTo(x2, top)
                path.lineTo(x2, bottom)
                path.moveTo(x2 - 0.24f * r, bottom - 0.28f * r)
                path.lineTo(x2, bottom)
                path.lineTo(x2 + 0.24f * r, bottom - 0.28f * r)
                canvas.drawPath(path, stroke)
            }
            ControlSymbol.FIXED -> {
                // ◬：带中心点的向上三角，表示“当前位置固定”。
                val apexY = cy - 0.50f * r
                val baseY = cy + 0.40f * r
                val half = 0.55f * r
                path.moveTo(cx, apexY)
                path.lineTo(cx + half, baseY)
                path.lineTo(cx - half, baseY)
                path.close()
                canvas.drawPath(path, stroke)
                fill.color = symbolColor
                canvas.drawCircle(cx, cy + 0.10f * r, 0.12f * r, fill)
            }
            ControlSymbol.MOVABLE -> {
                // ◯：空心圆，表示“当前位置可移动”。
                canvas.drawCircle(cx, cy, 0.48f * r, stroke)
            }
            ControlSymbol.RETURN_LIVE -> {
                // ↩：从右上向下弯回左侧的钩形箭头，表示“回到实时”。
                val right = cx + 0.46f * r
                val left = cx - 0.42f * r
                val lane = cy + 0.40f * r
                path.moveTo(right, cy - 0.36f * r)
                path.lineTo(right, cy - 0.02f * r)
                path.quadTo(right, lane, right - 0.40f * r, lane)
                path.lineTo(left, lane)
                path.moveTo(left + 0.27f * r, lane - 0.27f * r)
                path.lineTo(left, lane)
                path.lineTo(left + 0.27f * r, lane + 0.27f * r)
                canvas.drawPath(path, stroke)
            }
            ControlSymbol.TRANSLATION -> {
                // ⇄：上箭头向右、下箭头向左，表示译文显隐切换。
                val left = cx - 0.44f * r
                val right = cx + 0.44f * r
                val upper = cy - 0.24f * r
                val lower = cy + 0.24f * r
                path.moveTo(left, upper)
                path.lineTo(right, upper)
                path.moveTo(right - 0.25f * r, upper - 0.26f * r)
                path.lineTo(right, upper)
                path.lineTo(right - 0.25f * r, upper + 0.26f * r)
                path.moveTo(right, lower)
                path.lineTo(left, lower)
                path.moveTo(left + 0.25f * r, lower - 0.26f * r)
                path.lineTo(left, lower)
                path.lineTo(left + 0.25f * r, lower + 0.26f * r)
                canvas.drawPath(path, stroke)
            }
        }
    }
}

/**
 * 48dp 的透明可点容器 + 居中圆角矩形键；标题内动作与窗外独立键共用它。
 * 每次 [setFace] 都重新绑定字形/配色/尺寸，状态变化（固定↔移动、展开↔收起、主题色）会立即重绘。
 */
internal class OverlaySymbolButton(context: Context) : FrameLayout(context) {
    private val face = OverlaySymbolView(context)
    private val size = OverlayControlPolicy.faceSize(context.resources.displayMetrics.density)

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setBackgroundColor(Color.TRANSPARENT)
        face.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(face, LayoutParams(size.first, size.second, Gravity.CENTER))
    }

    override fun dispatchSetPressed(pressed: Boolean) {
        super.dispatchSetPressed(pressed)
        face.alpha = if (pressed) 0.68f else 1f
    }

    fun setFace(
        symbol: ControlSymbol,
        faceColor: Int,
        symbolColor: Int,
        rimColor: Int?,
        rimWidthPx: Float
    ) {
        face.symbol = symbol
        face.faceColor = faceColor
        face.symbolColor = symbolColor
        face.rimColor = rimColor
        face.rimWidthPx = rimWidthPx
    }
}
