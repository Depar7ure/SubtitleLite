package com.harness.subtitlelite

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.VelocityTracker
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 悬浮窗只在主线程增删移动。几何、手势、阅读状态和字幕数据分别由纯 Kotlin 模块计算；
 * 采集线程只写 CaptionHistory，本类每 50 ms 读取同一份不可变快照。
 */
internal class SubtitleOverlay(context: Context, private val history: CaptionHistory) {
    private companion object {
        const val TIMEOUT_MS = 7_000L
        const val VISUAL_DP = 34
        const val TOUCH_DP = 48
        const val GAP_DP = 6
        val SOURCE_WHITE = Color.WHITE
        val TRANSLATION_GREEN = Color.rgb(170, 255, 227)
        val HINT_COLOR = Color.rgb(132, 190, 178)
        val DARK_PANEL = Color.rgb(8, 16, 19)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val prefs = OverlaySettings.preferences(app)
    private val reader = OverlayReader(history, TIMEOUT_MS)
    private var style = OverlaySettings.read(app)
    private var closed = false
    private var recognitionStopped = false
    private var styleRegistered = false
    private var host: OverlayHost? = null
    private var lastState: OverlayReadState? = null
    private var lastDisplay: DisplayGeometry? = null
    private var lastFrame: OverlayFrame? = null
    private var collapsedAnchor: OverlayAnchor? = null
    private var expandedAnchor: OverlayAnchor? = null
    private var expandedDragged = false
    private var lastCompactWidth = 0
    private var lastCompactHeight = 0
    private var moveFixed = true
    private var activeGesture: OverlayGestureDetector? = null
    private var gestureView: View? = null
    private var dragStartRect: ScreenRect? = null
    private var legacyInsetLeft = 0
    private var legacyInsetTop = 0
    private var legacyInsetRight = 0
    private var legacyInsetBottom = 0
    private var lastControlsFit = true
    private var velocityTracker: VelocityTracker? = null

    private val styleChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        main.post { if (!closed && !recognitionStopped) onStyleChanged() }
    }

    private val longPress = Runnable {
        if (closed || recognitionStopped) return@Runnable
        val active = activeGesture ?: return@Runnable
        val view = gestureView ?: return@Runnable
        applyEffects(active.onLongPress(SystemClock.uptimeMillis()), view)
    }

    fun render() {
        refresh()
    }

    /** E：识别引擎降级。立即注销全部窗口、计时与手势，不在屏幕上留下失效控件。 */
    fun onRecognitionStopped() {
        if (recognitionStopped) return
        recognitionStopped = true
        stopWindows()
    }

    fun close() {
        if (closed) return
        closed = true
        stopWindows()
    }

    private fun stopWindows() {
        cancelActiveGesture(false)
        main.removeCallbacks(longPress)
        host?.removeAll()
        host = null
        lastFrame = null
        lastState = null
        lastControlsFit = true
        reader.endDrag()
        dragStartRect = null
        reader.onHidden()
        unregisterStyle()
    }

    private fun registerStyle() {
        if (styleRegistered) return
        prefs.registerOnSharedPreferenceChangeListener(styleChanged)
        styleRegistered = true
    }

    private fun unregisterStyle() {
        if (!styleRegistered) return
        prefs.unregisterOnSharedPreferenceChangeListener(styleChanged)
        styleRegistered = false
    }

    private fun onStyleChanged() {
        val previous = style
        style = OverlaySettings.read(app)
        if (previous.position != style.position) {
            cancelActiveGesture(false)
            reader.endDrag()
            dragStartRect = null
            collapsedAnchor = null
            expandedAnchor = null
            expandedDragged = false
        }
        if (previous.moveMode != style.moveMode) {
            cancelActiveGesture(false)
            reader.endDrag()
            dragStartRect = null
            if (style.moveMode == OverlaySettings.BUTTON) moveFixed = true
        }
        if (!style.enabled) {
            cancelActiveGesture(false)
            reader.endDrag()
            dragStartRect = null
        }
        refresh()
    }

    private fun refresh() {
        if (closed || recognitionStopped) return
        if (!OverlaySettings.allowed(app)) {
            if (host != null || styleRegistered || reader.dragging) {
                cancelActiveGesture(false)
                reader.endDrag()
                dragStartRect = null
                host?.removeAll()
                host = null
                lastFrame = null
                lastState = null
                reader.onHidden()
            }
            unregisterStyle()
            return
        }
        registerStyle()
        if (!style.enabled) {
            if (host != null || reader.dragging) {
                cancelActiveGesture(false)
                reader.endDrag()
                dragStartRect = null
                host?.removeAll()
                host = null
                lastFrame = null
                lastState = null
                reader.onHidden()
            }
            return
        }
        if (lastCompactWidth == 0) {
            val density = app.resources.displayMetrics.density
            lastCompactWidth = (220 * density).roundToInt()
            lastCompactHeight = (64 * density).roundToInt()
        }
        if (host == null) {
            val created = OverlayHost(windowContext())
            host = created
            lastState = null
            lastFrame = null
            lastDisplay = null
            reader.onShown()
        }
        val ui = host ?: return
        val display = displayGeometry(ui) ?: return
        if (lastDisplay != null && lastDisplay != display) {
            cancelActiveGesture(false)
            reader.onShown()
        }
        lastDisplay = display
        val previous = lastState
        val state = reader.observe(SystemClock.elapsedRealtime())
        if (history.snapshot().closed) {
            ui.removeAll()
            host = null
            lastFrame = null
            lastState = null
            return
        }
        ui.prepareContent(state, display, previous)
        if (collapsedAnchor == null) {
            val landscape = ui.ui.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            collapsedAnchor = OverlayGeometry.initialAnchor(
                style.position, lastCompactWidth, lastCompactHeight, display.safe,
                ui.dp(22), ui.dp(if (landscape) 32 else 64)
            )
        }
        var activeAnchor: OverlayAnchor
        val captionWidth: Int
        val captionHeight: Int
        if (state.expanded && state.mainVisible) {
            if (expandedAnchor == null) expandedAnchor = collapsedAnchor
            activeAnchor = expandedAnchor ?: collapsedAnchor ?: OverlayAnchor(0.5, 0.5)
            val choice = OverlayGeometry.expandedHeightFor(
                display.bounds.height, display.safe.height, ui.touchPx, ui.gapPx
            )
            if (choice.clampReason != null && choice.clampReason != ui.lastClampReason) {
                ui.lastClampReason = choice.clampReason
                DebugLog.event(
                    "overlay.expanded_limited",
                    "reason=${choice.clampReason} target=${OverlayGeometry.expandedHeight(display.bounds.height)} " +
                        "actual=${choice.height} safe_h=${display.safe.height} touch_h=${ui.touchPx} gap=${ui.gapPx}"
                )
            }
            captionWidth = minOf(display.safe.width, maxOf(lastCompactWidth, ui.dp(300)))
            captionHeight = choice.height
        } else {
            activeAnchor = collapsedAnchor ?: OverlayAnchor(0.5, 0.5)
            captionWidth = lastCompactWidth
            captionHeight = lastCompactHeight
        }
        val kinds = buttonKinds(state)
        val frame = OverlayGeometry.layout(
            display, activeAnchor, captionWidth, captionHeight, kinds, ui.touchPx, ui.gapPx
        )
        lastFrame = frame
        if (state.controlsVisible && !frame.controlsFit && lastControlsFit) {
            DebugLog.warn("overlay.controls_clamped", "reason=insufficient_space")
        }
        lastControlsFit = !state.controlsVisible || frame.controlsFit
        val ok = try {
            ui.apply(frame, state, display, captionWidth, captionHeight)
        } catch (failure: RuntimeException) {
            DebugLog.warn("overlay.window_failed", failure.javaClass.simpleName)
            false
        }
        if (!ok) {
            DebugLog.warn("overlay.window_failed", "stage=apply")
            ui.removeAll()
            host = null
            lastFrame = null
            lastState = null
            reader.onHidden()
            return
        }
        lastState = state
    }

    private fun buttonKinds(state: OverlayReadState): List<ButtonKind> {
        if (!state.controlsVisible) return emptyList()
        return buildList {
            if (style.moveMode == OverlaySettings.BUTTON && !state.onlyExpandButton) add(ButtonKind.MOVE)
            add(ButtonKind.EXPAND)
        }
    }

    private fun windowContext(): Context {
        if (Build.VERSION.SDK_INT < 30) return app
        val display = checkNotNull(app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
        return app.createDisplayContext(display).createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    }

    private fun displayGeometry(ui: OverlayHost): DisplayGeometry? {
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                val metrics = ui.manager.currentWindowMetrics
                val b = metrics.bounds
                val bounds = ScreenRect(b.left, b.top, b.right, b.bottom)
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                val safe = ScreenRect(
                    bounds.left + insets.left, bounds.top + insets.top,
                    bounds.right - insets.right, bounds.bottom - insets.bottom
                )
                if (safe.width > 0 && safe.height > 0) DisplayGeometry(bounds, safe) else DisplayGeometry(bounds, bounds)
            } else {
                val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                    ?: return null
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                val bounds = ScreenRect(0, 0, metrics.widthPixels, metrics.heightPixels)
                val safe = ScreenRect(
                    minOf(bounds.right, legacyInsetLeft), minOf(bounds.bottom, legacyInsetTop),
                    maxOf(bounds.left, bounds.right - legacyInsetRight),
                    maxOf(bounds.top, bounds.bottom - legacyInsetBottom)
                )
                if (safe.width > 0 && safe.height > 0) DisplayGeometry(bounds, safe) else DisplayGeometry(bounds, bounds)
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun captureLegacyInsets(insets: WindowInsets) {
        if (Build.VERSION.SDK_INT >= 30) return
        @Suppress("DEPRECATION")
        val left = maxOf(insets.systemWindowInsetLeft, insets.displayCutout?.safeInsetLeft ?: 0)
        @Suppress("DEPRECATION")
        val top = maxOf(insets.systemWindowInsetTop, insets.displayCutout?.safeInsetTop ?: 0)
        @Suppress("DEPRECATION")
        val right = maxOf(insets.systemWindowInsetRight, insets.displayCutout?.safeInsetRight ?: 0)
        @Suppress("DEPRECATION")
        val bottom = maxOf(insets.systemWindowInsetBottom, insets.displayCutout?.safeInsetBottom ?: 0)
        if (left != legacyInsetLeft || top != legacyInsetTop || right != legacyInsetRight || bottom != legacyInsetBottom) {
            legacyInsetLeft = left
            legacyInsetTop = top
            legacyInsetRight = right
            legacyInsetBottom = bottom
            main.post { if (!closed && !recognitionStopped) refresh() }
        }
    }

    private fun onEnvironmentChanged() {
        if (closed || recognitionStopped) return
        cancelActiveGesture(false)
        reader.endDrag()
        dragStartRect = null
        reader.onShown()
        lastDisplay = null
        legacyInsetLeft = 0
        legacyInsetTop = 0
        legacyInsetRight = 0
        legacyInsetBottom = 0
        refresh()
    }

    private fun overlayParams(width: Int, height: Int): LayoutParams =
        LayoutParams(
            width, height, LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            if (Build.VERSION.SDK_INT >= 30) {
                // 安全区由几何层按统一屏幕坐标扣除；不再让系统在同一坐标上叠加一次 inset 适配。
                setFitInsetsTypes(0)
                setFitInsetsSides(0)
            }
        }

    private fun handleTouch(event: MotionEvent, view: View, surface: GestureSurface): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.pointerCount != 1) {
                    cancelActiveGesture(true)
                    return true
                }
                if (activeGesture != null) cancelActiveGesture(false)
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                val mode = when (style.moveMode) {
                    OverlaySettings.DIRECT -> GestureMode.DIRECT
                    else -> if (moveFixed) GestureMode.FIXED else GestureMode.MOVING
                }
                val configuration = GestureConfig(
                    ViewConfiguration.getLongPressTimeout().toLong(),
                    ViewConfiguration.get(view.context).scaledTouchSlop
                )
                val detector = OverlayGestureDetector(configuration, mode, surface)
                activeGesture = detector
                gestureView = view
                detector.onDown(event.getPointerId(0), event.rawX, event.rawY, event.eventTime)
                main.removeCallbacks(longPress)
                if (mode == GestureMode.DIRECT || mode == GestureMode.FIXED) {
                    main.postDelayed(longPress, configuration.longPressTimeoutMs)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1) {
                    cancelActiveGesture(true)
                    return true
                }
                val active = activeGesture ?: return false
                velocityTracker?.addMovement(event)
                applyEffects(active.onMove(event.getPointerId(0), event.rawX, event.rawY), view)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelActiveGesture(true)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val active = activeGesture ?: return true
                main.removeCallbacks(longPress)
                activeGesture = null
                gestureView = null
                val tracker = velocityTracker
                var velocityX = 0f
                if (tracker != null) {
                    tracker.addMovement(event)
                    tracker.computeCurrentVelocity(1000)
                    velocityX = tracker.xVelocity
                    tracker.recycle()
                    velocityTracker = null
                }
                if (event.pointerCount == 1) {
                    applyEffects(active.onUp(event.getPointerId(0), event.rawX, event.rawY), view, velocityX)
                } else {
                    applyEffects(active.cancel(), view)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelActiveGesture(true)
                return true
            }
            else -> return activeGesture != null
        }
    }

    private fun cancelActiveGesture(refreshAfter: Boolean) {
        main.removeCallbacks(longPress)
        val active = activeGesture
        activeGesture = null
        gestureView = null
        active?.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        if (reader.dragging) reader.endDrag()
        dragStartRect = null
        if (refreshAfter && !closed && !recognitionStopped) refresh()
    }

    private fun applyEffects(effects: List<GestureEffect>, view: View, scrollVelocityX: Float = 0f) {
        var changed = false
        var endedDrag = false
        for (effect in effects) {
            when (effect) {
                GestureEffect.Haptic -> view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                GestureEffect.StartDrag -> {
                    val frame = lastFrame ?: continue
                    dragStartRect = frame.caption
                    reader.beginDrag()
                    changed = true
                }
                is GestureEffect.Drag -> {
                    val start = dragStartRect ?: continue
                    val display = lastDisplay ?: continue
                    val anchor = OverlayGeometry.anchorFromCenter(
                        start.centerX + effect.dx, start.centerY + effect.dy, display.safe
                    )
                    if (reader.expanded) {
                        expandedAnchor = anchor
                        expandedDragged = true
                    } else {
                        collapsedAnchor = anchor
                    }
                    changed = true
                }
                GestureEffect.EndDrag -> {
                    reader.endDrag()
                    dragStartRect = null
                    changed = true
                    endedDrag = true
                }
                GestureEffect.CancelDrag -> {
                    reader.endDrag()
                    dragStartRect = null
                    changed = true
                    endedDrag = true
                }
                GestureEffect.TapAdvance -> {
                    if (!reader.expanded) host?.onCompactTapAdvance()
                }
                is GestureEffect.Swipe -> {
                    val moved = if (effect.direction == SwipeDirection.OLDER) reader.swipeOlder() else reader.swipeNewer()
                    if (moved) changed = true
                }
                is GestureEffect.ScrollStart -> host?.onCompactScrollStart(effect.dx)
                is GestureEffect.ScrollBy -> host?.onCompactScrollBy(effect.dx)
                GestureEffect.ScrollEnd -> host?.onCompactScrollEnd(scrollVelocityX)
                GestureEffect.ScrollCancel -> host?.onCompactScrollCancel()
            }
        }
        if (changed && !closed && !recognitionStopped) {
            refresh()
            if (endedDrag) {
                val display = lastDisplay
                val frame = lastFrame
                if (display != null && frame != null) {
                    val actual = OverlayGeometry.anchorFromRect(frame.caption, display.safe)
                    if (reader.expanded) expandedAnchor = actual else collapsedAnchor = actual
                }
            }
        }
    }

    private fun onRoundButton(kind: ButtonKind) {
        if (closed || recognitionStopped) return
        cancelActiveGesture(false)
        when (kind) {
            ButtonKind.MOVE -> {
                if (style.moveMode != OverlaySettings.BUTTON) return
                moveFixed = !moveFixed
                refresh()
            }
            ButtonKind.EXPAND -> {
                val silentEntry = lastState?.onlyExpandButton == true
                if (reader.expanded) {
                    reader.setExpanded(false)
                } else {
                    reader.setExpanded(true)
                    if (silentEntry) reader.returnLive()
                }
                refresh()
            }
        }
    }

    private inner class OverlayHost(val ui: Context) {
        val manager: WindowManager = checkNotNull(ui.getSystemService(WindowManager::class.java))
        private val density = ui.resources.displayMetrics.density
        val touchPx: Int = (TOUCH_DP * density).roundToInt()
        val gapPx: Int = (GAP_DP * density).roundToInt()
        private val visualPx: Int = (VISUAL_DP * density).roundToInt()
        private val maxOpacity = if (Build.VERSION.SDK_INT >= 31) {
            ui.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch ?: 0.78f
        } else 0.78f
        var lastClampReason: String? = null

        fun dp(value: Int): Int = (value * density).roundToInt()

        private val root = CaptionRoot(ui)
        private val header = LinearLayout(ui)
        private val headerTitle = TextView(ui)
        private val headerReturn = actionChip("回到实时")
        private val headerCollapse = actionChip("收起")
        private val statusRow = LinearLayout(ui)
        private val statusText = TextView(ui)
        private val compactReturn = actionChip("回到实时")
        private val compact = FrameLayout(ui)
        private val compactFlow = CompactCaptionView(ui)
        private val liveView = TextView(ui)
        private val sourceView = TextView(ui)
        private val targetView = TextView(ui)
        private val listArea = FrameLayout(ui)
        private val listView = ListView(ui)
        private val listEmpty = TextView(ui)
        private val adapter = CaptionAdapter()
        private val buttons = LinkedHashMap<ButtonKind, RoundButtonWindow>()
        private var mainAttached = false
        private var mainParams: LayoutParams? = null
        private var lastMainWidth = -1
        private var lastMainHeight = -1
        private var lastMainX = Int.MIN_VALUE
        private var lastMainY = Int.MIN_VALUE
        private var lastMainAlpha = Float.NaN
        private var adapterVersion = Long.MIN_VALUE
        private var adapterFont = -1
        private var adapterTranslation = false
        private var scrollTouchStartPos = -1
        private var scrollTouchStartTop = 0
        private var scrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE

        init {
            root.orientation = LinearLayout.VERTICAL
            root.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(DARK_PANEL)
            }
            root.clipToOutline = true
            root.setOnTouchListener { view, event ->
                if (reader.expanded || lastState?.mainVisible != true) false
                else handleTouch(event, view, GestureSurface.COLLAPSED_BODY)
            }
            if (Build.VERSION.SDK_INT < 30) {
                root.setOnApplyWindowInsetsListener { _, insets ->
                    captureLegacyInsets(insets)
                    insets
                }
            }

            header.orientation = LinearLayout.HORIZONTAL
            header.gravity = Gravity.CENTER_VERTICAL
            header.setMinimumHeight(dp(36))
            header.addView(headerTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(headerReturn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
            header.addView(headerCollapse, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
            headerTitle.textSize = 13f
            headerTitle.setTextColor(SOURCE_WHITE)
            headerTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            headerTitle.isSingleLine = true
            headerTitle.ellipsize = TextUtils.TruncateAt.END
            headerTitle.gravity = Gravity.CENTER_VERTICAL
            headerReturn.setOnClickListener { reader.returnLive(); refresh() }
            headerCollapse.setOnClickListener {
                cancelActiveGesture(false)
                reader.setExpanded(false)
                refresh()
            }
            header.setOnTouchListener { view, event ->
                if (!reader.expanded) false else handleTouch(event, view, GestureSurface.EXPANDED_HEADER)
            }
            root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)))

            statusRow.orientation = LinearLayout.HORIZONTAL
            statusRow.gravity = Gravity.CENTER_VERTICAL
            statusText.textSize = 12f
            statusText.setTextColor(TRANSLATION_GREEN)
            statusText.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            statusText.isSingleLine = true
            statusText.ellipsize = TextUtils.TruncateAt.END
            statusRow.addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            statusRow.addView(compactReturn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)))
            compactReturn.setOnClickListener { reader.returnLive(); refresh() }
            root.addView(statusRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            compact.addView(compactFlow, FrameLayout.LayoutParams(lastCompactWidth - dp(28), ViewGroup.LayoutParams.WRAP_CONTENT))
            compactFlow.onReadingChanged = {
                reader.lockCompactReading()
                refresh()
            }
            compactFlow.onReturnedLive = {
                reader.returnLive()
                refresh()
            }
            root.addView(compact, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            listArea.visibility = View.GONE
            listView.divider = null
            listView.selector = ColorDrawable(Color.TRANSPARENT)
            listView.setBackgroundColor(Color.TRANSPARENT)
            listView.isVerticalScrollBarEnabled = true
            listView.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            listView.adapter = adapter
            listView.setOnItemClickListener { _, _, position, _ ->
                val entry = adapter.entries.getOrNull(position) ?: return@setOnItemClickListener
                if (reader.anchorAt(entry.seq)) {
                    reader.observe(SystemClock.elapsedRealtime())
                    refresh()
                }
            }
            listView.setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView, scrollState: Int) {
                    this@OverlayHost.scrollState = scrollState
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) {
                        scrollTouchStartPos = view.firstVisiblePosition
                        scrollTouchStartTop = view.getChildAt(0)?.top ?: 0
                    } else if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                        scrollTouchStartPos = -1
                    }
                }
                override fun onScroll(view: AbsListView?, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) {
                    if (state()?.expanded != true || !reader.following) return
                    if (scrollState != AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) return
                    val column = view ?: return
                    if (scrollTouchStartPos < 0) {
                        scrollTouchStartPos = firstVisibleItem
                        scrollTouchStartTop = column.getChildAt(0)?.top ?: 0
                    }
                    val top = column.getChildAt(0)?.top ?: scrollTouchStartTop
                    val movedOlder = firstVisibleItem < scrollTouchStartPos ||
                        (firstVisibleItem == scrollTouchStartPos && top > scrollTouchStartTop)
                    if (movedOlder && firstVisibleItem in adapter.entries.indices) {
                        reader.lockUserScroll(adapter.entries[firstVisibleItem].seq)
                        scrollTouchStartPos = -1
                        refresh()
                    }
                }
            })
            listEmpty.textSize = 16f
            listEmpty.setTextColor(HINT_COLOR)
            listEmpty.gravity = Gravity.CENTER
            listEmpty.text = "等待第一句定稿"
            listArea.addView(listView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            listArea.addView(listEmpty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            root.addView(listArea, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        private fun state(): OverlayReadState? = lastState

        private fun actionChip(label: String): TextView = TextView(ui).apply {
            text = label
            textSize = 12f
            setTextColor(TRANSLATION_GREEN)
            gravity = Gravity.CENTER
            isSingleLine = true
            includeFontPadding = false
            setPadding(dp(8), 0, dp(8), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.rgb(28, 58, 60))
            }
            isClickable = true
            isFocusable = true
            contentDescription = label
        }

        fun removeAll() {
            main.removeCallbacks(longPress)
            velocityTracker?.recycle()
            velocityTracker = null
            root.setOnTouchListener(null)
            header.setOnTouchListener(null)
            listView.setOnItemClickListener(null)
            listView.setOnScrollListener(null)
            listView.adapter = null
            if (mainAttached) {
                mainAttached = false
                try {
                    manager.removeViewImmediate(root)
                } catch (failure: RuntimeException) {
                    DebugLog.warn("overlay.remove_failed", failure.javaClass.simpleName)
                }
            }
            mainParams = null
            val snapshot = buttons.values.toList()
            buttons.clear()
            for (button in snapshot) button.remove()
            headerReturn.setOnClickListener(null)
            headerCollapse.setOnClickListener(null)
            compactReturn.setOnClickListener(null)
        }

        fun prepareContent(
            state: OverlayReadState,
            display: DisplayGeometry,
            previous: OverlayReadState?
        ) {
            val expanded = state.expanded && state.mainVisible
            header.visibility = if (expanded) View.VISIBLE else View.GONE
            listArea.visibility = if (expanded) View.VISIBLE else View.GONE
            val idle = !expanded && state.idleVisible
            compact.visibility = if (!expanded && (state.mainVisible || idle)) View.VISIBLE else View.GONE
            root.setPadding(dp(14), dp(if (expanded) 8 else 6), dp(14), dp(if (expanded) 7 else 6))
            updateTextViews(state, expanded)
            if (idle) {
                val target = AdaptiveOverlaySizing.idle(display.safe, display.bounds)
                val horizontalPadding = root.paddingLeft + root.paddingRight
                val verticalPadding = root.paddingTop + root.paddingBottom
                setCompactViewportWidth((target.width - horizontalPadding).coerceAtLeast(1))
                compactFlow.prepareIdle((target.height - verticalPadding).coerceAtLeast(1))
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(display.safe.width, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(display.safe.height, View.MeasureSpec.AT_MOST)
                )
                lastCompactWidth = root.measuredWidth.coerceAtLeast(1)
                lastCompactHeight = root.measuredHeight.coerceAtLeast(1)
            } else if (!expanded && state.mainVisible) {
                val horizontalPadding = root.paddingLeft + root.paddingRight
                val verticalPadding = root.paddingTop + root.paddingBottom
                val maxWindowWidth = AdaptiveOverlaySizing.widthLimit(display.safe.width)
                val maxWindowHeight = minOf(
                    AdaptiveOverlaySizing.heightLimit(display.bounds), display.safe.height
                )
                val maxViewportWidth = (maxWindowWidth - horizontalPadding).coerceAtLeast(1)
                val maxViewportHeight = (maxWindowHeight - verticalPadding).coerceAtLeast(1)
                val adaptive = state.following || lastCompactWidth == 0 ||
                    lastCompactWidth > maxWindowWidth || lastCompactHeight > maxWindowHeight
                val statusHeight = if (statusRow.visibility == View.VISIBLE) {
                    statusRow.measure(
                        View.MeasureSpec.makeMeasureSpec(maxViewportWidth, View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    )
                    statusRow.measuredHeight
                } else 0
                val availableHeight = (maxViewportHeight - statusHeight).coerceAtLeast(1)
                if (adaptive) {
                    val viewport = compactFlow.prepareAdaptive(
                        maxViewportWidth = maxViewportWidth,
                        maxViewportHeight = availableHeight,
                        minViewportHeight = minOf(availableHeight, (AdaptiveOverlaySizing.IDLE_HEIGHT_PX - verticalPadding).coerceAtLeast(1)),
                        minViewportWidth = minOf(maxViewportWidth, (dp(160) - horizontalPadding).coerceAtLeast(1))
                    )
                    setCompactViewportWidth(viewport.width)
                    if (statusRow.visibility == View.VISIBLE) {
                        val lp = statusRow.layoutParams
                        if (lp.width != viewport.width) {
                            lp.width = viewport.width
                            statusRow.layoutParams = lp
                        }
                    }
                } else {
                    val lockedWidth = (lastCompactWidth - horizontalPadding).coerceIn(1, maxViewportWidth)
                    val lockedHeight = (lastCompactHeight - verticalPadding - statusHeight)
                        .coerceIn(1, availableHeight)
                    setCompactViewportWidth(lockedWidth)
                    compactFlow.prepareHorizontal(lockedWidth, lockedHeight)
                }
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(display.safe.width, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(display.safe.height, View.MeasureSpec.AT_MOST)
                )
                lastCompactWidth = minOf(root.measuredWidth.coerceAtLeast(1), maxWindowWidth)
                lastCompactHeight = AdaptiveOverlaySizing.activeHeight(
                    display.safe, display.bounds,
                    root.measuredHeight.coerceAtLeast(1) - verticalPadding, verticalPadding
                )
            }
            val entries = reader.entries()
            val versionChanged = adapterVersion != state.historyVersion
            val styleChanged = adapterFont != style.fontSp || adapterTranslation != style.showTranslation
            if (versionChanged || styleChanged || adapter.entries !== entries) {
                val oldEntries = adapter.entries
                var preserveSeq: Long? = null
                var preserveOffset = 0
                var jumpToAnchor: Long? = null
                if (expanded && previous?.expanded == true && !state.following && listView.childCount > 0) {
                    val oldAnchor = previous.anchorSeq
                    val evicted = oldAnchor != null && oldAnchor != state.anchorSeq &&
                        entries.none { it.seq == oldAnchor }
                    if (evicted) {
                        jumpToAnchor = state.anchorSeq
                    } else {
                        val first = listView.firstVisiblePosition
                        preserveSeq = oldEntries.getOrNull(first)?.seq
                        preserveOffset = listView.getChildAt(0)?.top ?: 0
                    }
                }
                adapter.entries = entries
                adapter.fontSp = style.fontSp
                adapter.showTranslation = style.showTranslation
                adapter.notifyDataSetChanged()
                adapterVersion = state.historyVersion
                adapterFont = style.fontSp
                adapterTranslation = style.showTranslation
                if (expanded) {
                    when {
                        state.following -> scrollToEnd()
                        jumpToAnchor != null -> scrollToSeq(jumpToAnchor, 0)
                        !state.following && previous?.expanded != true -> scrollToSeq(state.anchorSeq, 0)
                        preserveSeq != null -> {
                            val restored = scrollToSeq(preserveSeq, preserveOffset)
                            if (!restored) scrollToSeq(state.anchorSeq, 0)
                        }
                        previous?.anchorSeq == null && state.anchorSeq != null -> scrollToSeq(state.anchorSeq, 0)
                        else -> Unit
                    }
                }
            } else if (expanded) {
                if (previous?.expanded != true || (state.following && previous.following == false)) {
                    if (state.following) scrollToEnd() else scrollToSeq(state.anchorSeq, 0)
                }
            }
            updateTextViews(state, expanded)
        }

        private fun setCompactViewportWidth(width: Int) {
            val lp = compactFlow.layoutParams
            if (lp.width != width) {
                lp.width = width
                compactFlow.layoutParams = lp
            }
        }

        private fun updateTextViews(state: OverlayReadState, expanded: Boolean) {
            val entries = adapter.entries
            if (expanded) {
                headerTitle.text = when {
                    state.following -> state.notice?.let { "实时字幕 · $it" } ?: "实时字幕"
                    else -> CaptionPresentation.readingStatus(false, state.unreadFinals, state.notice)
                        ?: "回看"
                }
                headerReturn.visibility = if (state.following) View.GONE else View.VISIBLE
                headerTitle.contentDescription = if (state.following) "实时字幕" else "回看，${state.unreadFinals} 条新字幕"
                statusRow.visibility = View.GONE
                listView.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
                listEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
                return
            }
            if (state.idleVisible) {
                statusRow.visibility = View.GONE
                compactReturn.visibility = View.GONE
                statusText.text = ""
                compactFlow.bind(emptyList(), style.fontSp, style.showTranslation)
                return
            }
            val showStatus = !state.following || state.notice != null
            statusRow.visibility = if (showStatus) View.VISIBLE else View.GONE
            statusText.text = if (!state.following) {
                CaptionPresentation.readingStatus(false, state.unreadFinals, state.notice) ?: "回看"
            } else state.notice.orEmpty()
            compactReturn.visibility = if (!state.following) View.VISIBLE else View.GONE
            val draft = state.liveDraft ?: history.snapshot().liveDraft
            val items = ArrayList<CompactCaptionItem>()
            for (entry in reader.entries()) {
                val key = if (entry.utteranceId > 0) "u:${entry.utteranceId}" else "s:${entry.seq}"
                val translation = CaptionPresentation.translation(entry, style.showTranslation).text
                items += CompactCaptionItem(key, entry.original, translation, false)
            }
            if (draft != null) {
                val key = "u:${draft.utteranceId}"
                val replacement = CompactCaptionItem(
                    key, draft.source,
                    if (style.showTranslation) draft.translation else null,
                    draft = true
                )
                val at = items.indexOfFirst { it.key == key }
                if (at >= 0) items[at] = replacement else items += replacement
            } else {
                val partial = history.snapshot().partial
                if (partial.isNotEmpty()) {
                    items.removeAll { it.key == "live" }
                    items += CompactCaptionItem("live", partial, null, true)
                }
            }
            compactFlow.bind(items, style.fontSp, style.showTranslation)
        }

        fun onCompactScrollStart(deltaX: Float) = compactFlow.beginUserScroll(deltaX)

        fun onCompactScrollBy(deltaX: Float) = compactFlow.scrollBy(deltaX)

        fun onCompactScrollEnd(velocityX: Float) = compactFlow.endUserScroll(velocityX)

        fun onCompactScrollCancel() = compactFlow.cancelUserScroll()

        fun onCompactTapAdvance() = compactFlow.advanceSmooth()

        private fun scrollToSeq(seq: Long?, offset: Int): Boolean {
            val index = adapter.entries.indexOfFirst { it.seq == seq }
            if (index < 0) return false
            listView.setSelectionFromTop(index, offset)
            return true
        }

        private fun scrollToEnd() {
            val count = adapter.count
            if (count > 0) listView.setSelectionFromTop(count - 1, 0)
        }

        fun apply(
            frame: OverlayFrame,
            state: OverlayReadState,
            display: DisplayGeometry,
            captionWidth: Int,
            captionHeight: Int
        ): Boolean {
            var ok = true
            if (state.mainVisible || state.idleVisible) {
                val params = mainParams ?: overlayParams(captionWidth, captionHeight).also { mainParams = it }
                params.width = captionWidth
                params.height = captionHeight
                params.x = frame.caption.left - display.bounds.left
                params.y = frame.caption.top - display.bounds.top
                params.alpha = AdaptiveOverlaySizing.alpha(
                    state.idleVisible, style.opacity / 100f, maxOpacity
                )
                params.gravity = Gravity.TOP or Gravity.START
                val dirty = !mainAttached || lastMainWidth != params.width || lastMainHeight != params.height ||
                    lastMainX != params.x || lastMainY != params.y || lastMainAlpha != params.alpha
                if (!mainAttached) {
                    try {
                        manager.addView(root, params)
                        mainAttached = true
                    } catch (failure: RuntimeException) {
                        DebugLog.warn("overlay.add_main_failed", failure.javaClass.simpleName)
                        mainAttached = false
                        ok = false
                    }
                } else if (dirty) {
                    try {
                        manager.updateViewLayout(root, params)
                    } catch (failure: RuntimeException) {
                        DebugLog.warn("overlay.move_main_failed", failure.javaClass.simpleName)
                        ok = false
                    }
                }
                if (ok && mainAttached) {
                    lastMainWidth = params.width
                    lastMainHeight = params.height
                    lastMainX = params.x
                    lastMainY = params.y
                    lastMainAlpha = params.alpha
                }
                if (Build.VERSION.SDK_INT < 30 && mainAttached) root.requestApplyInsets()
            } else if (mainAttached) {
                mainAttached = false
                try {
                    manager.removeViewImmediate(root)
                } catch (failure: RuntimeException) {
                    DebugLog.warn("overlay.remove_failed", failure.javaClass.simpleName)
                }
                mainParams = null
                lastMainWidth = -1
                lastMainHeight = -1
                lastMainX = Int.MIN_VALUE
                lastMainY = Int.MIN_VALUE
                lastMainAlpha = Float.NaN
            }
            if (!ok) return false
            val desired = frame.buttons.associateBy { it.kind }
            val stale = buttons.keys.filter { it !in desired }
            for (kind in stale) buttons.remove(kind)?.remove()
            for (slot in frame.buttons) {
                val button = buttons.getOrPut(slot.kind) { RoundButtonWindow(slot.kind) }
                if (!button.apply(slot, display)) {
                    ok = false
                    break
                }
            }
            if (!ok) {
                removeAll()
            }
            return ok
        }

        fun updateButtonLabel(kind: ButtonKind): Pair<String, String> = when (kind) {
            ButtonKind.MOVE -> if (moveFixed) "固定" to "字幕位置固定，点按切换为移动" else "移动" to "字幕位置可移动，点按切换为固定"
            ButtonKind.EXPAND -> if (reader.expanded) "收起" to "收起字幕历史" else "放大" to "放大字幕并查看历史"
        }

        private inner class RoundButtonWindow(private val kind: ButtonKind) {
            private val buttonRoot = FrameLayout(ui)
            private val circle = TextView(ui)
            private val params = overlayParams(touchPx, touchPx)
            private var attached = false
            private var lastSlot: ButtonSlot? = null
            private var lastDisplayBounds: ScreenRect? = null

            init {
                buttonRoot.isClickable = true
                buttonRoot.isFocusable = true
                buttonRoot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                buttonRoot.setBackgroundColor(Color.TRANSPARENT)
                circle.gravity = Gravity.CENTER
                circle.setTextColor(Color.WHITE)
                circle.textSize = 11f
                circle.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                circle.includeFontPadding = false
                circle.isSingleLine = true
                circle.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(21, 106, 98))
                    setStroke(dp(1), Color.rgb(187, 239, 224))
                }
                buttonRoot.addView(circle, FrameLayout.LayoutParams(visualPx, visualPx, Gravity.CENTER))
                buttonRoot.setOnClickListener { onRoundButton(kind) }
            }

            fun apply(slot: ButtonSlot, display: DisplayGeometry): Boolean {
                val (label, description) = updateButtonLabel(kind)
                circle.text = label
                buttonRoot.contentDescription = description
                params.width = touchPx
                params.height = touchPx
                params.x = slot.rect.left - display.bounds.left
                params.y = slot.rect.top - display.bounds.top
                params.gravity = Gravity.TOP or Gravity.START
                params.alpha = 1f
                if (attached && lastSlot == slot && lastDisplayBounds == display.bounds) return true
                return if (!attached) {
                    try {
                        manager.addView(buttonRoot, params)
                        attached = true
                        lastSlot = slot
                        lastDisplayBounds = display.bounds
                        true
                    } catch (failure: RuntimeException) {
                        DebugLog.warn("overlay.add_button_failed", failure.javaClass.simpleName)
                        attached = false
                        false
                    }
                } else try {
                    manager.updateViewLayout(buttonRoot, params)
                    lastSlot = slot
                    lastDisplayBounds = display.bounds
                    true
                } catch (failure: RuntimeException) {
                    DebugLog.warn("overlay.move_button_failed", failure.javaClass.simpleName)
                    false
                }
            }

            fun remove() {
                if (!attached) return
                attached = false
                lastSlot = null
                lastDisplayBounds = null
                try {
                    manager.removeViewImmediate(buttonRoot)
                } catch (failure: RuntimeException) {
                    DebugLog.warn("overlay.remove_failed", failure.javaClass.simpleName)
                }
            }
        }

        private inner class CaptionRoot(context: Context) : LinearLayout(context) {
            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                post { if (host?.root === this) onEnvironmentChanged() }
            }
        }

        private inner class CaptionAdapter : BaseAdapter() {
            var entries: List<CaptionEntry> = emptyList()
            var fontSp: Int = style.fontSp
            var showTranslation: Boolean = style.showTranslation

            override fun getCount(): Int = entries.size
            override fun getItem(position: Int): Any = entries[position]
            override fun getItemId(position: Int): Long = entries[position].seq
            override fun hasStableIds(): Boolean = true

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val row = convertView as? CaptionRowView ?: CaptionRowView()
                row.bind(entries[position])
                return row
            }
        }

        private inner class CaptionRowView : LinearLayout(ui) {
            private val original = TextView(ui)
            private val translation = TextView(ui)
            private val hint = TextView(ui)

            init {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2), dp(6), dp(2), dp(8))
                original.setTextColor(SOURCE_WHITE)
                original.setTextSize(style.fontSp.toFloat())
                original.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                original.setLineSpacing(dp(2).toFloat(), 1f)
                translation.setTextColor(TRANSLATION_GREEN)
                translation.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                translation.setLineSpacing(dp(2).toFloat(), 1f)
                hint.setTextColor(HINT_COLOR)
                hint.setTextSize(12f)
                hint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                addView(original, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(translation, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }

            fun bind(entry: CaptionEntry) {
                original.text = entry.original
                original.textSize = style.fontSp.toFloat()
                original.contentDescription = "原文"
                val presented = CaptionPresentation.translation(entry, style.showTranslation)
                if (presented.text != null) {
                    translation.visibility = View.VISIBLE
                    translation.text = presented.text
                    translation.textSize = style.fontSp.toFloat()
                    translation.typeface = Typeface.create("sans-serif-medium",
                        if (presented.preview) Typeface.ITALIC else Typeface.NORMAL)
                    translation.alpha = if (presented.preview) 0.82f else 1f
                    translation.contentDescription = if (presented.preview) "译文预览" else "译文"
                } else {
                    translation.visibility = View.GONE
                    translation.text = ""
                }
                val showHint = style.showTranslation && presented.hint != null && (presented.text == null || presented.preview)
                if (showHint) {
                    hint.visibility = View.VISIBLE
                    hint.text = presented.hint
                    hint.contentDescription = "翻译状态"
                } else {
                    hint.visibility = View.GONE
                    hint.text = ""
                }
            }
        }
    }
}
