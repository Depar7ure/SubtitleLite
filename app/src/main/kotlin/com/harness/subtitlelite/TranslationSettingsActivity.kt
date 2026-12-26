package com.harness.subtitlelite

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

class TranslationSettingsActivity : Activity() {
    private lateinit var palette: ThemeRoles
    private val primary: Int get() = palette.primary
    private val ink: Int get() = palette.onSurface
    private val muted: Int get() = palette.onSurfaceVariant
    private val timeouts = listOf(5, 10, 15, 20)
    private lateinit var panel: LinearLayout
    private lateinit var mode: Spinner
    private lateinit var source: Spinner
    private lateinit var target: Spinner
    private lateinit var provider: Spinner
    private lateinit var timeout: Spinner
    private lateinit var base: EditText
    private lateinit var model: EditText
    private lateinit var key: EditText
    private lateinit var forget: Button
    private lateinit var allowHttp: CheckBox
    private lateinit var allowDraft: CheckBox
    private lateinit var status: TextView
    private lateinit var cloud: LinearLayout
    private lateinit var stored: Profile
    private var useSavedKey = false
    private var pendingPermission: (() -> Unit)? = null
    @Volatile private var disposed = false
    @Volatile private var testing: CloudTransport? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        val initial = AppTheme.roles(this)
        setTheme(if (initial.isDark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        palette = AppTheme.roles(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(palette.surface)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            scroll.setOnApplyWindowInsetsListener { view, insets ->
                val edge = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(edge.left, edge.top, edge.right, edge.bottom)
                insets
            }
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
        }
        scroll.addView(panel)
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 30) {
            val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val wanted = if (palette.isDark) 0 else light
            window.insetsController?.setSystemBarsAppearance(wanted, light)
        }
        panel.label("翻译设置", 25, true)
        panel.label("保存后，下次开始识别时生效。默认在本机翻译，模型不可用时保留原文。")
        val general = card()
        val preferredMode = intent.getIntExtra(TranslationSettings.EXTRA_PREFERRED_MODE, -1)
            .takeIf { it in 0..2 } ?: TranslationSettings.mode(this)
        mode = general.choice("翻译方式", listOf("关闭 · 仅原文", "本地翻译", "云端翻译"), preferredMode)
        source = general.choice("源语言", TranslationSettings.sources, TranslationSettings.source(this).coerceIn(0, 5))
        target = general.choice("目标语言", TranslationSettings.targets, TranslationSettings.target(this).coerceIn(0, 5))
        general.label("本地模型只做中英互译；俄语、德语、日语只在云端翻译中可用。自动源只区分中文/英语文字，俄德日作为源语言请明确选择。")

        cloud = card()
        cloud.label("云端服务", 19, true)
        cloud.label("默认仅发送定稿字幕，不发送音频。云端预译默认关闭，可在下方单独授权。切换前请先保存，未保存的修改会丢失。")
        val index = TranslationSettings.selected(this)
        provider = cloud.choice("服务预设", TranslationSettings.providers, index)
        base = cloud.field("服务地址（BaseURL）", "https://api.example.com/v1", 512, InputType.TYPE_TEXT_VARIATION_URI)
        cloud.label("按服务要求填写版本路径。更改地址后需重新输入密钥。")
        allowHttp = CheckBox(this).apply {
            text = "允许局域网 HTTP 明文传输（仅私有 IPv4，不能使用密钥）"
            setTextColor(ink)
            buttonTintList = ColorStateList.valueOf(primary)
            setOnCheckedChangeListener { _, _ -> status.text = "" }
            cloud.addView(this, params(6))
        }
        allowDraft = CheckBox(this).apply {
            text = "允许云端预译未定稿片段（默认关闭）"
            setTextColor(ink)
            buttonTintList = ColorStateList.valueOf(primary)
            setOnCheckedChangeListener { _, _ -> status.text = "" }
            cloud.addView(this, params(6))
        }
        model = cloud.field("模型名称", "请输入服务支持的模型名称", 160)
        key = cloud.field("API Key", "", 2048, InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            isSaveEnabled = false
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        forget = cloud.action("删除已保存的密钥") { confirmForget() }
        timeout = cloud.choice("请求总时限", timeouts.map { "$it 秒" }, timeouts.indexOf(TranslationSettings.timeout(this)).coerceAtLeast(0))
        cloud.action("测试连接") { confirmCloud(test = true) }
        status = panel.label("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        panel.action("保存设置", true) {
            val selectedMode = mode.selectedItemPosition
            val language = target.selectedItemPosition
            val from = source.selectedItemPosition
            if (selectedMode == 2) confirmCloud(test = false)
            else {
                val error = LanguageSettings.validateSettings(selectedMode, from, language)
                if (error != null) { notifyUser(error); return@action }
                worker("正在保存…", finishOnSuccess = true) {
                    TranslationSettings.save(applicationContext, selectedMode, language, 10, null, "",
                        allowCloudDraft = false, source = from)
                    "翻译设置已保存"
                }
            }
        }
        panel.action("返回，不保存修改") { finish() }
        loadProfile(index)
        provider.onItemSelectedListener = selected { if (it != stored.index) loadProfile(it) }
        mode.onItemSelectedListener = selected { updateMode(it) }
        updateMode(mode.selectedItemPosition)
        listOf(base, model, key).forEach { field ->
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    status.text = ""
                    if (field === base) {
                        useSavedKey = false
                        key.text.clear()
                        keyHint()
                        allowHttp.isChecked = false
                    }
                }
            })
        }
    }

    private fun updateMode(index: Int) {
        cloud.visibility = if (index == 2) View.VISIBLE else View.GONE
        target.isEnabled = index != 0
        source.isEnabled = index != 0
        status.text = ""
    }

    private fun keyHint() {
        key.hint = when {
            useSavedKey -> "已加密保存，留空沿用"
            stored.custom -> "无须认证时可留空"
            else -> "请输入 API Key"
        }
        forget.visibility = if (stored.hasKey) View.VISIBLE else View.GONE
    }

    private fun loadProfile(index: Int) {
        stored = TranslationSettings.profile(this, index)
        base.setText(stored.base)
        model.setText(stored.model)
        key.text.clear()
        useSavedKey = stored.hasKey
        keyHint()
        allowHttp.visibility = if (stored.custom) View.VISIBLE else View.GONE
        allowHttp.isChecked = stored.http
        allowDraft.isChecked = false
        status.text = ""
    }

    private fun confirmForget() {
        val index = stored.index
        AlertDialog.Builder(this).setTitle("删除${TranslationSettings.providers[index]}的密钥？")
            .setMessage("立即删除，不需要再保存。如果正在使用这个预设，翻译方式将切换为本地。")
            .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                worker("正在删除…", complete = { loadProfile(index) }) {
                    TranslationSettings.forgetKey(applicationContext, index)
                    "密钥已删除。"
                }
            }.show()
    }

    private fun confirmCloud(test: Boolean) {
        val endpoint: Endpoint
        val profile: Profile
        val replacement = key.text.toString().trim()
        try {
            endpoint = Endpoint.parse(base.text.toString(), stored.custom && allowHttp.isChecked)
            profile = Profile(stored.index, endpoint.base, model.text.toString().trim(),
                useSavedKey && endpoint.base == stored.base, endpoint.cleartext)
            if (!profile.hasKey || replacement.isNotEmpty()) profile.validate(endpoint, replacement)
        } catch (e: SettingError) {
            notifyUser(e.message.orEmpty())
            return
        }
        val language = target.selectedItemPosition
        val from = source.selectedItemPosition
        val limit = timeouts[timeout.selectedItemPosition]
        if (!test) {
            LanguageSettings.validateSettings(2, from, language)?.let { notifyUser(it); return }
        }
        val directionLine = if (test) "连接测试方向：英语 → 简体中文（固定测试词 Hello，不涉及字幕）"
        else "翻译方向：${LanguageSettings.describe(from, language)}"
        val disclosure = if (test) "仅发送固定测试词“Hello”，不会发送字幕或保存设置。"
            else if (allowDraft.isChecked)
                "从下次识别开始，定稿与尚未定稿的临时片段都可能发给以下服务（同一前缀会重复发送、识别错误也可能发送，且服务可能留存并按用量收费），不发送音频。取消勾选并保存即可撤销云端预译；选择本地或关闭并保存即可撤销全部云端翻译。"
            else "从下次识别开始，仅将已定稿的字幕文字发给以下服务，不发送音频。需要临时片段预译时另勾选独立授权。选择本地或关闭并保存即可撤销授权。"
        val auth = if (replacement.isNotEmpty() || profile.hasKey) "请求携带此预设的 API Key。" else "请求不含 API Key。"
        val warning = if (endpoint.cleartext) "\n\n警告：HTTP 不加密，同一网络中的其他人可能看到或篡改文字。" else ""
        AlertDialog.Builder(this).setTitle(if (test) "发送测试请求？" else if (allowDraft.isChecked) "允许发送定稿与临时片段？" else "允许发送定稿字幕？")
            .setMessage("$directionLine\n\n$disclosure\n\n${endpoint.completionUrl}\n\n${auth}服务可能留存文字并按用量收费。请确认地址可信。$warning")
            .setNegativeButton("取消", null).setPositiveButton(if (test) "仅测试一次" else "同意并保存") { _, _ ->
                withLanPermission(endpoint) {
                    if (test) worker("正在测试连接…") {
                        val config = TranslationSettings.resolve(applicationContext, profile, language, limit, replacement, from)
                        val transport = CloudTransport(config)
                        testing = transport
                        if (disposed) transport.cancel()
                        try {
                            transport.translate("Hello", TranslationDirection(LanguageCode.EN, LanguageCode.ZH)) {}
                            "已收到译文。测试成功，设置尚未保存。"
                        } finally {
                            testing = null
                        }
                    } else worker("正在保存…", finishOnSuccess = true) {
                        TranslationSettings.save(applicationContext, 2, language, limit, profile, replacement,
                            allowCloudDraft = allowDraft.isChecked, source = from)
                        "云端设置已保存"
                    }
                }
            }.show()
    }

    private fun withLanPermission(endpoint: Endpoint, proceed: () -> Unit) {
        if (endpoint.lan && Build.VERSION.SDK_INT >= 37 &&
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            pendingPermission = proceed
            requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), 1)
        } else proceed()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 1) return
        val proceed = pendingPermission ?: return
        pendingPermission = null
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) proceed()
        else notifyUser("未获得本地网络权限，未连接或保存。")
    }

    private fun worker(progress: String, finishOnSuccess: Boolean = false, complete: () -> Unit = {}, work: () -> String) {
        fun enable(view: View, enabled: Boolean) {
            if (view is ViewGroup) for (i in 0 until view.childCount) enable(view.getChildAt(i), enabled)
            if (view is Button || view is EditText || view is Spinner) view.isEnabled = enabled
        }
        enable(panel, false)
        status.text = progress
        Thread({
            val result = runCatching(work)
            runOnUiThread {
                if (disposed || isFinishing) return@runOnUiThread
                enable(panel, true)
                target.isEnabled = mode.selectedItemPosition != 0
                source.isEnabled = mode.selectedItemPosition != 0
                if (result.isSuccess) {
                    complete()
                    notifyUser(result.getOrThrow())
                    if (finishOnSuccess) finish()
                } else notifyUser(when (val error = result.exceptionOrNull()) {
                    is SettingError -> error.message.orEmpty()
                    is java.net.SocketTimeoutException -> "连接超时，请检查网络或延长请求时限。"
                    is java.io.IOException -> "连接失败，请检查地址、网络、证书和模型。"
                    else -> "操作失败，请检查设备密钥存储和可用空间。"
                })
            }
        }, "subtitle-settings").start()
    }

    override fun onDestroy() {
        disposed = true
        pendingPermission = null
        testing?.cancel()
        super.onDestroy()
    }

    private fun notifyUser(message: String) {
        status.text = message
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun selected(onSelection: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onSelection(position)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun params(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(6), dp(16), dp(12))
        background = GradientDrawable().apply { setColor(palette.card); cornerRadius = dp(14).toFloat() }
        panel.addView(this, params(16))
    }

    private fun LinearLayout.label(value: String, size: Int = 15, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(if (bold) ink else muted)
        if (bold) setTypeface(null, Typeface.BOLD)
        setLineSpacing(dp(3).toFloat(), 1f)
        addView(this, params(if (bold) 10 else 6))
    }

    private fun LinearLayout.choice(title: String, options: List<String>, index: Int): Spinner {
        val caption = label(title, 16, true)
        return Spinner(context).apply {
            id = View.generateViewId()
            caption.labelFor = id
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, options).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(index)
            minimumHeight = dp(48)
            this@choice.addView(this, params(2))
        }
    }

    private fun LinearLayout.field(title: String, placeholder: String, limit: Int, variation: Int = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS): EditText {
        val caption = label(title, 16, true)
        return EditText(context).apply {
            id = View.generateViewId()
            caption.labelFor = id
            hint = placeholder
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or variation
            filters = arrayOf(InputFilter.LengthFilter(limit))
            textSize = 16f
            setTextColor(ink)
            backgroundTintList = ColorStateList.valueOf(primary)
            minimumHeight = dp(48)
            addView(this, params(2))
        }
    }

    private fun LinearLayout.action(title: String, emphasis: Boolean = false, action: () -> Unit) = Button(context).apply {
        text = title
        isAllCaps = false
        setTextColor(if (emphasis) palette.onPrimary else palette.onSecondaryContainer)
        backgroundTintList = ColorStateList.valueOf(if (emphasis) primary else palette.secondaryContainer)
        setOnClickListener { action() }
        addView(this, params(6))
    }
}
