package com.harness.subtitlelite

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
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
import android.text.TextPaint
import android.util.DisplayMetrics
import android.util.TypedValue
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
import kotlin.math.ceil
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
        const val CONTROL_FONT_SP = 12f
        const val CONTROL_PADDING_DP = 11
        const val CONTROL_CORNER_DP = 10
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
        // 窄屏先尝试缩短状态块标签（如「回看 +3」），再由几何换边/外部换行/分列与降级。
        ui.statusCompact = false
        var specs = ui.controlSpecs(kinds, state, compactStatus = false)
        if (kinds.contains(ButtonKind.READ_STATUS)) {
            val fullRow = specs.sumOf { it.width } + ui.gapPx * (specs.size - 1).coerceAtLeast(0)
            if (fullRow > display.safe.width) {
                ui.statusCompact = true
                specs = ui.controlSpecs(kinds, state, compactStatus = true)
            }
        }
        val frame = OverlayGeometry.layoutControls(
            display, activeAnchor, captionWidth, captionHeight, specs, ui.gapPx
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

    /**
     * 收起态专属控件只在这里按阅读状态生成：实时仅放大(+固定/移动，按设置)+有通知时状态块；
     * 回看才加「回到实时」与状态块；静默只保留放大；展开态不挂收起专属控件，保留外部收起。
     */
    private fun buttonKinds(state: OverlayReadState): List<ButtonKind> {
        if (!state.controlsVisible) return emptyList()
        return buildList {
            if (state.expanded) {
                if (style.moveMode == OverlaySettings.BUTTON) add(ButtonKind.MOVE)
                add(ButtonKind.EXPAND)
                return@buildList
            }
            if (state.onlyExpandButton) {
                add(ButtonKind.EXPAND)
                return@buildList
            }
            if (style.moveMode == OverlaySettings.BUTTON) add(ButtonKind.MOVE)
            add(ButtonKind.EXPAND)
            if (!state.following) {
                add(ButtonKind.RETURN_LIVE)
                add(ButtonKind.READ_STATUS)
            } else if (state.notice != null) {
                add(ButtonKind.READ_STATUS)
            }
        }
    }

    /** 一个公共入口同时复位横向阅读视口与阅读/未读状态，只触发一次 refresh，不递归回调。 */
    private fun returnLive() {
        if (closed || recognitionStopped) return
        cancelActiveGesture(false)
        host?.resetHorizontalReading()
        reader.returnLive()
        refresh()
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
                    if (silentEntry) {
                        host?.resetHorizontalReading()
                        reader.returnLive()
                    }
                }
                refresh()
            }
            ButtonKind.RETURN_LIVE -> returnLive()
            ButtonKind.READ_STATUS -> Unit
        }
    }

    private inner class OverlayHost(val ui: Context) {
        val manager: WindowManager = checkNotNull(ui.getSystemService(WindowManager::class.java))
        private val density = ui.resources.displayMetrics.density
        val touchPx: Int = (TOUCH_DP * density).roundToInt()
        val gapPx: Int = (GAP_DP * density).roundToInt()
        private val visualPx: Int = (VISUAL_DP * density).roundToInt()
        private val controlHorizontalPaddingPx: Int = dp(CONTROL_PADDING_DP)
        private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            color = SOURCE_WHITE
        }
        /** 本次 refresh 是否采用「回看 +N」短标签；窗口实际标签与测量共用同一选择。 */
        var statusCompact: Boolean = false
        private val maxOpacity = if (Build.VERSION.SDK_INT >= 31) {
            ui.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch ?: 0.78f
        } else 0.78f
        var lastClampReason: String? = null

        fun dp(value: Int): Int = (value * density).roundToInt()

        private val root = CaptionRoot(ui)
        private val header = LinearLayout(ui)
        private val headerTitle = TextView(ui)
        private val headerToggle = actionChip("原文+译文")
        private val headerReturn = actionChip("回到实时")
        private val headerCollapse = actionChip("收起")
        private val compact = FrameLayout(ui)
        private val compactFlow = CompactCaptionView(ui)
        private val liveView = TextView(ui)
        private val sourceView = TextView(ui)
        private val targetView = TextView(ui)
        private val listArea = FrameLayout(ui)
        private val listView = ListView(ui)
        private val listEmpty = TextView(ui)
        private val adapter = CaptionAdapter()
        private val buttons = LinkedHashMap<ButtonKind, OverlayControlWindow>()
        private var mainAttached = false
        private var mainParams: LayoutParams? = null
        private var lastMainWidth = -1
        private var lastMainHeight = -1
        private var lastMainX = Int.MIN_VALUE
        private var lastMainY = Int.MIN_VALUE
        private var lastMainAlpha = Float.NaN
        private var adapterVersion = Long.MIN_VALUE
        private var adapterSource: CaptionTextStyle? = null
        private var adapterTranslationStyle: CaptionTextStyle? = null
        private var adapterSourceColor = 0
        private var adapterTranslationColor = 0
        private var adapterHintColor = 0
        private var adapterTranslation = false
        private var appliedVisual: OverlayVisualStyle? = null
        private var appliedRoles: ThemeRoles? = null
        private var colors: OverlayColors = ThemeRules.overlayColors(ThemeRules.brandDark, glass = false)
        private var displaySourceColor: Int = CaptionTextStyle.SOURCE_DEFAULT
        private var displayTranslationColor: Int = CaptionTextStyle.TRANSLATION_DEFAULT
        private var sourceTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private var translationTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
            header.addView(headerToggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
            header.addView(headerReturn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
            header.addView(headerCollapse, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
            headerTitle.textSize = 13f
            headerTitle.setTextColor(SOURCE_WHITE)
            headerTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            headerTitle.isSingleLine = true
            headerTitle.ellipsize = TextUtils.TruncateAt.END
            headerTitle.gravity = Gravity.CENTER_VERTICAL
            headerReturn.setOnClickListener { returnLive() }
            headerToggle.setOnClickListener {
                if (closed || recognitionStopped) return@setOnClickListener
                val next = !history.snapshot().showTranslation
                if (history.setShowTranslation(next)) {
                    DebugLog.event("display.translation_toggle", "show=$next")
                    refresh()
                }
            }
            headerCollapse.setOnClickListener {
                cancelActiveGesture(false)
                reader.setExpanded(false)
                refresh()
            }
            header.setOnTouchListener { view, event ->
                if (!reader.expanded) false else handleTouch(event, view, GestureSurface.EXPANDED_HEADER)
            }
            root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)))

            compact.addView(compactFlow, FrameLayout.LayoutParams(lastCompactWidth - dp(28), ViewGroup.LayoutParams.WRAP_CONTENT))
            compactFlow.onReadingChanged = {
                reader.lockCompactReading()
                refresh()
            }
            compactFlow.onReturnedLive = {
                // CompactCaptionView 已在抬手时恢复自己的 following；这里只同步 reader，避免再次回调。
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
            headerToggle.setOnClickListener(null)
        }

        /**
         * 仅在视觉设置或系统主题色角色变化时重建 Drawable/Typeface：
         * 透明/玻璃预设只改变面板渐变、细描边与圆角，不做真实模糊或跨应用材质。
         */
        private fun applyVisualStyle() {
            val visual = style.visual
            val roles = AppTheme.roles(ui, visual.themeMode)
            if (visual == appliedVisual && roles == appliedRoles) return
            val c = ThemeRules.overlayColors(roles, visual.glass)
            colors = c
            appliedVisual = visual
            appliedRoles = roles
            displaySourceColor = OverlayStyleRules.readable(visual.source.colorArgb, c.contrastBase, 3.0)
            displayTranslationColor = OverlayStyleRules.readable(visual.translation.colorArgb, c.contrastBase, 3.0)
            sourceTypeface = OverlayFonts.resolve(ui, visual.source.fontKey)
            translationTypeface = OverlayFonts.resolve(ui, visual.translation.fontKey)
            val radius = dp(if (visual.glass) 18 else 10).toFloat()
            root.background = if (visual.glass) {
                GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(c.panelTop, c.panelBottom)).apply {
                    cornerRadius = radius
                    setStroke(dp(1), c.stroke)
                }
            } else {
                GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(c.panelBottom)
                }
            }
            root.clipToOutline = true
            headerTitle.setTextColor(c.controlText)
            listEmpty.setTextColor(c.hint)
            for (chip in listOf(headerToggle, headerReturn, headerCollapse)) {
                chip.setTextColor(c.accent)
                chip.background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(c.chipBg)
                    if (visual.glass) setStroke(dp(1), c.stroke)
                }
            }
        }

        fun prepareContent(
            state: OverlayReadState,
            display: DisplayGeometry,
            previous: OverlayReadState?
        ) {
            applyVisualStyle()
            val expanded = state.expanded && state.mainVisible
            header.visibility = if (expanded) View.VISIBLE else View.GONE
            listArea.visibility = if (expanded) View.VISIBLE else View.GONE
            val idle = !expanded && state.idleVisible
            compact.visibility = if (!expanded && (state.mainVisible || idle)) View.VISIBLE else View.GONE
            root.setPadding(dp(14), dp(if (expanded) 8 else 6), dp(14), dp(if (expanded) 7 else 6))
            updateTextViews(state, expanded)
            if (idle) {
                val target = AdaptiveOverlaySizing.idle(
                    display.safe, display.bounds, style.visual.widthPercent, style.visual.heightPercent
                )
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
                val maxWindowWidth = AdaptiveOverlaySizing.widthLimit(
                    display.safe.width, style.visual.widthPercent
                )
                val maxWindowHeight = minOf(
                    AdaptiveOverlaySizing.heightLimit(display.bounds, style.visual.heightPercent), display.safe.height
                )
                val maxViewportWidth = (maxWindowWidth - horizontalPadding).coerceAtLeast(1)
                val maxViewportHeight = (maxWindowHeight - verticalPadding).coerceAtLeast(1)
                val adaptive = state.following || lastCompactWidth == 0 ||
                    lastCompactWidth > maxWindowWidth || lastCompactHeight > maxWindowHeight
                // 主窗内部只保留字幕：不再测量/扣除收起状态行，也不为控件同步宽度或占位。
                val availableHeight = maxViewportHeight
                if (adaptive) {
                    val viewport = compactFlow.prepareAdaptive(
                        maxViewportWidth = maxViewportWidth,
                        maxViewportHeight = availableHeight,
                        minViewportHeight = minOf(availableHeight, (minOf(
                            AdaptiveOverlaySizing.scaledIdleHeight(style.visual.heightPercent), maxWindowHeight
                        ) - verticalPadding).coerceAtLeast(1)),
                        minViewportWidth = minOf(maxViewportWidth, (dp(160) - horizontalPadding).coerceAtLeast(1))
                    )
                    setCompactViewportWidth(viewport.width)
                } else {
                    val lockedWidth = (lastCompactWidth - horizontalPadding).coerceIn(1, maxViewportWidth)
                    val lockedHeight = (lastCompactHeight - verticalPadding).coerceIn(1, maxViewportHeight)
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
                    root.measuredHeight.coerceAtLeast(1) - verticalPadding, verticalPadding,
                    minWindowHeightPx = minOf(
                        AdaptiveOverlaySizing.scaledIdleHeight(style.visual.heightPercent), maxWindowHeight
                    ),
                    heightPercent = style.visual.heightPercent
                )
            }
            val entries = reader.frameRead().view.entries
            val liveEntry = reader.frameRead().live.finalEntry
            val versionChanged = adapterVersion != state.historyVersion
            val effectiveTranslation = state.showTranslation && state.translationEnabled
            val styleChanged = adapterSource != style.visual.source ||
                adapterTranslationStyle != style.visual.translation ||
                adapterSourceColor != displaySourceColor ||
                adapterTranslationColor != displayTranslationColor ||
                adapterHintColor != colors.hint ||
                adapterTranslation != effectiveTranslation
            // 列表仍按 historyVersion 换行；展开时实时最新段仅以同 seq 的 live.finalEntry 覆盖显示，
            // 不为每个 T/V 复制 200 条列表。没有 live 时清除覆盖，回退列表投影。
            val liveChanged = expanded && (
                adapter.liveEntry == null && liveEntry != null ||
                    adapter.liveEntry != null && liveEntry == null ||
                    adapter.liveEntry?.seq != liveEntry?.seq ||
                    adapter.liveEntry?.revision != liveEntry?.revision
                )
            if (versionChanged || styleChanged || liveChanged || adapter.entries !== entries) {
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
                adapter.liveEntry = if (expanded) liveEntry else null
                adapter.sourceStyle = style.visual.source
                adapter.translationStyle = style.visual.translation
                adapter.sourceColor = displaySourceColor
                adapter.translationColor = displayTranslationColor
                adapter.hintColor = colors.hint
                adapter.showTranslation = effectiveTranslation
                adapter.notifyDataSetChanged()
                adapterVersion = state.historyVersion
                adapterSource = style.visual.source
                adapterTranslationStyle = style.visual.translation
                adapterSourceColor = displaySourceColor
                adapterTranslationColor = displayTranslationColor
                adapterHintColor = colors.hint
                adapterTranslation = effectiveTranslation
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
            } else if (!expanded && adapter.liveEntry != null) {
                adapter.liveEntry = null
                adapter.notifyDataSetChanged()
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
                headerToggle.visibility = if (state.translationEnabled) View.VISIBLE else View.GONE
                headerToggle.text = if (state.showTranslation) "原文+译文" else "仅原文"
                headerToggle.contentDescription = if (state.showTranslation) "隐藏译文，仅显示原文" else "显示原文和译文"
                headerTitle.contentDescription = if (state.following) "实时字幕" else "回看，${state.unreadFinals} 条新字幕"
                listView.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
                listEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
                return
            }
            val showTranslation = state.showTranslation && state.translationEnabled
            val sourceDisplay = style.visual.source.copy(colorArgb = displaySourceColor)
            val translationDisplay = style.visual.translation.copy(colorArgb = displayTranslationColor)
            if (state.idleVisible) {
                compactFlow.bind(
                    emptyList(), sourceDisplay, translationDisplay,
                    sourceTypeface, translationTypeface, showTranslation
                )
                return
            }
            // 与首页共用选择器，只消费 observe 同一帧的 read；不再额外读取 history.snapshot()。
            val lines = CaptionDisplaySelector.compact(
                reader.frameRead(), state.following, state.showLivePartial, showTranslation
            )
            val items = lines.map { CompactCaptionItem(it.key, it.original, it.translation, it.draft) }
            compactFlow.bind(items, sourceDisplay, translationDisplay, sourceTypeface, translationTypeface, showTranslation)
        }

        fun resetHorizontalReading() = compactFlow.returnLive()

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
            // 主窗、状态块和每个独立按钮共用同一次计算出的实际 Alpha，
            // 不在 Drawable 与 Window 两处重复乘透明度（含静默态）。
            val effectiveAlpha = AdaptiveOverlaySizing.alpha(
                state.idleVisible, style.opacity / 100f, maxOpacity
            )
            if (state.mainVisible || state.idleVisible) {
                val params = mainParams ?: overlayParams(captionWidth, captionHeight).also { mainParams = it }
                params.width = captionWidth
                params.height = captionHeight
                params.x = frame.caption.left - display.bounds.left
                params.y = frame.caption.top - display.bounds.top
                params.alpha = effectiveAlpha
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
                val button = buttons.getOrPut(slot.kind) { OverlayControlWindow(slot.kind) }
                if (!button.apply(slot, state, display, effectiveAlpha)) {
                    ok = false
                    break
                }
            }
            if (!ok) {
                removeAll()
            }
            return ok
        }

        fun labelFor(kind: ButtonKind, state: OverlayReadState): Pair<String, String> = when (kind) {
            ButtonKind.MOVE -> if (moveFixed) "固定" to "字幕位置固定，点按切换为移动" else "移动" to "字幕位置可移动，点按切换为固定"
            ButtonKind.EXPAND -> if (reader.expanded) "收起" to "收起字幕历史" else "放大" to "放大字幕并查看历史"
            ButtonKind.RETURN_LIVE -> "回到实时" to "回到实时字幕并清除未读"
            ButtonKind.READ_STATUS -> {
                val label = CaptionPresentation.statusControlLabel(
                    state.following, state.unreadFinals, state.notice, statusCompact
                ) ?: "回看"
                val full = CaptionPresentation.readingStatus(
                    state.following, state.unreadFinals, state.notice
                ) ?: "实时字幕"
                label to full
            }
        }

        private fun measureLabelWidth(label: String): Int {
            // 字体缩放/屏幕变化都重新用实际字体度量，不把标签硬塞入固定圆形区域。
            labelPaint.textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, CONTROL_FONT_SP, ui.resources.displayMetrics
            )
            return ceil(labelPaint.measureText(label)).toInt().coerceAtLeast(0)
        }

        private fun widthProbe(label: String, state: OverlayReadState): String {
            if (state.following || state.unreadFinals <= 0) return label
            val number = state.unreadFinals.toString()
            val at = label.indexOf(number)
            if (at < 0) return label
            val digits = maxOf(3, number.length)
            return label.replaceRange(at, at + number.length, "8".repeat(digits))
        }

        /** 按每个控件自己的实际文字测量宽高；回看状态预留未读位数，9→10 不改变整排宽度。 */
        fun controlSpecs(
            kinds: List<ButtonKind>,
            state: OverlayReadState,
            compactStatus: Boolean
        ): List<ControlSpec> {
            val saved = statusCompact
            statusCompact = compactStatus
            try {
                return kinds.map { kind ->
                    val label = labelFor(kind, state).first
                    if (kind == ButtonKind.READ_STATUS) {
                        val measured = measureLabelWidth(widthProbe(label, state)) +
                            2 * controlHorizontalPaddingPx
                        ControlSpec(kind, measured.coerceAtLeast(dp(34)), visualPx)
                    } else {
                        val measured = measureLabelWidth(label) + 2 * controlHorizontalPaddingPx
                        ControlSpec(kind, maxOf(touchPx, measured), touchPx)
                    }
                }
            } finally {
                statusCompact = saved
            }
        }

        /**
         * 与 EXPAND/MOVE 同级的独立 WindowManager 小窗。可点击键有至少 48dp 透明触区，
         * 内部是独立圆角矩形；只读回看状态块设 FLAG_NOT_TOUCHABLE、不注册点击。
         */
        private inner class OverlayControlWindow(private val kind: ButtonKind) {
            private val buttonRoot = FrameLayout(ui)
            private val block = TextView(ui)
            private val params = overlayParams(touchPx, touchPx).apply {
                if (kind == ButtonKind.READ_STATUS) {
                    flags = flags or LayoutParams.FLAG_NOT_TOUCHABLE
                }
            }
            private var attached = false
            private var lastSlot: ButtonSlot? = null
            private var lastDisplayBounds: ScreenRect? = null
            private var lastAlpha: Float = Float.NaN
            private var lastLabel: String = ""
            private var lastVisualWidth = -1
            private var lastVisualHeight = -1
            private var lastControlBg = -1
            private var lastControlStroke = -1
            private var lastControlText = -1

            init {
                val clickable = kind != ButtonKind.READ_STATUS
                buttonRoot.isClickable = clickable
                buttonRoot.isFocusable = clickable
                buttonRoot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                buttonRoot.setBackgroundColor(Color.TRANSPARENT)
                block.gravity = Gravity.CENTER
                block.setTextColor(if (clickable) SOURCE_WHITE else HINT_COLOR)
                block.textSize = CONTROL_FONT_SP
                block.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                block.includeFontPadding = false
                block.isSingleLine = true
                block.setPadding(controlHorizontalPaddingPx, 0, controlHorizontalPaddingPx, 0)
                block.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                block.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(CONTROL_CORNER_DP).toFloat()
                    setColor(DARK_PANEL)
                    // 与主窗使用同一背景工厂参数：无绿色实心、无描边、无独立阴影。
                }
                buttonRoot.addView(block, FrameLayout.LayoutParams(visualPx, visualPx, Gravity.CENTER))
                if (clickable) {
                    buttonRoot.setOnClickListener { onRoundButton(kind) }
                }
            }

            fun apply(slot: ButtonSlot, state: OverlayReadState, display: DisplayGeometry, alpha: Float): Boolean {
                val (label, description) = labelFor(kind, state)
                val textWidth = measureLabelWidth(label) + 2 * controlHorizontalPaddingPx
                val visualWidth = maxOf(dp(34), textWidth)
                val visualHeight = visualPx
                if (block.text != label) block.text = label
                block.textSize = CONTROL_FONT_SP
                val textColor = if (kind == ButtonKind.READ_STATUS) colors.controlTextMuted else colors.controlText
                if (lastControlText != textColor) {
                    block.setTextColor(textColor)
                    lastControlText = textColor
                }
                val bg = colors.controlBg
                val stroke = if (style.visual.glass) colors.stroke else bg
                if (lastControlBg != bg || lastControlStroke != stroke) {
                    block.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(if (style.visual.glass) 14 else CONTROL_CORNER_DP).toFloat()
                        setColor(bg)
                        if (style.visual.glass) setStroke(dp(1), stroke)
                    }
                    lastControlBg = bg
                    lastControlStroke = stroke
                }
                if (block.layoutParams.width != visualWidth || block.layoutParams.height != visualHeight) {
                    block.layoutParams = FrameLayout.LayoutParams(visualWidth, visualHeight, Gravity.CENTER)
                }
                buttonRoot.contentDescription = description
                params.width = slot.rect.width
                params.height = slot.rect.height
                params.x = slot.rect.left - display.bounds.left
                params.y = slot.rect.top - display.bounds.top
                params.gravity = Gravity.TOP or Gravity.START
                params.alpha = alpha
                val dirty = !attached || lastSlot != slot || lastDisplayBounds != display.bounds ||
                    lastAlpha != alpha || lastLabel != label ||
                    lastVisualWidth != visualWidth || lastVisualHeight != visualHeight
                if (!dirty) return true
                return if (!attached) {
                    try {
                        manager.addView(buttonRoot, params)
                        attached = true
                        remember(slot, display, alpha, label, visualWidth, visualHeight)
                        true
                    } catch (failure: RuntimeException) {
                        DebugLog.warn("overlay.add_button_failed", failure.javaClass.simpleName)
                        attached = false
                        false
                    }
                } else try {
                    manager.updateViewLayout(buttonRoot, params)
                    remember(slot, display, alpha, label, visualWidth, visualHeight)
                    true
                } catch (failure: RuntimeException) {
                    DebugLog.warn("overlay.move_button_failed", failure.javaClass.simpleName)
                    remove()
                    false
                }
            }

            private fun remember(
                slot: ButtonSlot, display: DisplayGeometry, alpha: Float,
                label: String, visualWidth: Int, visualHeight: Int
            ) {
                lastSlot = slot
                lastDisplayBounds = display.bounds
                lastAlpha = alpha
                lastLabel = label
                lastVisualWidth = visualWidth
                lastVisualHeight = visualHeight
            }

            fun remove() {
                if (!attached) return
                attached = false
                lastSlot = null
                lastDisplayBounds = null
                lastAlpha = Float.NaN
                lastLabel = ""
                lastVisualWidth = -1
                lastVisualHeight = -1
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
            var liveEntry: CaptionEntry? = null
            var sourceStyle: CaptionTextStyle = CaptionTextStyle.sourceDefault
            var translationStyle: CaptionTextStyle = CaptionTextStyle.translationDefault
            var sourceColor: Int = CaptionTextStyle.SOURCE_DEFAULT
            var translationColor: Int = CaptionTextStyle.TRANSLATION_DEFAULT
            var hintColor: Int = HINT_COLOR
            var showTranslation: Boolean = false

            override fun getCount(): Int = entries.size
            private fun entryAt(position: Int): CaptionEntry {
                val base = entries[position]
                return liveEntry?.takeIf { it.seq == base.seq } ?: base
            }
            override fun getItem(position: Int): Any = entryAt(position)
            override fun getItemId(position: Int): Long = entryAt(position).seq
            override fun hasStableIds(): Boolean = true

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val row = convertView as? CaptionRowView ?: CaptionRowView()
                row.bind(entryAt(position))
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
                original.setTextColor(adapter.sourceColor)
                original.setTextSize(adapter.sourceStyle.fontSp.toFloat())
                original.typeface = sourceTypeface
                original.setLineSpacing(dp(2).toFloat(), 1f)
                translation.setTextColor(adapter.translationColor)
                translation.typeface = translationTypeface
                translation.setLineSpacing(dp(2).toFloat(), 1f)
                hint.setTextColor(adapter.hintColor)
                hint.setTextSize(12f)
                hint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                addView(original, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(translation, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }

            fun bind(entry: CaptionEntry) {
                original.text = entry.original
                original.textSize = adapter.sourceStyle.fontSp.toFloat()
                original.setTextColor(adapter.sourceColor)
                original.typeface = sourceTypeface
                original.contentDescription = "原文"
                val presented = CaptionPresentation.translation(entry, adapter.showTranslation)
                if (presented.text != null) {
                    translation.visibility = View.VISIBLE
                    translation.text = presented.text
                    translation.textSize = adapter.translationStyle.fontSp.toFloat()
                    translation.setTextColor(adapter.translationColor)
                    translation.typeface = Typeface.create(
                        translationTypeface,
                        if (presented.preview) Typeface.ITALIC else Typeface.NORMAL
                    )
                    translation.alpha = if (presented.preview) 0.82f else 1f
                    translation.contentDescription = if (presented.preview) "译文预览" else "译文"
                } else {
                    translation.visibility = View.GONE
                    translation.text = ""
                }
                val showHint = adapter.showTranslation && presented.hint != null && (presented.text == null || presented.preview)
                if (showHint) {
                    hint.visibility = View.VISIBLE
                    hint.text = presented.hint
                    hint.setTextColor(adapter.hintColor)
                    hint.contentDescription = "翻译状态"
                } else {
                    hint.visibility = View.GONE
                    hint.text = ""
                }
            }
        }
    }
}
