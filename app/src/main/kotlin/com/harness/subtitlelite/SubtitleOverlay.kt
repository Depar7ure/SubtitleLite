package com.harness.subtitlelite

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** 每次采集持有一个实例，所有入口均由服务在主线程调用。 */
internal class SubtitleOverlay(context: Context) {
    private companion object {
        const val TIMEOUT_MS = 7_000L
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val prefs = OverlaySettings.preferences(app)
    private var style = OverlaySettings.read(app)
    private var window: CaptionWindow? = null
    private var closed = false
    private var partial = ""
    private var finalized = ""
    private var translation = ""
    private var liveUntil = 0L
    private var pairUntil = 0L
    private val expire = Runnable { refresh() }
    private val styleChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        style = OverlaySettings.read(app)
        refresh()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(styleChanged)
    }

    fun render(partial: String, finalized: String, translation: String) {
        if (closed) return
        if (this.partial == partial && this.finalized == finalized && this.translation == translation) return
        // 轮询同一快照不续期。当前句继续出词时，也不能让上一句译文一直挂在屏幕上。
        val until = SystemClock.elapsedRealtime() + TIMEOUT_MS
        if (this.partial != partial) liveUntil = until
        if (this.finalized != finalized || this.translation != translation ||
            (this.partial.isNotEmpty() && partial.isEmpty())) pairUntil = until
        this.partial = partial
        this.finalized = finalized
        this.translation = translation
        refresh()
    }

    fun close() {
        if (closed) return
        closed = true
        prefs.unregisterOnSharedPreferenceChangeListener(styleChanged)
        main.removeCallbacks(expire)
        hide()
        partial = ""
        finalized = ""
        translation = ""
    }

    private fun hide() {
        window?.remove()
        window = null
    }

    private fun refresh() {
        main.removeCallbacks(expire)
        if (closed || !style.enabled) return hide()
        val now = SystemClock.elapsedRealtime()
        val live = if (now < liveUntil) partial else ""
        val previous = if (now < pairUntil) finalized else ""
        val translated = if (style.showTranslation && previous.isNotBlank()) translation else ""
        // 正在出词时，旧译文只和对应的定稿一起显示，不能看起来像当前句的翻译。
        val original = if (live.isBlank() || translated.isNotBlank()) previous else ""
        if ((live.isBlank() && original.isBlank()) || !OverlaySettings.allowed(app)) return hide()
        try {
            val target = window ?: CaptionWindow(windowContext()).also { window = it }
            target.show(live, original, translated)
            val next = minOf(if (live.isBlank()) Long.MAX_VALUE else liveUntil,
                if (original.isBlank()) Long.MAX_VALUE else pairUntil)
            main.postDelayed(expire, next - now)
        } catch (failure: RuntimeException) {
            // 授权可能刚被撤回、屏幕可能已移除。浮窗失败不能中止采集。
            DebugLog.warn("overlay.unavailable", failure.javaClass.simpleName)
            hide()
        }
    }

    private fun windowContext(): Context {
        if (Build.VERSION.SDK_INT < 30) return app
        val display = checkNotNull(app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
        return app.createDisplayContext(display).createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    }

    private inner class CaptionWindow(private val ui: Context) {
        private val manager = checkNotNull(ui.getSystemService(WindowManager::class.java))
        private val maxOpacity = if (Build.VERSION.SDK_INT >= 31) {
            ui.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch ?: 0.78f
        } else 0.78f
        private val params = LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_TOUCHABLE or LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                setFitInsetsIgnoringVisibility(true)
            }
        }
        private val strip = object : LinearLayout(ui) {
            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                // 窗口宽度和安全区由 WindowManager 重算；屏幕方向变化后重设边距和字号。
                post { if (window === this@CaptionWindow) { applied = null; refresh() } }
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        private val panel = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.rgb(8, 16, 19))
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
            strip.addView(this, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        }
        private val live = line(Color.WHITE)
        private val source = line(Color.WHITE)
        private val target = line(Color.rgb(170, 255, 227))
        private var applied: OverlaySettings? = null

        private fun dp(n: Int) = (n * ui.resources.displayMetrics.density).roundToInt()

        private fun line(color: Int) = TextView(ui).apply {
            setTextColor(color)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setSingleLine(true)
            // 长句保留刚说出的词，而非固定显示句首。
            ellipsize = TextUtils.TruncateAt.START
            panel.addView(this, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        }

        private fun TextView.caption(value: String) {
            visibility = if (value.isBlank()) View.GONE else View.VISIBLE
            if (text != value) text = value
        }

        fun show(partial: String, finalized: String, translation: String) {
            live.caption(partial)
            source.caption(finalized)
            target.caption(translation)
            if (applied != style) {
                live.textSize = style.fontSp.toFloat()
                source.textSize = style.fontSp.toFloat()
                target.textSize = style.fontSp.toFloat()
                strip.setPadding(dp(16), 0, dp(16), 0)
                params.alpha = minOf(style.opacity / 100f, maxOpacity, 0.78f)
                params.gravity = Gravity.CENTER_HORIZONTAL or when (style.position) {
                    OverlaySettings.TOP -> Gravity.TOP
                    OverlaySettings.CENTER -> Gravity.CENTER_VERTICAL
                    else -> Gravity.BOTTOM
                }
                params.y = when (style.position) {
                    OverlaySettings.TOP -> dp(22)
                    OverlaySettings.CENTER -> 0
                    else -> dp(if (ui.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 32 else 64)
                }
                if (strip.parent == null) manager.addView(strip, params) else manager.updateViewLayout(strip, params)
                applied = style
            }
        }

        fun remove() {
            strip.visibility = View.GONE
            if (strip.parent == null) return
            try {
                manager.removeViewImmediate(strip)
            } catch (failure: RuntimeException) {
                DebugLog.warn("overlay.remove_failed", failure.javaClass.simpleName)
            }
        }
    }
}
