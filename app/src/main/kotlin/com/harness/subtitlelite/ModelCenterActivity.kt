package com.harness.subtitlelite

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.*
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PLaMo / SenseVoice 的模型目录与校验入口。两者和 M2 共用 `filesDir/models` 根，
 * 由 [ModelDownloadPolicy] 统一固定规格、目录布局与安装策略；本对象只剩 Android 偏好与最小转发。
 */
internal object ExtraModels {
    data class Member(val name: String, val size: Long, val sha: String)

    val local: List<Member> = ModelCatalog.plamo.members.map { Member(it.name, it.size, it.sha256) }
    val final: List<Member> = ModelCatalog.senseVoice.members.map { Member(it.name, it.size, it.sha256) }

    /** 与首页 importingModel 共享，模型下载、手动导入、移除和采集启动互斥。 */
    val busy = AtomicBoolean(false)

    fun prefs(c: Context) = c.getSharedPreferences("models_050", Context.MODE_PRIVATE)

    fun kind(refine: Boolean): ModelKind = if (refine) ModelKind.SENSE_VOICE else ModelKind.PLAMO

    fun spec(refine: Boolean): ModelSpec = ModelCatalog.spec(kind(refine))

    fun dir(c: Context, refine: Boolean): File = ModelStoragePolicy.dir(c.filesDir, kind(refine))

    fun enabled(c: Context) = prefs(c).getBoolean("refine", false)

    fun presence(c: Context, refine: Boolean): ModelPresence = try {
        ModelInstalledPolicy.presence(dir(c, refine), spec(refine))
    } catch (_: SecurityException) {
        ModelPresence.INCOMPLETE
    } catch (_: RuntimeException) {
        ModelPresence.INCOMPLETE
    }

    fun hasModel(c: Context, refine: Boolean): Boolean = presence(c, refine) == ModelPresence.READY

    /** 完整读取并核对大小与 SHA-256；只在采集等工作线程、且目录初始化成功后调用。 */
    fun verified(c: Context, refine: Boolean): Boolean = ModelInstalledPolicy.verify(dir(c, refine), spec(refine))

    /** 手动导入与下载共用同一成员校验、暂存与原子发布实现；只接受系统文件选择器返回的 content URI。 */
    fun import(c: Context, uri: android.net.Uri, refine: Boolean) {
        if (uri.scheme != "content") throw ModelPolicyException("请选择系统文件选择器中的模型原件。")
        ModelStoragePolicy.initialize(c.filesDir)
        val expected = spec(refine)
        ModelInstaller.install(dir(c, refine), expected) {
            c.contentResolver.openInputStream(uri) ?: throw ModelPolicyException("无法打开所选模型原件。")
        }
    }
}

class ModelCenterActivity : Activity() {
    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private lateinit var scroller: ScrollView
    private lateinit var palette: ThemeRoles
    private val buttons = mutableListOf<Button>()
    private var picking = false

    private companion object {
        const val PICK_ASR = 10
        const val PICK_PLAMO = 11
        const val PICK_SENSE = 12
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun label(s: String, size: Int = 15, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size.toFloat()
        setTextColor(if (bold) palette.onSurface else palette.onSurfaceVariant)
        if (bold) setTypeface(null, Typeface.BOLD)
        setPadding(0, dp(if (bold) 18 else 6), 0, dp(5))
        panel.addView(this, -1, -2)
    }

    private fun button(s: String, action: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        setTextColor(palette.onPrimary)
        backgroundTintList = android.content.res.ColorStateList.valueOf(palette.primary)
        setOnClickListener { action() }
        buttons.add(this)
        panel.addView(this, -1, -2)
    }

    private fun showMessage(text: String) {
        status.text = text
        status.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    override fun onCreate(state: Bundle?) {
        val initial = AppTheme.roles(this)
        setTheme(if (initial.isDark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(state)
        palette = AppTheme.roles(this)
        val scroll = ScrollView(this).apply { setBackgroundColor(palette.surface) }
        scroller = scroll
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(32))
        }
        scroll.addView(panel)
        if (Build.VERSION.SDK_INT >= 30) scroll.setOnApplyWindowInsetsListener { v, i ->
            val a = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(a.left, a.top, a.right, a.bottom)
            i
        }
        setContentView(scroll)
        picking = state?.getBoolean("picking") ?: false
        refresh()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putBoolean("picking", picking)
        super.onSaveInstanceState(out)
    }

    private fun presenceOf(dir: File, spec: ModelSpec): ModelPresence = try {
        ModelInstalledPolicy.presence(dir, spec)
    } catch (_: SecurityException) {
        ModelPresence.INCOMPLETE
    } catch (_: RuntimeException) {
        ModelPresence.INCOMPLETE
    }

    private fun refresh(message: String = "") {
        panel.removeAllViews()
        buttons.clear()
        label("模型中心", 26, true)
        label("识别、翻译与句末精修都在手机上运行。仅点击下载按钮时联网，下载后校验官方原件；不会自动切换翻译方式或开启精修。")
        val c = applicationContext
        val busy = ExtraModels.busy.get()
        status = label("")
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE

        // 模型下载/导入/移除由同一个忙标志串行执行；忙时不在 UI 线程初始化或重建目录。
        var initError = ""
        if (!busy) {
            initError = try {
                ModelStoragePolicy.initialize(c.filesDir)
                ""
            } catch (failure: IOException) {
                failure.message ?: "模型目录初始化失败，请重试。"
            } catch (failure: RuntimeException) {
                "模型目录初始化失败，请重试。"
            }
        }
        if (initError.isNotEmpty()) {
            label("模型目录初始化未完成：$initError", 16, true).apply { setTextColor(palette.error) }
            label("原有模型文件保留，未被覆盖或删除。请排除冲突或释放空间后重试。")
            button("重试模型目录初始化") { refresh() }
            button("返回首页") { finish() }
            scroller.post { scroller.scrollTo(0, 0) }
            return
        }
        if (!busy) {
            val task = ModelTasks.snapshot()
            if (message.isNotEmpty()) showMessage(message)
            else if (task.phase == ModelTasks.Phase.SUCCESS || task.phase == ModelTasks.Phase.FAILED) showMessage(task.message)
        }

        renderAsr(c)
        renderExtra(c, refine = false)
        renderExtra(c, refine = true)

        label("模型存放在应用私有目录。手动导入只复制所选原件，移除应用内副本不会删除原文件。")
        button("返回首页") { finish() }
        // 状态、进度与失败原因位于页首：开始、失败重试、旋转重建或完成后的刷新都回到页首显示。
        scroller.post { scroller.scrollTo(0, 0) }
        if (ExtraModels.busy.get()) waitForImport()
    }

    private fun renderAsr(c: Context) {
        val spec = ModelCatalog.asr
        label("${spec.kind.title}  ·  约 ${ModelFormat.mib(spec.bytes)}", 18, true)
        label(spec.sourceNote)
        label(spec.licenseNote)
        val dir = ModelPack.installedDir(c)
        when (presenceOf(dir, spec)) {
            ModelPresence.READY -> {
                label("已安装，使用前自动校验。")
                remove("流式识别", ModelKind.ASR)
            }
            ModelPresence.INCOMPLETE -> {
                label("检测到不完整或损坏的副本；不会覆盖，请先移除后重新下载或导入。")
                remove("流式识别", ModelKind.ASR)
            }
            ModelPresence.ABSENT -> {
                label("尚未安装。可点击下载，或手动导入官方原件。")
                downloadButton(ModelKind.ASR, "中英流式识别模型")
                button("手动导入识别模型 ZIP") { pick(PICK_ASR) }
            }
        }
    }

    private fun renderExtra(c: Context, refine: Boolean) {
        val kind = ExtraModels.kind(refine)
        val spec = ModelCatalog.spec(kind)
        val title = if (refine) "SenseVoice 句末精修" else "PLaMo 端侧翻译"
        label("$title  ·  约 ${ModelFormat.mib(spec.bytes)}", 18, true)
        label(spec.sourceNote)
        label(spec.licenseNote)
        val dir = ExtraModels.dir(c, refine)
        when (presenceOf(dir, spec)) {
            ModelPresence.READY -> {
                label("已安装；仅在使用前校验。")
                if (refine) {
                    panel.addView(Switch(this).apply {
                        text = "启用句末精修"
                        isChecked = ExtraModels.enabled(c)
                        setPadding(0, dp(12), 0, dp(12))
                        setOnCheckedChangeListener { _, on ->
                            ExtraModels.prefs(c).edit().putBoolean("refine", on).apply()
                        }
                    }, -1, -2)
                }
                remove(title, kind)
            }
            ModelPresence.INCOMPLETE -> {
                label("检测到不完整或损坏的副本；不会覆盖，请先移除后重新下载或导入。")
                remove(title, kind)
            }
            ModelPresence.ABSENT -> {
                label("尚未安装。可点击下载，或手动导入官方原件。")
                downloadButton(kind, if (refine) "SenseVoice 精修模型" else "PLaMo 翻译模型")
                button(if (refine) "手动导入精修模型 ZIP" else "手动导入翻译模型 GGUF") {
                    pick(if (refine) PICK_SENSE else PICK_PLAMO)
                }
            }
        }
    }

    private fun downloadButton(kind: ModelKind, name: String) {
        val task = ModelTasks.snapshot()
        val retry = task.kind == kind && task.phase == ModelTasks.Phase.FAILED
        val action = if (retry) "重试下载" else "下载"
        button("$action$name") { download(kind) }
    }

    private fun remove(title: String, kind: ModelKind) = button("移除${title}副本") {
        AlertDialog.Builder(this).setTitle("移除$title？")
            .setMessage("只移除本应用私有目录中的此模型，之后可重新下载或导入；不影响其他模型或原文件。")
            .setNegativeButton("取消", null).setPositiveButton("移除") { _, _ ->
                operate {
                    val removed = ModelInstaller.remove(applicationContext.filesDir, ModelCatalog.spec(kind))
                    if (!removed) throw ModelPolicyException("未找到可移除的模型副本，请刷新后重试。")
                    if (kind == ModelKind.SENSE_VOICE) ExtraModels.prefs(this).edit().putBoolean("refine", false).apply()
                    "已移除应用内副本。"
                }
            }.show()
    }

    @Suppress("DEPRECATION")
    private fun pick(code: Int) {
        if (picking || ExtraModels.busy.get() || CaptureService.state().busy) return
        val mime = if (code == PICK_PLAMO) {
            arrayOf("application/octet-stream", "*/*")
        } else {
            arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")
        }
        try {
            picking = true
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, mime)
            startActivityForResult(picker, code)
        } catch (_: RuntimeException) {
            picking = false
            showMessage("无法打开系统文件选择器。")
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        picking = false
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        val kind = when (code) {
            PICK_ASR -> ModelKind.ASR
            PICK_PLAMO -> ModelKind.PLAMO
            PICK_SENSE -> ModelKind.SENSE_VOICE
            else -> return
        }
        operate {
            val c = applicationContext
            when (kind) {
                ModelKind.ASR -> ModelPack.importFromZip(c, uri)
                ModelKind.PLAMO -> ExtraModels.import(c, uri, refine = false)
                ModelKind.SENSE_VOICE -> ExtraModels.import(c, uri, refine = true)
            }
            "模型已校验并安装。"
        }
    }

    /** 仅用户点击下载按钮后进入；与手动导入、移除共用 ExtraModels.busy 和采集忙检查。 */
    private fun download(kind: ModelKind) {
        if (picking) return
        operate(kind) { ModelDownloads.download(applicationContext, kind) }
    }

    private fun operate(kind: ModelKind? = null, block: () -> String) {
        if (CaptureService.state().busy || !ExtraModels.busy.compareAndSet(false, true)) return
        ModelTasks.begin(kind)
        val worker = Thread({
            try {
                val message = block()
                ModelTasks.succeed(kind, message)
                DebugLog.event("model.operation_finished", "kind=${kind?.name ?: "MANUAL"} ok=true")
            } catch (failure: ModelPolicyException) {
                ModelTasks.fail(kind, failure.message ?: "模型操作未完成，请重试。")
                DebugLog.warn("model.operation_finished", "kind=${kind?.name ?: "MANUAL"} ok=false reason=policy")
            } catch (failure: IOException) {
                ModelTasks.fail(kind, "模型操作未完成：读写或网络异常，请重试。")
                DebugLog.warn("model.operation_finished", "kind=${kind?.name ?: "MANUAL"} ok=false reason=io")
            } catch (failure: RuntimeException) {
                ModelTasks.fail(kind, "未完成。请检查文件版本、可用空间和当前模型状态后重试。")
                DebugLog.warn("model.operation_finished", "kind=${kind?.name ?: "MANUAL"} ok=false reason=exception")
            } finally {
                ExtraModels.busy.set(false)
            }
        }, "subtitle-models")
        try {
            worker.start()
        } catch (failure: RuntimeException) {
            ExtraModels.busy.set(false)
            ModelTasks.fail(kind, "无法启动模型任务，请重试。")
            DebugLog.warn("model.operation_finished", "kind=${kind?.name ?: "MANUAL"} ok=false reason=worker_start")
            waitForImport()
            return
        }
        scroller.post { scroller.smoothScrollTo(0, 0) }
        waitForImport()
    }

    private fun waitForImport() {
        if (isDestroyed || isFinishing) return
        if (!ExtraModels.busy.get()) {
            refresh(ModelTasks.snapshot().message)
            return
        }
        buttons.forEach { it.isEnabled = false }
        val task = ModelTasks.snapshot()
        val runningKind = task.kind
        status.visibility = View.VISIBLE
        status.text = when {
            task.phase == ModelTasks.Phase.RUNNING && runningKind != null && task.total > 0 ->
                ModelFormat.progress(runningKind, task.bytes, task.total)
            else -> "正在处理模型，请稍候…"
        }
        panel.postDelayed({ waitForImport() }, 250)
    }
}
