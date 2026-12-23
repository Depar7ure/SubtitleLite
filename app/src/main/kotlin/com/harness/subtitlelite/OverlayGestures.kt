package com.harness.subtitlelite

import kotlin.math.abs

internal enum class GestureMode { DIRECT, FIXED, MOVING }

internal enum class GestureSurface { COLLAPSED_BODY, EXPANDED_HEADER }

internal enum class SwipeDirection { OLDER, NEWER }

internal data class GestureConfig(val longPressTimeoutMs: Long, val touchSlop: Int)

internal sealed interface GestureEffect {
    data object Haptic : GestureEffect
    data object StartDrag : GestureEffect
    data class Drag(val dx: Int, val dy: Int) : GestureEffect
    data object EndDrag : GestureEffect
    data object CancelDrag : GestureEffect
    data object TapAdvance : GestureEffect
    data class Swipe(val direction: SwipeDirection) : GestureEffect
    data class ScrollStart(val dx: Float) : GestureEffect
    data class ScrollBy(val dx: Float) : GestureEffect
    data object ScrollEnd : GestureEffect
    data object ScrollCancel : GestureEffect
}

/**
 * 单指手势判定：一次手势在长按拖动、横滑翻段或点按中只认领一种，之后不反悔、不补点按。
 * 超时与阈值都由界面从系统 ViewConfiguration 读取后传入；本类不写死时间或像素。
 */
internal class OverlayGestureDetector(
    var config: GestureConfig,
    var mode: GestureMode,
    var surface: GestureSurface
) {
    private enum class State { IDLE, PRESSING, DRAGGING, SCROLLING, CONSUMED }

    private var state = State.IDLE
    private var activePointer = -1
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var longPressElapsed = false
    private var lastScrollX = 0f

    private val canSwipe: Boolean get() = surface == GestureSurface.COLLAPSED_BODY
    private val canDrag: Boolean get() = surface == GestureSurface.COLLAPSED_BODY ||
        surface == GestureSurface.EXPANDED_HEADER

    fun onDown(pointerId: Int, rawX: Float, rawY: Float, eventTime: Long): List<GestureEffect> {
        state = State.PRESSING
        activePointer = pointerId
        downX = rawX
        downY = rawY
        downAt = eventTime
        longPressElapsed = false
        lastScrollX = rawX
        return emptyList()
    }

    fun onMove(pointerId: Int, rawX: Float, rawY: Float): List<GestureEffect> {
        if (pointerId != activePointer) return emptyList()
        return when (state) {
            State.PRESSING -> {
                val dx = rawX - downX
                val dy = rawY - downY
                if (!exceededSlop(dx, dy)) return emptyList()
                when (mode) {
                    GestureMode.MOVING -> if (canDrag) {
                        state = State.DRAGGING
                        listOf(GestureEffect.Haptic, GestureEffect.StartDrag, GestureEffect.Drag(dx.toInt(), dy.toInt()))
                    } else {
                        state = State.CONSUMED
                        emptyList()
                    }
                    GestureMode.DIRECT, GestureMode.FIXED -> {
                        if (canSwipe && abs(dx) > abs(dy)) {
                            state = State.SCROLLING
                            lastScrollX = rawX
                            return listOf(GestureEffect.ScrollStart(dx))
                        } else {
                            // 未成立的纵滑、固定态或标题区的提前移动只取消，不挪窗也不翻段。
                            state = State.CONSUMED
                        }
                        emptyList()
                    }
                }
            }
            State.DRAGGING -> listOf(GestureEffect.Drag((rawX - downX).toInt(), (rawY - downY).toInt()))
            State.SCROLLING -> {
                val delta = rawX - lastScrollX
                lastScrollX = rawX
                if (delta == 0f) emptyList() else listOf(GestureEffect.ScrollBy(delta))
            }
            else -> emptyList()
        }
    }

    fun onLongPress(now: Long): List<GestureEffect> {
        if (state != State.PRESSING || now - downAt < config.longPressTimeoutMs) return emptyList()
        return when (mode) {
            GestureMode.DIRECT -> if (canDrag) {
                state = State.DRAGGING
                longPressElapsed = true
                listOf(GestureEffect.Haptic, GestureEffect.StartDrag)
            } else {
                state = State.CONSUMED
                emptyList()
            }
            GestureMode.FIXED -> {
                state = State.CONSUMED
                emptyList()
            }
            GestureMode.MOVING -> {
                // 移动态不等长按，但先长按后拖动仍按超过滑动阈值开始拖动。
                longPressElapsed = true
                emptyList()
            }
        }
    }

    fun onUp(pointerId: Int, rawX: Float, rawY: Float): List<GestureEffect> {
        if (pointerId != activePointer) return emptyList()
        val prior = state
        state = State.IDLE
        activePointer = -1
        val dx = rawX - downX
        val dy = rawY - downY
        return when (prior) {
            State.DRAGGING -> buildList {
                if (dx.toInt() != 0 || dy.toInt() != 0) add(GestureEffect.Drag(dx.toInt(), dy.toInt()))
                add(GestureEffect.EndDrag)
            }
            State.SCROLLING -> listOf(GestureEffect.ScrollEnd)
            State.PRESSING -> if (surface != GestureSurface.EXPANDED_HEADER && !longPressElapsed && !exceededSlop(dx, dy)) {
                listOf(GestureEffect.TapAdvance)
            } else emptyList()
            else -> emptyList()
        }
    }

    /** ACTION_CANCEL、额外手指、旋转或权限变化共用：只取消本次，不触发点按或翻段。 */
    fun cancel(): List<GestureEffect> {
        val wasDragging = state == State.DRAGGING
        val wasScrolling = state == State.SCROLLING
        state = State.IDLE
        activePointer = -1
        longPressElapsed = false
        return when {
            wasDragging -> listOf(GestureEffect.CancelDrag)
            wasScrolling -> listOf(GestureEffect.ScrollCancel)
            else -> emptyList()
        }
    }

    private fun exceededSlop(dx: Float, dy: Float): Boolean {
        val slop = config.touchSlop.toDouble()
        return dx.toDouble() * dx + dy.toDouble() * dy > slop * slop
    }
}
