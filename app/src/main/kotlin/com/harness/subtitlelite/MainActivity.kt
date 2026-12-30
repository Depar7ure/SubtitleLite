package com.harness.subtitlelite

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private companion object {
        const val PERMISSIONS_REQUEST = 1
        const val PROJECTION_REQUEST = 2
        const val EXPORT_LOG_REQUEST = 3
        const val IMPORT_MODEL_REQUEST = 4
        const val OVERLAY_REQUEST = 5
        const val OVERLAY_AND_START_REQUEST = 6
        const val FONT_PICK_REQUEST = 7
        const val KEY_REQUEST_PENDING = "requestPending"
        const val KEY_PENDING_RECOGNITION = "pendingRecognition"
        const val KEY_MODEL_PICKER_PENDING = "modelPickerPending"
        const val EXPORT_HINT = "仅在手动保存时写入应用私有目录，每次覆盖上一份。"
        val exportingLog = AtomicBoolean(false)
        // 与模型中心共用同一把模型忙锁：下载、手动导入、移除期间首页也禁止采集并自动刷新。
        val importingModel = ExtraModels.busy
        @Volatile var modelImportMessage = ""
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var palette: ThemeRoles
    private val ink: Int get() = palette.onSurface
    private val muted: Int get() = palette.onSurfaceVariant
    private val accent: Int get() = palette.primary
    private val tint: Int get() = palette.secondaryContainer
    private val onTint: Int get() = palette.onSecondaryContainer
    private val onAccent: Int get() = palette.onPrimary
    private val canvasColor: Int get() = palette.surface
    private val warning: Int get() = palette.error
    private val cardColor: Int get() = palette.card
    private val outlineColor: Int get() = palette.outline
    private val refresh = object : Runnable {
        override fun run() {
            val state = CaptureService.state()
            render(state)
            // 仅在流式识别时缩短刷新周期；周期值不代表真实的屏幕显示延迟。
            val streaming = state.recording && state.recognition.phase == CaptureService.RecognitionPhase.READY
            main.postDelayed(this, if (streaming) 50L else 200L)
        }
    }

    private lateinit var status: TextView
    private lateinit var stateLabel: TextView
    private lateinit var placeholder: TextView
    private lateinit var meter: TextView
    private lateinit var guidance: TextView
    private lateinit var recognitionStatus: TextView
    private lateinit var partialCaption: TextView
    private lateinit var partialTranslation: TextView
    private lateinit var finalCaption: TextView
    private lateinit var translationCaption: TextView
    private lateinit var captionTranslationToggle: Switch
    private lateinit var modeOriginal: Button
    private lateinit var modeLocal: Button
    private lateinit var modeCloud: Button
    private lateinit var modeNote: TextView
    private var captionExpanded = false
    private lateinit var translationStatus: TextView
    private lateinit var captionHealth: TextView
    private lateinit var translationSummary: TextView
    private lateinit var translationSettings: Button
    private lateinit var overlaySwitch: Switch
    private lateinit var overlayStyle: Button
    private lateinit var overlayStatus: TextView
    private lateinit var permissions: TextView
    private lateinit var appSettings: Button
    private lateinit var modelCenter: Button
    private lateinit var modelStatus: TextView
    private lateinit var exportStatus: TextView
    private lateinit var primary: Button
    private lateinit var startCaptureOnly: Button
    private lateinit var importModel: Button
    private lateinit var notificationSettings: Button
    private lateinit var saveWav: Button
    private lateinit var saveLog: Button
    private var requestPending = false
    private var pendingRecognition = false
    private var modelPickerPending = false
    private var localMessage = ""
    private var modelPresent = false
    private var modelStorageError = ""
    private var wasImporting = false
    private var notificationsReady = false
    private var overlayReady = false
    private var diagnosticOpen = false
    private var pendingFontSlot: String? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        val initial = AppTheme.roles(this)
        setTheme(if (initial.isDark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        palette = AppTheme.roles(this)
        Persistence.initialize(applicationContext)
        requestPending = savedInstanceState?.getBoolean(KEY_REQUEST_PENDING) ?: false
        pendingRecognition = savedInstanceState?.getBoolean(KEY_PENDING_RECOGNITION) ?: false
        modelPickerPending = savedInstanceState?.getBoolean(KEY_MODEL_PICKER_PENDING) ?: false
        diagnosticOpen = savedInstanceState?.getBoolean("diagnosticOpen") ?: false

        val scroll = ScrollView(this).apply {
            id = android.R.id.list
            setBackgroundColor(canvasColor)
            isFillViewport = true
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val edge = dp(maxOf(18, (resources.configuration.screenWidthDp - 620) / 2))
            setPadding(edge, dp(18), edge, dp(30))
        }
        scroll.addView(panel)
        // target 37 强制贴边布局，需要避开系统栏和刘海。
        if (Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener { view, insets ->
                val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
                insets
            }
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 30) {
            val appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val wanted = if (palette.isDark) 0 else appearance
            window.insetsController?.setSystemBarsAppearance(wanted, appearance)
        }

        val header = row(panel)
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_capture)
            setColorFilter(accent)
            background = rounded(tint)
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }, dp(36), dp(36))
        addText(header, "SubtitleLite", 23, 0, ink, true).apply {
            setPadding(dp(10), 0, 0, 0)
        }
        addText(header, BuildConfig.VERSION_NAME, 12, 0).layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)

        val preview = section(panel, 18)
        val heading = row(preview)
        addText(heading, "实时字幕", 17, 0, ink, true)
        stateLabel = addText(heading, "", 14, 0, accent, true).apply { gravity = Gravity.END }
        placeholder = addText(preview, "", 17, 12, muted).apply {
            minHeight = dp(64)
            gravity = Gravity.CENTER_VERTICAL
        }
        partialCaption = caption(preview, 20, ink)
        partialTranslation = caption(preview, 18, accent)
        finalCaption = caption(preview, 18, ink)
        translationCaption = caption(preview, 18, accent)
        for (view in listOf(partialCaption, partialTranslation, finalCaption, translationCaption)) {
            view.setOnClickListener {
                captionExpanded = !captionExpanded
                render()
            }
        }
        addText(preview, "点按字幕可展开或收起全文；首页省略显示不改写正文。", 12, 2)
        status = addText(preview, "", 14, 10)
        translationStatus = addText(preview, "", 13, 4, accent)
        captionHealth = addText(preview, "", 13, 4, warning)
        captionTranslationToggle = Switch(this).apply {
            text = "显示译文（仅影响显示）"
            textSize = 15f
            setTextColor(ink)
            minHeight = dp(48)
            switchPadding = dp(8)
            setOnClickListener { toggleDisplayTranslation(isChecked) }
            addView(preview, this, 4)
        }
        addText(preview, "运行时切换只隐藏或显示译文；翻译请求、云端授权、已完成译文与历史都保持。", 12, 0)
        guidance = addText(panel, "", 14, 10, warning).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        primary = addButton(panel, "开始字幕", 12) {
            if (CaptureService.state().canStop) {
                localMessage = ""
                CaptureService.requestStop()
                render()
            } else beginCapture(withRecognition = true)
        }.apply {
            textSize = 18f
            minHeight = dp(56)
            setTextColor(onAccent)
        }
        addText(panel, "每次开始需授权系统投屏。只取允许采集的播放音频，不录麦克风或画面。可从通知栏停止。", 13, 8)

        // 首页直接三选一，仍只写 TranslationSettings.mode；运行中不热切换，停止后再启动生效。
        val quick = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addView(panel, quick, 8)
        modeOriginal = addButton(quick, "仅原文", 0) { selectCaptureMode(0) }
        modeLocal = addButton(quick, "本地翻译", 0) { selectCaptureMode(1) }
        modeCloud = addButton(quick, "云端翻译", 0) { selectCaptureMode(2) }
        for (button in listOf(modeOriginal, modeLocal, modeCloud)) {
            button.layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            button.textSize = 15f
            button.setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        modeNote = addText(panel, "", 13, 4)

        val options = section(panel, 16)
        val mode = row(options)
        translationSummary = addText(mode, "", 15, 0, ink, true)
        translationSettings = addButton(mode, "翻译设置", 0) {
            startActivity(Intent(this, TranslationSettingsActivity::class.java))
        }
        addText(options, "只看原文可关闭翻译。云端翻译默认只发送定稿文字；只有单独勾选“允许云端预译未定稿片段”并确认后才会发送临时原文，均不上传音频。", 13, 4)
        addText(options, "字幕按句分行，译文到达后才显示。长按可拖动，横滑可跨句回看。点 ⇅ 展开本次会话，最多保留 200 段，停止后关闭浮窗。", 13, 4)
        divider(options)
        val display = row(options, 8)
        overlaySwitch = Switch(this).apply {
            text = "悬浮字幕"
            textSize = 16f
            setTextColor(ink)
            minHeight = dp(48)
            switchPadding = dp(8)
            setOnClickListener {
                if (isChecked && !OverlaySettings.allowed(this@MainActivity)) {
                    isChecked = false
                    promptOverlay(startAfter = false)
                } else {
                    OverlaySettings.setEnabled(this@MainActivity, isChecked)
                    refreshOptions()
                }
            }
            display.addView(this, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(12) })
        }
        overlayStyle = addButton(display, "字幕样式", 0, ::editStyle)
        overlayStatus = addText(options, "", 13, 4)
        addButton(options, "运行日志", 8) { startActivity(LogsActivity.logsIntent(this)) }
        addButton(options, "会话记录", 0) { startActivity(LogsActivity.transcriptsIntent(this)) }

        val models = section(panel, 12)
        addText(models, "本机模型", 17, 0, ink, true)
        modelStatus = addText(models, "", 14, 6)
        importModel = addButton(models, "导入识别模型 ZIP", 10, ::requestModelImport)
        modelCenter = addButton(models, "模型中心 · 下载或导入", 8, ::openModelCenter)

        val access = section(panel, 12)
        addText(access, "权限与使用提示", 17, 0, ink, true)
        permissions = addText(access, "", 14, 6)
        appSettings = addButton(access, "打开应用权限设置", 8) {
            openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        notificationSettings = addButton(access, "打开通知设置", 8) {
            openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
        addText(access, "跨应用采集时请选择整个屏幕，并保持亮屏。锁屏或省电限制可能中断采集，重新开始即可。部分播放器会禁止采音或隐藏浮窗。", 13, 10)

        val tools = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun diagnosticTitle() = if (diagnosticOpen) "收起采集诊断" else "展开采集诊断"
        val toggle = addButton(panel, diagnosticTitle(), 12) {}
        toggle.setOnClickListener {
            diagnosticOpen = !diagnosticOpen
            tools.visibility = if (diagnosticOpen) View.VISIBLE else View.GONE
            toggle.text = diagnosticTitle()
            render()
        }
        tools.visibility = if (diagnosticOpen) View.VISIBLE else View.GONE
        addView(panel, tools, 0)
        startCaptureOnly = addButton(tools, "仅开始采集（不识别）", 10) { beginCapture(withRecognition = false) }
        if (BuildConfig.DEBUG) {
            DebugLog.event("activity.opened")
            meter = addText(tools, "", 14, 10)
            recognitionStatus = addText(tools, "", 14, 6)
            saveWav = addButton(tools, "保存最近 10 秒 WAV（调试）", 12) {
                CaptureService.requestWav()
                render()
            }
            exportStatus = addText(tools, EXPORT_HINT, 13, 4)
            saveLog = addButton(tools, "导出运行日志（TXT）", 12, ::requestLogExport)
            addText(tools, "仅保留本次进程最近 1000 条运行记录，不含音频、字幕和密钥。请在关闭进程前导出。", 13, 4)
        }
        refreshOptions()
    }

    override fun onResume() {
        super.onResume()
        refreshOptions()
    }

    override fun onStart() {
        super.onStart()
        main.post(refresh)
    }

    override fun onStop() {
        main.removeCallbacks(refresh)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_REQUEST_PENDING, requestPending)
        outState.putBoolean(KEY_PENDING_RECOGNITION, pendingRecognition)
        outState.putBoolean(KEY_MODEL_PICKER_PENDING, modelPickerPending)
        outState.putBoolean("diagnosticOpen", diagnosticOpen)
        super.onSaveInstanceState(outState)
    }

    private fun hasRecordPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun refreshOptions() {
        val style = OverlaySettings.read(this)
        overlayReady = OverlaySettings.allowed(this)
        notificationsReady = CaptureService.notificationsVisible(this)
        val audio = hasRecordPermission()
        val floating = style.enabled && overlayReady
        overlaySwitch.isChecked = floating
        val position = arrayOf("顶部", "居中", "底部")[style.position]
        val contents = if (style.showTranslation) "原文和可用译文" else "仅原文"
        val movement = if (style.moveMode == OverlaySettings.BUTTON) "悬浮按钮" else "长按字幕条"
        val heightSummary = if (style.visual.heightProgress != null) "高度上限自选"
            else if (style.visual.heightPercent == 100) "高度自动" else "高度自动（旧版上限 ${style.visual.heightPercent}%）"
        overlayStatus.text = when {
            floating -> "$position · 原文 ${style.visual.source.fontSp}sp / 译文 ${style.visual.translation.fontSp}sp" +
                " · 宽度 ${style.visual.widthPercent}% · $heightSummary · 不透明度 ${style.opacity}% · $contents · $movement"
            style.enabled -> "悬浮窗未授权，当前仅在应用内显示。"
            else -> "仅在应用内显示。打开后可在其他应用上方看字幕。"
        }
        fun granted(value: Boolean) = if (value) "已开启" else "未开启"
        permissions.text = "录音${granted(audio)} · 通知${granted(notificationsReady)} · 悬浮窗${granted(overlayReady)}"
        notificationSettings.visibility = if (notificationsReady) View.GONE else View.VISIBLE
        appSettings.visibility = if (audio) View.GONE else View.VISIBLE
        translationSummary.text = TranslationSettings.summary(this)
        // 只检查结构（目录、固定成员名与长度）。完整性需要读取约 200 MB，由服务在后台校验。
        // 首次初始化与旧目录迁移只是本地元数据操作；模型任务进行中不并发初始化。
        if (!importingModel.get()) {
            modelStorageError = try {
                ModelStoragePolicy.initialize(filesDir)
                ""
            } catch (failure: IOException) {
                failure.message ?: "模型目录初始化失败，请重试。"
            } catch (failure: RuntimeException) {
                "模型目录初始化失败，请重试。"
            }
        }
        modelPresent = modelStorageError.isEmpty() && ModelPack.hasModel(this)
        wasImporting = importingModel.get()
        render()
    }

    /** 所有进入模型中心的入口都先清掉一次性导入提示，返回后按当前模型状态重新显示，避免旧文案压过新状态。 */
    private fun openModelCenter() {
        modelImportMessage = ""
        startActivity(Intent(this, ModelCenterActivity::class.java))
    }

    private fun modeName(mode: Int): String = when (mode) {
        0 -> "仅原文"
        2 -> "云端翻译"
        else -> "本地翻译"
    }

    /** 首页三选一只写既有翻译方式；云端未授权/已撤销时进入原设置页重新确认。 */
    private fun selectCaptureMode(mode: Int) {
        val state = CaptureService.state()
        if (state.busy || state.recording) return
        if (mode == 2 && !TranslationSettings.selectMode(this, 2)) {
            localMessage = "云端翻译需要先在设置页确认服务并保存授权；切出云端会撤销已有授权。"
            startActivity(Intent(this, TranslationSettingsActivity::class.java)
                .putExtra(TranslationSettings.EXTRA_PREFERRED_MODE, 2))
            render()
            return
        }
        if (!TranslationSettings.selectMode(this, mode)) {
            localMessage = LanguageSettings.validateSettings(
                mode, TranslationSettings.source(this), TranslationSettings.target(this)
            ) ?: "未能保存翻译方式，请重试。"
            render()
            return
        }
        localMessage = ""
        refreshOptions()
    }

    private fun openSettings(intent: Intent) {
        try {
            localMessage = ""
            startActivity(intent)
        } catch (_: RuntimeException) {
            localMessage = "无法打开设置，请在系统应用管理中选择 SubtitleLite。"
            render()
        }
    }

    /**
     * 运行中只改变会话显示开关，不触碰翻译路由、授权或请求；无会话时改的是下一次会话的默认显示。
     */
    private fun toggleDisplayTranslation(checked: Boolean) {
        val live = CaptureService.state().captionRead.live
        if (!live.closed) {
            if (!CaptureService.setShowTranslation(checked)) {
                // 会话恰已关闭：回落到默认偏好，不追写已关闭的历史。
                OverlaySettings.read(this).copy(showTranslation = checked).saveStyle(this)
            }
        } else {
            OverlaySettings.read(this).copy(showTranslation = checked).saveStyle(this)
        }
        DebugLog.event("display.translation_toggle", "show=$checked")
        render()
    }

    /** 系统文档 picker 只选字体；选完由 OverlayFonts 立即复制并校验到私有目录，不保留外部 URI。 */
    private fun requestFontImport(slot: String) {
        try {
            pendingFontSlot = slot
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("font/ttf", "font/otf", "application/x-font-ttf", "application/x-font-otf", "application/octet-stream")
                )
            startActivityForResult(picker, FONT_PICK_REQUEST)
        } catch (_: RuntimeException) {
            pendingFontSlot = null
            localMessage = "无法打开系统字体文件选择器。"
            render()
        }
    }

    private fun importFontFrom(uri: Uri, slot: String) {
        localMessage = "正在读取并校验字体…"
        render()
        val context = applicationContext
        val work = Runnable {
            val result = try {
                val key = OverlayFonts.import(context, uri, slot)
                val saved = OverlaySettings.read(context)
                val visual = if (slot == "source") saved.visual.copy(source = saved.visual.source.copy(fontKey = key))
                else saved.visual.copy(translation = saved.visual.translation.copy(fontKey = key))
                saved.copy(visual = visual).saveStyle(context)
                DebugLog.event("font.imported", "slot=$slot")
                if (slot == "source") "原文字体已导入并保存到应用私有目录。" else "译文字体已导入并保存到应用私有目录。"
            } catch (_: IOException) {
                DebugLog.warn("font.import_failed", "slot=$slot reason=io_or_validation")
                "字体导入失败：请选择有效的 TTF/OTF 字体（不超过 16 MB）。原设置保持。"
            } catch (_: RuntimeException) {
                DebugLog.warn("font.import_failed", "slot=$slot reason=system")
                "字体导入失败：系统拒绝访问所选文件。原设置保持。"
            }
            main.post {
                if (!isDestroyed) {
                    localMessage = result
                    refreshOptions()
                }
            }
        }
        try {
            Thread(work, "SubtitleLite-FontImport").start()
        } catch (_: RuntimeException) {
            localMessage = "无法启动字体导入。"
            render()
        }
    }

    private fun beginCapture(withRecognition: Boolean) {
        if (requestPending || modelPickerPending || CaptureService.state().busy) return
        if (importingModel.get()) {
            localMessage = "请等待模型下载、导入或移除完成后再开始采集。"
            render()
            return
        }
        if (withRecognition && modelStorageError.isNotEmpty()) {
            AlertDialog.Builder(this).setTitle("模型目录尚未就绪")
                .setMessage("模型目录初始化未完成：$modelStorageError\n已保留原模型文件。请打开模型中心查看并重试。")
                .setPositiveButton("打开模型中心") { _, _ -> openModelCenter() }
                .setNegativeButton("取消", null).show()
            return
        }
        if (withRecognition && !modelPresent) {
            AlertDialog.Builder(this).setTitle("先获取中英识别模型")
                .setMessage("可在模型中心点按下载（约 200 MB，仅点击后联网并校验固定 SHA-256），或手动导入 v1.0.0 Release 的官方原始模型 ZIP。仅检测播放器能否采音时，可使用下方的采集诊断。")
                .setPositiveButton("打开模型中心") { _, _ -> openModelCenter() }
                .setNeutralButton("导入 ZIP") { _, _ -> requestModelImport() }
                .setNegativeButton("取消", null).show()
            return
        }
        localMessage = ""
        pendingRecognition = withRecognition
        val permissions = mutableListOf<String>()
        if (!hasRecordPermission()) permissions.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (permissions.isEmpty()) {
            checkOverlayBeforeProjection()
            return
        }
        requestPending = true
        DebugLog.event("permissions.requested", "count=${permissions.size}")
        render()
        requestPermissions(permissions.toTypedArray(), PERMISSIONS_REQUEST)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSIONS_REQUEST) return
        requestPending = false
        DebugLog.event("permissions.result", "record=${hasRecordPermission()} notification=${CaptureService.notificationsVisible(this)}")
        when {
            grantResults.isEmpty() -> localMessage = "已取消权限申请。"
            !hasRecordPermission() -> localMessage = "未授予系统要求的录音权限。若无法再次申请，请在应用权限中开启。" +
                "本应用不会采集麦克风。"
            !CaptureService.notificationsVisible(this) ->
                localMessage = "未开启采集通知。为保证采集可见，请先在通知设置中开启。"
            else -> checkOverlayBeforeProjection()
        }
        refreshOptions()
    }

    private fun checkOverlayBeforeProjection() {
        if (!CaptureService.notificationsVisible(this)) {
            localMessage = "请先在通知设置中开启采集通知，以便随时停止。"
            refreshOptions()
            return
        }
        // 仅采集不产生字幕；已明确选择应用内显示时不反复索要可选权限。
        if (pendingRecognition && (!OverlaySettings.hasChoice(this) ||
                (OverlaySettings.read(this).enabled && !OverlaySettings.allowed(this)))) {
            promptOverlay(startAfter = true)
        } else requestProjection()
    }

    @Suppress("DEPRECATION")
    private fun promptOverlay(startAfter: Boolean) {
        val allowed = OverlaySettings.allowed(this)
        val dialog = AlertDialog.Builder(this).setTitle("在其他应用上方显示字幕？")
            .setMessage("长按字幕条可拖动，横滑可回看完整原文和译文。点 ⇅ 展开本次会话，向上翻阅时新句不会抢走位置。浮窗和按钮触区外仍交给下层播放器。" +
                if (allowed) "可随时从首页关闭。" else "请在系统设置中为 SubtitleLite 允许「显示在其他应用上层」，然后返回。")
            .setPositiveButton(if (allowed) "开启悬浮字幕" else "去授权") { _, _ ->
                if (OverlaySettings.allowed(this)) {
                    OverlaySettings.setEnabled(this, true)
                    refreshOptions()
                    if (startAfter) requestProjection()
                } else {
                    try {
                        requestPending = true
                        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                        startActivityForResult(intent, if (startAfter) OVERLAY_AND_START_REQUEST else OVERLAY_REQUEST)
                    } catch (_: RuntimeException) {
                        requestPending = false
                        localMessage = "无法打开悬浮窗设置。请在系统中手动开启，或选择仅在应用内显示。"
                    }
                    render()
                }
            }
            .setNegativeButton("取消", null)
        if (startAfter) dialog.setNeutralButton("仅应用内") { _, _ ->
            OverlaySettings.setEnabled(this, false)
            refreshOptions()
            requestProjection()
        }
        dialog.show()
    }

    @Suppress("DEPRECATION")
    private fun requestProjection() {
        if (requestPending || CaptureService.state().busy) return
        if (!hasRecordPermission() || !CaptureService.notificationsVisible(this)) {
            localMessage = "录音或通知权限已关闭，请开启后再试。"
            render()
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            localMessage = "设备没有提供系统投屏服务。"
            render()
            return
        }
        // 为跨应用采集请求整个默认显示屏；不创建虚拟显示屏。
        try {
            val consent = if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent()
            }
            requestPending = true
            DebugLog.event("projection.requested")
            startActivityForResult(consent, PROJECTION_REQUEST)
        } catch (failure: RuntimeException) {
            requestPending = false
            DebugLog.warn("projection.request_failed", failure.javaClass.simpleName)
            localMessage = "无法打开系统投屏授权。"
        }
        render()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == FONT_PICK_REQUEST) {
            val slot = pendingFontSlot
            pendingFontSlot = null
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null && slot != null) importFontFrom(uri, slot) else render()
            return
        }
        if (requestCode == OVERLAY_REQUEST || requestCode == OVERLAY_AND_START_REQUEST) {
            requestPending = false
            // 系统设置页的 resultCode 并不表示授权结果。
            val granted = OverlaySettings.allowed(this)
            OverlaySettings.setEnabled(this, granted)
            localMessage = if (granted) "" else "悬浮窗未授权。可重新开启，或直接使用应用内字幕。"
            refreshOptions()
            if (requestCode == OVERLAY_AND_START_REQUEST) {
                if (granted) requestProjection() else {
                    AlertDialog.Builder(this).setTitle("仅在应用内显示字幕？")
                        .setMessage("未获得悬浮窗权限。你仍可在此页查看实时字幕。")
                        .setPositiveButton("继续") { _, _ -> localMessage = ""; requestProjection() }
                        .setNegativeButton("取消", null).show()
                }
            }
            return
        }
        if (requestCode == EXPORT_LOG_REQUEST) {
            if (BuildConfig.DEBUG && resultCode == RESULT_OK) {
                data?.data?.let { exportLog(it) }
            }
            return
        }
        if (requestCode == IMPORT_MODEL_REQUEST) {
            modelPickerPending = false
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) importModelFrom(uri) else render()
            return
        }
        if (requestCode != PROJECTION_REQUEST) return
        requestPending = false
        DebugLog.event("projection.result", "granted=${resultCode == RESULT_OK && data != null}")
        when {
            resultCode != RESULT_OK || data == null -> localMessage = "系统投屏未授权，未开始采集。"
            !CaptureService.notificationsVisible(this) || !hasRecordPermission() ->
                localMessage = "录音或通知权限已关闭，未开始采集。"
            importingModel.get() -> localMessage = "请等待模型任务完成后再开始采集。"
            else -> {
                localMessage = ""
                CaptureService.requestStart(this, resultCode, data, pendingRecognition)
            }
        }
        render()
    }

    @Suppress("DEPRECATION")
    private fun requestModelImport() {
        if (requestPending || modelPickerPending || CaptureService.state().busy || importingModel.get()) return
        val source = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES,
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        try {
            modelPickerPending = true
            startActivityForResult(source, IMPORT_MODEL_REQUEST)
        } catch (failure: RuntimeException) {
            modelPickerPending = false
            DebugLog.warn("asr.import_picker_failed", failure.javaClass.simpleName)
            modelImportMessage = "无法打开系统文件选择器。"
        }
        render()
    }

    private fun importModelFrom(uri: Uri) {
        if (requestPending || CaptureService.state().busy || !importingModel.compareAndSet(false, true)) return
        modelImportMessage = "正在导入并校验识别模型，请稍候。"
        wasImporting = true
        render()
        val context = applicationContext
        val work = Runnable {
            DebugLog.event("asr.import_started")
            try {
                ModelPack.importFromZip(context, uri)
                modelImportMessage = "模型已校验并导入，可开始端侧识别。"
                DebugLog.event("asr.import_completed")
            } catch (failure: IOException) {
                val existing = try {
                    ModelPack.installedDir(context).exists()
                } catch (_: SecurityException) {
                    false
                }
                modelImportMessage = if (existing) {
                    "检测到已有模型目录，未覆盖。若目录不完整，请在模型中心移除后重试；已安装的模型会在启动时校验。"
                } else {
                    failure.message?.takeIf { it.isNotBlank() }?.let { "导入失败：$it" }
                        ?: "导入失败。请确认所选 ZIP 与本版匹配、文件可读且剩余空间充足。"
                }
                DebugLog.warn("asr.import_failed", if (existing) "reason=target_exists" else "reason=io_or_validation")
            } catch (failure: RuntimeException) {
                modelImportMessage = "导入失败：系统拒绝访问所选文件或应用存储。"
                DebugLog.warn("asr.import_failed", "reason=system")
            } finally {
                importingModel.set(false)
            }
        }
        try {
            Thread(work, "SubtitleLite-ModelImport").start()
        } catch (failure: RuntimeException) {
            modelImportMessage = "无法启动模型导入。"
            importingModel.set(false)
            DebugLog.warn("asr.import_failed", "reason=worker_start")
            render()
        }
    }

    @Suppress("DEPRECATION")
    private fun requestLogExport() {
        if (!BuildConfig.DEBUG || exportingLog.get()) return
        val name = "SubtitleLite-${Instant.now().toString().substring(0, 19).replace(':', '-')}-UTC.txt"
        val destination = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain").putExtra(Intent.EXTRA_TITLE, name)
        try {
            startActivityForResult(destination, EXPORT_LOG_REQUEST)
        } catch (failure: RuntimeException) {
            DebugLog.warn("log.export_picker_failed", failure.javaClass.simpleName)
            localMessage = "无法打开系统文件选择器。"
            render()
        }
    }

    private fun exportLog(uri: Uri) {
        if (!exportingLog.compareAndSet(false, true)) return
        localMessage = "正在导出运行日志…"
        render()
        DebugLog.event("log.export_requested")
        val content = DebugLog.snapshot()
        val resolver = applicationContext.contentResolver
        val work = Runnable {
            val result = try {
                val out = resolver.openOutputStream(uri, "wt") ?: throw IOException("Output unavailable")
                out.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                DebugLog.event("log.export_completed")
                "已导出 TXT 运行日志。"
            } catch (failure: IOException) {
                DebugLog.warn("log.export_failed", failure.javaClass.simpleName)
                "导出失败：无法写入所选位置。"
            } catch (failure: RuntimeException) {
                DebugLog.warn("log.export_failed", failure.javaClass.simpleName)
                "导出失败：请确认所选位置可写。"
            } finally {
                exportingLog.set(false)
            }
            main.post {
                if (!isDestroyed) {
                    localMessage = result
                    render()
                }
            }
        }
        try {
            Thread(work, "SubtitleLite-LogExport").start()
        } catch (failure: RuntimeException) {
            exportingLog.set(false)
            DebugLog.warn("log.export_start_failed", failure.javaClass.simpleName)
            localMessage = "无法启动日志导出。"
            render()
        }
    }

    private fun editStyle() {
        val saved = OverlaySettings.read(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(8))
        }
        var sourceStyle = saved.visual.source
        var translationStyle = saved.visual.translation
        var widthPercent = saved.visual.widthPercent
        var heightPercent = saved.visual.heightPercent
        var heightExplicit = saved.visual.heightProgress != null
        var syncingHeightSlider = false
        var refreshSizePreview: () -> Unit = {}
        var themeMode = saved.visual.themeMode
        var glass = saved.visual.glass
        var lightStrips = saved.visual.lightStrips
        var boundaryProfile = saved.visual.boundaryProfile
        var dialog: AlertDialog? = null
        var readVisual: () -> OverlayVisualStyle? = { null }
        var saveAndDismiss: (OverlayVisualStyle) -> OverlaySettings? = { null }
        var previewSourceTypeface: Typeface? = null
        var previewSourceFontKey: String? = null
        var previewTranslationTypeface: Typeface? = null
        var previewTranslationFontKey: String? = null

        val previewSource = addText(body, "原文示例 Aa 你好", 18, 10, Color.WHITE)
        val previewTranslation = addText(body, "译文示例 Hello 你好", 18, 2, Color.WHITE)
        fun refreshPreview() {
            val c = ThemeRules.overlayColors(AppTheme.roles(this, themeMode), glass)
            val bg = c.contrastBase
            val stripBg = if (lightStrips) OverlayCaptionMeasure.LIGHT_STRIP else bg
            previewSource.textSize = sourceStyle.fontSp.toFloat()
            previewSource.setTextColor(OverlayStyleRules.readable(sourceStyle.colorArgb, bg, 3.0))
            if (previewSourceTypeface == null || previewSourceFontKey != sourceStyle.fontKey) {
                previewSourceTypeface = OverlayFonts.resolve(this, sourceStyle.fontKey, regular = lightStrips)
                previewSourceFontKey = sourceStyle.fontKey
            }
            previewSource.typeface = previewSourceTypeface
            for (sample in listOf(previewSource, previewTranslation)) {
                sample.includeFontPadding = false
                sample.background = GradientDrawable().apply { cornerRadius = dp(7).toFloat(); setColor(stripBg) }
                sample.setPadding(dp(7), dp(1), dp(7), dp(1))
                sample.setShadowLayer(dp(1).toFloat(), 0f, dp(1) * 0.4f, 0xD0000000.toInt())
            }
            previewTranslation.textSize = translationStyle.fontSp.toFloat()
            previewTranslation.setTextColor(OverlayStyleRules.readable(translationStyle.colorArgb, bg, 3.0))
            if (previewTranslationTypeface == null || previewTranslationFontKey != translationStyle.fontKey) {
                previewTranslationTypeface = OverlayFonts.resolve(this, translationStyle.fontKey, regular = lightStrips)
                previewTranslationFontKey = translationStyle.fontKey
            }
            previewTranslation.typeface = previewTranslationTypeface
            refreshSizePreview()
        }

        fun slider(name: String, suffix: String, low: Int, high: Int, initial: Int, changed: (Int) -> Unit): SeekBar {
            val label = addText(body, "$name   $initial$suffix", 14, 12, ink, true)
            return SeekBar(this).apply {
                contentDescription = name
                min = low
                max = high
                progress = initial
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = progressTintList
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                        label.text = "$name   $value$suffix"
                        changed(value)
                        refreshPreview()
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar) = Unit
                })
                body.addView(this, MATCH_PARENT, dp(48))
            }
        }

        fun swatchRow(choices: List<Pair<String, Int>>, current: () -> Int, choose: (Int) -> Unit): () -> Unit {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val entries = mutableListOf<Pair<Button, Int>>()
            val refresh: () -> Unit = {
                for ((button, color) in entries) {
                    val selected = color == current()
                    button.background = GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        setColor(color)
                        setStroke(dp(if (selected) 3 else 1), if (selected) accent else outlineColor)
                    }
                }
            }
            for ((name, color) in choices) {
                val button = Button(this).apply {
                    text = ""
                    isAllCaps = false
                    minWidth = 0
                    minHeight = 0
                    stateListAnimator = null
                    contentDescription = name
                    setOnClickListener {
                        choose(color)
                        refresh()
                        refreshPreview()
                    }
                }
                row.addView(button, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(4) })
                entries += button to color
            }
            addView(body, row, 4)
            return refresh
        }

        fun hexField(initial: Int) = EditText(this).apply {
            hint = "#RRGGBB"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(android.text.InputFilter.LengthFilter(7))
            textSize = 15f
            setTextColor(ink)
            setHintTextColor(muted)
            backgroundTintList = ColorStateList.valueOf(accent)
            minimumHeight = dp(48)
            setText(OverlayStyleRules.formatHexColor(initial))
        }

        // 原文字体 / 字号 / 颜色（与译文完全独立）。
        addText(body, "原文样式", 16, 14, accent, true)
        val sourceFontLabel = addText(body, "原文字体：${OverlayFonts.displayName(sourceStyle.fontKey)}", 13, 2)
        addButton(body, "选择原文字体（TTF/OTF）", 4) {
            val visual = readVisual()
            if (visual != null) {
                saveAndDismiss(visual)
                requestFontImport("source")
            }
        }
        addButton(body, "原文字体恢复系统默认", 2) {
            sourceStyle = sourceStyle.copy(fontKey = "")
            sourceFontLabel.text = "原文字体：系统默认字体"
            refreshPreview()
        }
        val sourceFont = slider("原文字号", " sp", CaptionTextStyle.MIN_FONT, CaptionTextStyle.MAX_FONT, sourceStyle.fontSp) {
            sourceStyle = sourceStyle.copy(fontSp = it)
        }
        val sourceHex = hexField(sourceStyle.colorArgb)
        addText(body, "原文颜色（#RRGGBB，或点选下方预设）", 13, 6, muted, true)
        addView(body, sourceHex, 2)
        val sourceSwatches = swatchRow(
            listOf("白色" to 0xFFFFFFFF.toInt(), "浅黄" to 0xFFFFE082.toInt(), "浅蓝" to 0xFFB3E5FC.toInt(),
                "浅绿" to 0xFFC8E6C9.toInt(), "浅粉" to 0xFFFFCCBC.toInt()),
            { sourceStyle.colorArgb }
        ) { color ->
            sourceStyle = sourceStyle.copy(colorArgb = color)
            sourceHex.setText(OverlayStyleRules.formatHexColor(color))
        }

        // 译文字体 / 字号 / 颜色。
        addText(body, "译文样式", 16, 14, accent, true)
        val translationFontLabel = addText(body, "译文字体：${OverlayFonts.displayName(translationStyle.fontKey)}", 13, 2)
        addButton(body, "选择译文字体（TTF/OTF）", 4) {
            val visual = readVisual()
            if (visual != null) {
                saveAndDismiss(visual)
                requestFontImport("translation")
            }
        }
        addButton(body, "译文字体恢复系统默认", 2) {
            translationStyle = translationStyle.copy(fontKey = "")
            translationFontLabel.text = "译文字体：系统默认字体"
            refreshPreview()
        }
        val translationFont = slider("译文字号", " sp", CaptionTextStyle.MIN_FONT, CaptionTextStyle.MAX_FONT, translationStyle.fontSp) {
            translationStyle = translationStyle.copy(fontSp = it)
        }
        val translationHex = hexField(translationStyle.colorArgb)
        addText(body, "译文颜色（#RRGGBB，或点选下方预设）", 13, 6, muted, true)
        addView(body, translationHex, 2)
        val translationSwatches = swatchRow(
            listOf("默认薄荷" to 0xFFAAFFE3.toInt(), "白色" to 0xFFFFFFFF.toInt(), "浅黄" to 0xFFFFE082.toInt(),
                "浅蓝" to 0xFFB3E5FC.toInt(), "浅粉" to 0xFFFFCCBC.toInt()),
            { translationStyle.colorArgb }
        ) { color ->
            translationStyle = translationStyle.copy(colorArgb = color)
            translationHex.setText(OverlayStyleRules.formatHexColor(color))
        }

        val lightSwitch = Switch(this).apply {
            text = "轻透字幕条（展开仍为深底）"
            setTextColor(ink)
            isChecked = lightStrips
            minHeight = dp(48)
            setOnCheckedChangeListener { _, checked ->
                lightStrips = checked
                previewSourceTypeface = null
                previewTranslationTypeface = null
                refreshPreview()
            }
        }
        addView(body, lightSwitch, 8)
        addButton(body, "套用轻透白字（原文、译文 16 sp）", 2) {
            lightSwitch.isChecked = true
            sourceFont.progress = 16
            translationFont.progress = 16
            sourceStyle = sourceStyle.copy(colorArgb = Color.WHITE)
            translationStyle = translationStyle.copy(colorArgb = Color.WHITE)
            sourceHex.setText("#FFFFFF")
            translationHex.setText("#FFFFFF")
            sourceSwatches(); translationSwatches(); refreshPreview()
        }
        addText(body, "浅色画面看不清时可关闭轻透字幕条。保存前可取消，原有自选字体不变。", 13, 2)

        // 可调浮窗尺寸：宽度沿用旧百分比上限；高度从当前字幕字高到半屏（不超安全区）连续取值。
        addText(body, "浮窗尺寸", 16, 14, accent, true)
        val widthSlider = slider("浮窗宽度上限", "%", OverlayVisualStyle.MIN_PERCENT, OverlayVisualStyle.MAX_PERCENT, widthPercent) {
            widthPercent = it
        }
        val heightLabel = addText(body, "浮窗高度上限", 14, 12, ink, true)
        val heightSlider = SeekBar(this).apply {
            contentDescription = "浮窗高度上限：左端为每种语言一行，右端为半屏，不超过安全区"
            min = 0
            max = AdaptiveOverlaySizing.HEIGHT_PROGRESS_MAX
            progress = saved.visual.heightProgress ?: 0
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                    if (syncingHeightSlider) return
                    if (user) heightExplicit = true
                    refreshPreview()
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        body.addView(heightSlider, MATCH_PARENT, dp(48))
        val sizePreview = OverlaySizePreviewView(this)
        val previewDisplay = OverlayPreviewDisplay.geometry(this)
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        previewRow.addView(sizePreview, LinearLayout.LayoutParams(dp(124), dp(150)))
        val sizePreviewInfo = TextView(this).apply {
            textSize = 12f
            setTextColor(ink)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        previewRow.addView(sizePreviewInfo, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        addView(body, previewRow, 4)
        addText(body, "只限制最大高度，不撑满。左端容纳原文和译文各一行，右端为半屏。实际字体较高时会为整行留足空间。超出时保留末行，横滑或展开可读全文。", 13, 2)
        addButton(body, "重置推荐（宽度 100% · 高度自动）", 4) {
            widthPercent = 100
            heightPercent = 100
            heightExplicit = false
            widthSlider.progress = 100
            refreshPreview()
        }
        addText(body, "每行最多约 24 个汉字或 48 个半角字符，宽度不足时提前换行。句末另起一行，尽量保留完整单词。", 13, 2)

        val opacity = slider("不透明度", "%", OverlaySettings.MIN_OPACITY, OverlaySettings.MAX_OPACITY, saved.opacity) {}
        addText(body, "字幕位置", 14, 6, ink, true)
        val position = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf("顶部", "居中", "底部").forEachIndexed { index, name ->
            val choice = RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                setTextColor(ink)
                minHeight = dp(48)
                buttonTintList = ColorStateList.valueOf(accent)
            }
            position.addView(choice, RadioGroup.LayoutParams(0, WRAP_CONTENT, 1f))
            if (index == saved.position) position.check(choice.id)
        }
        addView(body, position, 2)
        position.setOnCheckedChangeListener { _, _ -> refreshPreview() }
        addText(body, "移动方式", 14, 10, ink, true)
        val movement = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        listOf("长按字幕条" to OverlaySettings.DIRECT, "悬浮按钮" to OverlaySettings.BUTTON).forEach { (name, mode) ->
            val choice = RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                setTextColor(ink)
                minHeight = dp(48)
                buttonTintList = ColorStateList.valueOf(accent)
            }
            movement.addView(choice, RadioGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (mode == saved.moveMode) movement.check(choice.id)
        }
        addView(body, movement, 2)
        addText(body, "控制键：⇅ 放大/收起并回看上下文；◬ 当前位置已固定；◯ 当前位置可移动。长按字幕条可拖动；悬浮按钮下点 ◬/◯ 切换固定与移动。", 13, 2)
        val translated = Switch(this).apply {
            text = "新会话默认显示译文"
            setTextColor(ink)
            isChecked = saved.showTranslation
            minHeight = dp(48)
            setOnCheckedChangeListener { _, _ -> refreshPreview() }
        }
        addView(body, translated, 6)
        addText(body, "运行时可在首页或放大后的浮窗标题切换显示；隐藏不改翻译、授权或已完成译文。", 13, 2)

        // 只读当前样式/显示几何计算缩略图；预览与真实主窗共用 AdaptiveOverlaySizing/OverlayGeometry，
        // 不写偏好、不要求悬浮窗授权，取消对话框不会落盘。
        refreshSizePreview = {
            val previewVisual = OverlayStyleRules.normalize(
                OverlayVisualStyle(
                    widthPercent = widthPercent,
                    heightPercent = heightPercent,
                    source = sourceStyle,
                    translation = translationStyle,
                    themeMode = themeMode,
                    glass = glass,
                    lightStrips = lightStrips,
                    boundaryProfile = boundaryProfile,
                    heightProgress = if (heightExplicit) heightSlider.progress else null
                )
            )
            val positionIndex = position.indexOfChild(position.findViewById(position.checkedRadioButtonId)).coerceIn(0, 2)
            val metrics = sizePreview.update(previewDisplay, previewVisual, translated.isChecked, positionIndex)
            if (!heightExplicit) {
                val thumb = AdaptiveOverlaySizing.progressForHeight(metrics.resolvedHeightPx, metrics.range)
                if (heightSlider.progress != thumb) {
                    syncingHeightSlider = true
                    heightSlider.progress = thumb
                    syncingHeightSlider = false
                }
            }
            heightSlider.isEnabled = metrics.range.maximum > metrics.range.minimum
            val range = metrics.range
            val pct = (metrics.resolvedHeightPx * 100f / previewDisplay.bounds.height).roundToInt()
            if (metrics.explicit) {
                heightLabel.text = "浮窗高度上限　${metrics.resolvedHeightPx} px（屏高 $pct%）"
                val limitNote = if (metrics.requiredWindowPx > range.maximum) {
                    "\n安全区/半屏上限 ${range.maximum} px，小于当前字幕所需 ${metrics.requiredWindowPx} px，已按上限显示。"
                } else ""
                sizePreviewInfo.text = "单行约 ${metrics.autoMinHeightPx} px\n上限 ${metrics.resolvedHeightPx} px\n可调 ${range.minimum}–${range.maximum} px\n宽度上限 ${metrics.widthPx} px$limitNote"
            } else {
                heightLabel.text = "浮窗高度上限　自动（推荐）"
                val old = if (previewVisual.heightPercent != 100) "（旧版上限 ${previewVisual.heightPercent}%）" else ""
                val limitNote = if (metrics.requiredWindowPx > metrics.resolvedHeightPx) {
                    "\n当前字体需要 ${metrics.requiredWindowPx} px，超出安全区或半屏上限。"
                } else ""
                sizePreviewInfo.text = "自动高度$old\n单行约 ${metrics.autoMinHeightPx} px\n上限 ${metrics.resolvedHeightPx} px\n宽度上限 ${metrics.widthPx} px$limitNote"
            }
        }

        // Material You 主题角色：API31+ 默认读取系统动态色；旧版/品牌模式使用静态回退。
        addText(body, "主题与材质", 16, 14, accent, true)
        val theme = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        listOf("系统动态色（API 31+；旧版回退品牌色）" to 0, "品牌浅色" to 1, "品牌深色" to 2).forEach { (name, mode) ->
            val choice = RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                setTextColor(ink)
                minHeight = dp(48)
                buttonTintList = ColorStateList.valueOf(accent)
                setOnCheckedChangeListener { _, checked -> if (checked) { themeMode = mode; refreshPreview() } }
            }
            theme.addView(choice, RadioGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (mode == themeMode) theme.check(choice.id)
        }
        addView(body, theme, 2)
        val glassSwitch = Switch(this).apply {
            text = "轻量 Liquid Glass 预设（半透明渐变 + 细描边，无真实模糊）"
            setTextColor(ink)
            isChecked = glass
            minHeight = dp(48)
            setOnCheckedChangeListener { _, checked -> glass = checked; refreshPreview() }
        }
        addView(body, glassSwitch, 6)

        addText(body, "短间隔断句灵敏度（仅影响下一次开始的会话）", 16, 14, accent, true)
        val boundary = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        listOf(
            "保守 · 与 Alpha1 相同（约 0.98 秒）" to 0,
            "均衡 · 实验（约 0.64 秒）" to 1,
            "灵敏 · 实验（约 0.50 秒）" to 2
        ).forEach { (name, profile) ->
            val choice = RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                setTextColor(ink)
                minHeight = dp(48)
                buttonTintList = ColorStateList.valueOf(accent)
            }
            boundary.addView(choice, RadioGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (profile == boundaryProfile) boundary.check(choice.id)
        }
        addView(body, boundary, 2)
        addText(body, "只调整 Silero VAD 的尾部静音与 VAD 结束后的等待；不改 ASR/翻译模型，也不按字符数拆句。实验档位未经过真实音频盲测，可能增加句内切分。", 13, 2)

        val checkedIndex: (RadioGroup, Int) -> Int = { group, max ->
            group.indexOfChild(group.findViewById(group.checkedRadioButtonId)).coerceIn(0, max)
        }

        readVisual = visual@{
            val sourceColor = OverlayStyleRules.parseHexColor(sourceHex.text.toString())
            if (sourceColor == null) {
                localMessage = "原文颜色格式应为 #RRGGBB。"
                render()
                return@visual null
            }
            val targetColor = OverlayStyleRules.parseHexColor(translationHex.text.toString())
            if (targetColor == null) {
                localMessage = "译文颜色格式应为 #RRGGBB。"
                render()
                return@visual null
            }
            themeMode = checkedIndex(theme, 2)
            boundaryProfile = checkedIndex(boundary, 2)
            OverlayStyleRules.normalize(
                OverlayVisualStyle(
                    widthPercent = widthSlider.progress,
                    heightPercent = heightPercent,
                    source = sourceStyle.copy(fontSp = sourceFont.progress, colorArgb = sourceColor),
                    translation = translationStyle.copy(fontSp = translationFont.progress, colorArgb = targetColor),
                    themeMode = themeMode,
                    glass = glassSwitch.isChecked,
                    lightStrips = lightStrips,
                    boundaryProfile = boundaryProfile,
                    heightProgress = if (heightExplicit) heightSlider.progress else null
                )
            )
        }

        saveAndDismiss = save@{ visual ->
            val next = saved.copy(
                position = checkedIndex(position, 2),
                opacity = opacity.progress,
                showTranslation = translated.isChecked,
                moveMode = checkedIndex(movement, 1),
                visual = visual
            )
            next.saveStyle(this)
            if (saved.visual.source.fontKey.isNotEmpty() && saved.visual.source.fontKey != visual.source.fontKey) {
                OverlayFonts.remove(this, saved.visual.source.fontKey)
            }
            if (saved.visual.translation.fontKey.isNotEmpty() && saved.visual.translation.fontKey != visual.translation.fontKey) {
                OverlayFonts.remove(this, saved.visual.translation.fontKey)
            }
            dialog?.dismiss()
            refreshOptions()
            next
        }

        refreshPreview()
        sourceSwatches()
        translationSwatches()
        val builder = AlertDialog.Builder(this).setTitle("悬浮字幕样式")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
        val alert = builder.create()
        dialog = alert
        alert.setOnShowListener {
            alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val visual = readVisual() ?: return@setOnClickListener
                val next = saveAndDismiss(visual) ?: return@setOnClickListener
                if (saved.visual.themeMode != next.visual.themeMode) recreate()
            }
        }
        alert.show()
    }

    private fun render(state: CaptureService.Status = CaptureService.state()) {
        val importing = importingModel.get()
        if (wasImporting && !importing) return refreshOptions()
        val recognition = state.recognition
        val captureOnly = recognition.phase == CaptureService.RecognitionPhase.CAPTURE_ONLY ||
            recognition.phase == CaptureService.RecognitionPhase.FALLBACK
        val captions = state.captions
        val configuredMode = TranslationSettings.mode(this)
        val shownMode = state.translationMode.takeIf { it in 0..2 } ?: configuredMode
        val liveOpen = !state.captionRead.live.closed
        val showTranslationNow = if (liveOpen) state.captionRead.live.showTranslation else OverlaySettings.read(this).showTranslation
        if (captionTranslationToggle.isChecked != showTranslationNow) captionTranslationToggle.isChecked = showTranslationNow
        // 运行时显隐只读取会话快照；翻译是否启用仍由 translationEnabled 单独决定。
        val displayTranslations = liveOpen && captions.translationEnabled && showTranslationNow
        // 同一帧只消费 Service.state() 已原子读取的 captionRead；P 与 V 只配对当前轮。
        val home = CaptionDisplaySelector.home(state.captionRead.live, displayTranslations)
        val homeCaptionLines = if (captionExpanded) Int.MAX_VALUE else 3
        val homeEllipsis = if (captionExpanded) null else TextUtils.TruncateAt.END
        for (view in listOf(partialCaption, partialTranslation, finalCaption, translationCaption)) {
            view.maxLines = homeCaptionLines
            view.ellipsize = homeEllipsis
        }
        updateText(stateLabel, when {
            requestPending -> "等待授权"
            state.busy && !state.canStop -> "正在停止"
            state.recording -> if (captureOnly) "仅采集" else "识别中"
            state.busy -> "正在启动"
            importing -> "模型处理中"
            !modelPresent -> "待获取模型"
            else -> "待机"
        })
        val empty = home.partial == null && home.final == null
        placeholder.visibility = if (empty) View.VISIBLE else View.GONE
        updateText(placeholder, when {
            requestPending -> "请在系统提示中确认授权。"
            state.busy && captureOnly -> recognition.detail
            state.recording -> "请在播放器中播放一段有人声的内容。"
            state.busy -> recognition.detail.ifBlank { state.detail }
            importing -> "正在处理本机模型，请稍候。"
            !modelPresent -> "下载或导入中英识别模型后，就能开始看字幕。"
            else -> "点击开始字幕，再切换到播放器。"
        })
        updateCaption(partialCaption, "实时", home.partial?.original.orEmpty())
        updateCaption(
            partialTranslation, "实时译文预览",
            home.partial?.takeIf { it.translation != null }?.translation.orEmpty()
        )
        updateCaption(
            finalCaption,
            if (home.finalIsPrevious) "上句" else "原文",
            home.final?.original.orEmpty()
        )
        val finalLine = home.final
        val translationLabel = when {
            home.finalIsPrevious && finalLine?.preview == true -> "上句译文预览"
            home.finalIsPrevious -> "上句译文"
            finalLine?.preview == true -> "译文预览"
            else -> "译文"
        }
        updateCaption(translationCaption, translationLabel, finalLine?.translation.orEmpty())
        updateOptional(status, when {
            requestPending -> ""
            state.recording && captureOnly -> if (empty) state.detail else recognition.detail
            state.recording -> if (overlaySwitch.isChecked) "正在采集 · 悬浮字幕已开启" else "正在采集 · 仅在应用内显示"
            state.busy -> state.detail
            state.detail != "未开始" -> state.detail
            modelPresent -> "已找到识别模型，开始时校验。"
            modelStorageError.isNotEmpty() -> "模型目录初始化未完成，请打开模型中心重试；已安装文件未被覆盖。"
            else -> "需要中英识别模型（约 200 MB），可在模型中心下载或导入 ZIP。"
        })
        updateOptional(translationStatus, if (state.busy && !captureOnly) state.translationStatus else "")
        updateOptional(captionHealth, if (captions.overflowDropped > 0) {
            "识别事件积压：缺失 ${captions.overflowDropped} 个事件（序号 ${captions.overflowFirstSeq ?: "未知"}–${captions.overflowLastSeq ?: "未知"}），部分字幕可能缺失。"
        } else "")
        updateOptional(guidance, localMessage)
        // 模型下载、导入、移除期间所有采集入口（包括仅采集）都禁用；服务启动入口还会再次检查忙锁。
        val canStart = !state.busy && !requestPending && !modelPickerPending && !importing
        val canConfigure = canStart
        val title = when {
            state.canStop -> "停止采集"
            state.busy -> "正在停止…"
            requestPending -> "等待授权…"
            importing -> "正在处理模型…"
            else -> "开始字幕"
        }
        if (primary.text != title || primary.tag != state.canStop) {
            primary.text = title
            primary.tag = state.canStop
            primary.background = buttonBackground(if (state.canStop) warning else accent)
        }
        primary.available(state.canStop || canConfigure)
        startCaptureOnly.available(canStart)
        importModel.available(canConfigure)
        modelCenter.available(canConfigure)
        translationSettings.available(canConfigure)
        // 首页三选一：停止/空闲时可选；录制或启动中的会话不热切换，只显示实际生效方式。
        val modeButtons = listOf(modeOriginal, modeLocal, modeCloud)
        for ((index, button) in modeButtons.withIndex()) {
            val selected = index == shownMode
            button.isSelected = selected
            button.background = buttonBackground(if (selected) accent else tint)
            button.setTextColor(if (selected) onAccent else onTint)
            button.available(canConfigure)
        }
        updateText(modeNote, when {
            state.busy || state.recording ->
                "当前会话：${modeName(shownMode)}（翻译方式运行中不改；译文显示可在上方即时切换）"
            shownMode == 0 ->
                "仅原文：保留本地识别、可选句末精修与历史回看；不加载翻译模型、不发翻译请求。"
            shownMode == 2 ->
                "云端翻译：仅使用已确认保存的授权；切出云端会撤销授权，切回需重新确认。"
            else ->
                "本地翻译：使用端侧翻译模型，缺失时保留原文；云端预译仍需单独授权。"
        })
        overlayStyle.available(canConfigure)
        overlaySwitch.available(canStart || (state.recording && !captureOnly && overlayReady))
        notificationSettings.available(canStart)
        appSettings.available(canStart)
        updateText(modelStatus, modelImportMessage.ifEmpty {
            when {
                importing -> "模型任务进行中，完成后会自动刷新。"
                modelPresent -> "已找到中英识别模型，启动时自动校验。"
                modelStorageError.isNotEmpty() ->
                    "模型目录初始化未完成：$modelStorageError 已保留原文件；请打开模型中心重试。"
                else -> "首次使用可在模型中心下载中英识别模型（约 200 MB，仅点击后联网并校验固定 SHA-256），或导入官方原件。离线翻译与精修模型可按需添加。"
            }
        })
        if (BuildConfig.DEBUG && diagnosticOpen) {
            val peak = if (state.peakRms >= 0) state.peakRms.toString() else "暂无"
            updateText(meter, when {
                state.recording && state.rms >= 0 -> "RMS：${state.rms} / 32768   峰值 RMS：$peak\n" +
                    "输入：${state.sampleRate} Hz · 单声道 · PCM16；内部：16000 Hz"
                state.recording -> "正在等待 PCM 数据；输入 ${state.sampleRate} Hz。"
                else -> "上次峰值 RMS：$peak"
            })
            val timing = recognition.firstPartialMs?.let { "\n采集启动至首条临时结果：$it ms，不代表出词到屏延迟。" }.orEmpty()
            updateText(recognitionStatus, "识别：${recognition.detail.ifEmpty { "未启动" }}$timing")
            saveWav.available(state.recording && state.rms >= 0 && !state.saving)
            updateText(exportStatus, state.exportDetail.ifEmpty { EXPORT_HINT })
            saveLog.available(!exportingLog.get())
        }
    }

    private fun updateCaption(view: TextView, label: String, caption: String) {
        if (view.tag == caption && view.contentDescription == label) return
        view.tag = caption
        view.contentDescription = label
        updateOptional(view, if (caption.isEmpty()) "" else "$label  $caption")
    }

    private fun updateOptional(view: TextView, value: String) {
        view.visibility = if (value.isBlank()) View.GONE else View.VISIBLE
        updateText(view, value)
    }

    private fun updateText(view: TextView, value: String) {
        if (view.text != value) view.text = value
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun View.available(enabled: Boolean) {
        if (isEnabled == enabled) return
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.48f
    }

    private fun rounded(fill: Int) = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(fill)
    }

    private fun buttonBackground(fill: Int) = RippleDrawable(
        ColorStateList.valueOf(if (fill == tint) palette.onSecondaryContainer and 0x33000000 else palette.onPrimary and 0x44000000),
        rounded(fill), null)

    private fun section(panel: LinearLayout, top: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(cardColor)
        setPadding(dp(16), dp(14), dp(16), dp(16))
        addView(panel, this, top)
    }

    private fun row(panel: LinearLayout, top: Int = 0) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(panel, this, top)
    }

    private fun divider(panel: LinearLayout) {
        panel.addView(View(this).apply { setBackgroundColor(OverlayStyleRules.mix(cardColor, outlineColor, 0.55)) },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = dp(13) })
    }

    private fun caption(panel: LinearLayout, size: Int, color: Int) = addText(panel, "", size, 10, color).apply {
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun addText(panel: LinearLayout, label: String, size: Int, top: Int,
                        color: Int = muted, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = label
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            setLineSpacing(dp(2).toFloat(), 1f)
            addView(panel, this, top)
        }

    private fun addButton(panel: LinearLayout, label: String, top: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            minWidth = 0
            minHeight = dp(48)
            textSize = 15f
            backgroundTintList = null
            background = buttonBackground(tint)
            stateListAnimator = null
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setTextColor(onTint)
            setOnClickListener { onClick() }
            addView(panel, this, top)
        }

    private fun addView(panel: LinearLayout, view: View, top: Int) {
        val params = when {
            panel.orientation == LinearLayout.VERTICAL -> LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            view is Button -> LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            else -> LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        params.topMargin = dp(top)
        panel.addView(view, params)
    }
}
