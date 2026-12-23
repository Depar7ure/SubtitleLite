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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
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
        const val KEY_REQUEST_PENDING = "requestPending"
        const val KEY_PENDING_RECOGNITION = "pendingRecognition"
        const val KEY_MODEL_PICKER_PENDING = "modelPickerPending"
        const val EXPORT_HINT = "仅在手动保存时写入应用私有目录，每次覆盖上一份。"
        val ink = Color.rgb(21, 46, 48)
        val muted = Color.rgb(80, 101, 102)
        val accent = Color.rgb(17, 103, 93)
        val tint = Color.rgb(222, 241, 236)
        val canvasColor = Color.rgb(243, 247, 246)
        val warning = Color.rgb(156, 55, 39)
        val exportingLog = AtomicBoolean(false)
        val importingModel = AtomicBoolean(false)
        @Volatile var modelImportMessage = ""
    }

    private val main = Handler(Looper.getMainLooper())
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
    private lateinit var finalCaption: TextView
    private lateinit var translationCaption: TextView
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
    private var wasImporting = false
    private var notificationsReady = false
    private var overlayReady = false
    private var diagnosticOpen = false

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            window.insetsController?.setSystemBarsAppearance(appearance, appearance)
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
        finalCaption = caption(preview, 18, ink)
        translationCaption = caption(preview, 18, accent)
        status = addText(preview, "", 14, 10)
        translationStatus = addText(preview, "", 13, 4, accent)
        captionHealth = addText(preview, "", 13, 4, warning)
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
            setTextColor(Color.WHITE)
        }
        addText(panel, "每次开始需授权系统投屏。只取允许采集的播放音频，不录麦克风或画面。可从通知栏停止。", 13, 8)

        val options = section(panel, 16)
        val mode = row(options)
        translationSummary = addText(mode, "", 15, 0, ink, true)
        translationSettings = addButton(mode, "翻译设置", 0) {
            startActivity(Intent(this, TranslationSettingsActivity::class.java))
        }
        addText(options, "只看原文可关闭翻译。云端翻译默认只发送定稿文字；只有单独勾选“允许云端预译未定稿片段”并确认后才会发送临时原文，均不上传音频。", 13, 4)
        addText(options, "悬浮条可长按拖动；横滑连续滚读原译双行，可停在任意字词，也可跨句回看。放大后显示本次识别会话的译文列表，最多保留 200 段，停止即清空。", 13, 4)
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

        val models = section(panel, 12)
        addText(models, "本机模型", 17, 0, ink, true)
        modelStatus = addText(models, "", 14, 6)
        importModel = addButton(models, "导入识别模型 ZIP", 10, ::requestModelImport)
        modelCenter = addButton(models, "模型管理 · 离线翻译与句末精修", 8) {
            startActivity(Intent(this, ModelCenterActivity::class.java))
        }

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
        overlayStatus.text = when {
            floating -> "$position · ${style.fontSp} sp · 不透明度 ${style.opacity}% · $contents · $movement"
            style.enabled -> "悬浮窗未授权，当前仅在应用内显示。"
            else -> "仅在应用内显示。打开后可在其他应用上方看字幕。"
        }
        fun granted(value: Boolean) = if (value) "已开启" else "未开启"
        permissions.text = "录音${granted(audio)} · 通知${granted(notificationsReady)} · 悬浮窗${granted(overlayReady)}"
        notificationSettings.visibility = if (notificationsReady) View.GONE else View.VISIBLE
        appSettings.visibility = if (audio) View.GONE else View.VISIBLE
        translationSummary.text = TranslationSettings.summary(this)
        // 只检查是否有目录。完整性需要读取约 200 MB，由服务在后台校验。
        modelPresent = try { ModelPack.installedDir(this).isDirectory } catch (_: SecurityException) { false }
        wasImporting = importingModel.get()
        render()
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

    private fun beginCapture(withRecognition: Boolean) {
        if (requestPending || modelPickerPending || CaptureService.state().busy) return
        if (withRecognition && importingModel.get()) return
        if (withRecognition && !modelPresent) {
            AlertDialog.Builder(this).setTitle("先导入中英识别模型")
                .setMessage("请选择配套的识别模型 ZIP（约 200 MB），无需解压。仅检测播放器能否采音时，可使用下方的采集诊断。")
                .setPositiveButton("选择 ZIP") { _, _ -> requestModelImport() }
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
            .setMessage("悬浮字幕可长按拖动，横滑可连续滚读原译双行、手动回看并跨句；放大后可滚动译文列表。仅字幕条和圆键区域接收触摸，触区外仍交给下层播放器；字幕历史只在本次识别会话内保留。" +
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
            pendingRecognition && importingModel.get() -> localMessage = "请等待模型导入完成后重新开始识别。"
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
        modelImportMessage = "正在导入并校验识别模型，可继续使用仅采集模式。"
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
                    "检测到已有模型，未覆盖。可开始识别，本应用会在启动时校验模型。"
                } else {
                    "导入失败。请确认所选 ZIP 与本版匹配、文件可读且剩余空间充足。"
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
        val sample = addText(body, "听见每一句", saved.fontSp, 0, Color.WHITE).apply {
            setPadding(dp(10), dp(12), dp(10), dp(12))
            gravity = Gravity.CENTER
            background = rounded(ink)
            alpha = saved.opacity / 100f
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
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar) = Unit
                })
                body.addView(this, MATCH_PARENT, dp(48))
            }
        }
        val font = slider("字号", " sp", OverlaySettings.MIN_FONT, OverlaySettings.MAX_FONT, saved.fontSp) {
            sample.textSize = it.toFloat()
        }
        val opacity = slider("不透明度", "%", OverlaySettings.MIN_OPACITY, OverlaySettings.MAX_OPACITY, saved.opacity) {
            sample.alpha = it / 100f
        }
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
        addText(body, "长按字幕条：长按成立后即可拖动。悬浮按钮：首次固定，点移动键可在移动与固定间切换；两种方式都有独立放大键。", 13, 2)
        val translated = Switch(this).apply {
            text = "同时显示可用译文"
            setTextColor(ink)
            isChecked = saved.showTranslation
            minHeight = dp(48)
        }
        addView(body, translated, 6)
        addText(body, "仅影响悬浮窗。要停止翻译，请在翻译设置中关闭。", 13, 2)
        AlertDialog.Builder(this).setTitle("悬浮字幕样式").setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
                val selected = position.indexOfChild(position.findViewById<View>(position.checkedRadioButtonId))
                val selectedMove = movement.indexOfChild(movement.findViewById<View>(movement.checkedRadioButtonId))
                    .coerceIn(OverlaySettings.DIRECT, OverlaySettings.BUTTON)
                saved.copy(fontSp = font.progress, position = selected, opacity = opacity.progress,
                    showTranslation = translated.isChecked, moveMode = selectedMove).saveStyle(this)
                refreshOptions()
            }.show()
    }

    private fun render(state: CaptureService.Status = CaptureService.state()) {
        val importing = importingModel.get()
        if (wasImporting && !importing) return refreshOptions()
        val recognition = state.recognition
        val captureOnly = recognition.phase == CaptureService.RecognitionPhase.CAPTURE_ONLY ||
            recognition.phase == CaptureService.RecognitionPhase.FALLBACK
        val captions = state.captions
        val displayed = captions.finalEntry
        updateText(stateLabel, when {
            requestPending -> "等待授权"
            state.busy && !state.canStop -> "正在停止"
            state.recording -> if (captureOnly) "仅采集" else "识别中"
            state.busy -> "正在启动"
            importing -> "导入中"
            !modelPresent -> "待导入模型"
            else -> "待机"
        })
        val empty = captions.partial.isBlank() && displayed == null
        placeholder.visibility = if (empty) View.VISIBLE else View.GONE
        updateText(placeholder, when {
            requestPending -> "请在系统提示中确认授权。"
            state.busy && captureOnly -> recognition.detail
            state.recording -> "请在播放器中播放一段有人声的内容。"
            state.busy -> recognition.detail.ifBlank { state.detail }
            importing -> "正在导入识别模型，请稍候。"
            !modelPresent -> "导入中英识别模型后，就能开始看字幕。"
            else -> "点击开始字幕，再切换到播放器。"
        })
        updateCaption(partialCaption, "实时", captions.partial)
        updateCaption(finalCaption, if (captions.partial.isEmpty()) "原文" else "上句", displayed?.original.orEmpty())
        val presentation = CaptionPresentation.translation(displayed, true)
        updateCaption(
            translationCaption,
            if (presentation.preview) "译文预览" else "译文",
            presentation.text.orEmpty()
        )
        updateOptional(status, when {
            requestPending -> ""
            state.recording && captureOnly -> if (empty) state.detail else recognition.detail
            state.recording -> if (overlaySwitch.isChecked) "正在采集 · 悬浮字幕已开启" else "正在采集 · 仅在应用内显示"
            state.busy -> state.detail
            state.detail != "未开始" -> state.detail
            modelPresent -> "已找到识别模型，开始时校验。"
            else -> "需要配套的识别模型 ZIP，约 200 MB。"
        })
        updateOptional(translationStatus, if (state.busy && !captureOnly) state.translationStatus else "")
        updateOptional(captionHealth, if (captions.overflowDropped > 0) {
            "识别事件积压：缺失 ${captions.overflowDropped} 个事件（序号 ${captions.overflowFirstSeq ?: "未知"}–${captions.overflowLastSeq ?: "未知"}），部分字幕可能缺失。"
        } else "")
        updateOptional(guidance, localMessage)
        val canStart = !state.busy && !requestPending && !modelPickerPending
        val canConfigure = canStart && !importing
        val title = when {
            state.canStop -> "停止采集"
            state.busy -> "正在停止…"
            requestPending -> "等待授权…"
            importing -> "正在导入…"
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
        overlayStyle.available(canConfigure)
        overlaySwitch.available(canStart || (state.recording && !captureOnly && overlayReady))
        notificationSettings.available(canStart)
        appSettings.available(canStart)
        updateText(modelStatus, modelImportMessage.ifEmpty {
            if (modelPresent) "已找到中英识别模型，启动时自动校验。"
            else "首次使用请导入配套的中英识别模型 ZIP（约 200 MB），无需解压。离线翻译与精修模型可按需添加。"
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
        ColorStateList.valueOf(if (fill == tint) 0x18000000 else 0x44FFFFFF), rounded(fill), null)

    private fun section(panel: LinearLayout, top: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Color.WHITE)
        setPadding(dp(16), dp(14), dp(16), dp(16))
        addView(panel, this, top)
    }

    private fun row(panel: LinearLayout, top: Int = 0) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(panel, this, top)
    }

    private fun divider(panel: LinearLayout) {
        panel.addView(View(this).apply { setBackgroundColor(Color.rgb(225, 234, 231)) },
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
            setTextColor(accent)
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
