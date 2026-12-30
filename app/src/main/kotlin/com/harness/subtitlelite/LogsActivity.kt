package com.harness.subtitlelite

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 记录中心的两个显式页面：运行日志只读 run_logs，会话记录只读 transcripts。
 * 两个入口分别渲染、查看、导出和清除；导出先写独立临时快照，再经系统文件对话框交付，不共享静态正文。
 */
class LogsActivity : Activity() {
    companion object {
        private const val EXPORT_REQUEST = 41
        private const val EXTRA_PAGE = "com.harness.subtitlelite.records.PAGE"
        private const val PAGE_LOGS = "run_logs"
        private const val PAGE_TRANSCRIPTS = "transcripts"
        private const val STATE_TOKEN = "records.export.token"
        private const val STATE_NAME = "records.export.name"
        private const val DISPLAY_LOG_CHARS = 150_000
        private const val EXPORT_LOG_CHARS = 250_000
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC)

        /** 首页“运行日志”按钮的显式路由。 */
        internal fun logsIntent(context: Context): Intent =
            Intent(context, LogsActivity::class.java).putExtra(EXTRA_PAGE, PAGE_LOGS)

        /** 首页“会话记录”按钮的显式路由。 */
        internal fun transcriptsIntent(context: Context): Intent =
            Intent(context, LogsActivity::class.java).putExtra(EXTRA_PAGE, PAGE_TRANSCRIPTS)
    }

    private enum class Page { LOGS, TRANSCRIPTS }

    private var page = Page.LOGS
    private var palette: ThemeRoles? = null
    private val ink: Int get() = palette?.onSurface ?: 0xFF1B1B1F.toInt()
    private val muted: Int get() = palette?.onSurfaceVariant ?: 0xFF55565E.toInt()
    private val accent: Int get() = palette?.primary ?: 0xFF375A7F.toInt()
    private val tint: Int get() = palette?.secondaryContainer ?: 0xFFDCE7F5.toInt()
    private val onTint: Int get() = palette?.onSecondaryContainer ?: 0xFF152A3D.toInt()
    private lateinit var panel: LinearLayout
    private var message = ""
    private var pendingExport: PendingExport? = null
    private var exportPreparing = false

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        val initial = AppTheme.roles(this)
        setTheme(if (initial.isDark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        palette = AppTheme.roles(this)
        page = if (intent?.getStringExtra(EXTRA_PAGE) == PAGE_TRANSCRIPTS) Page.TRANSCRIPTS else Page.LOGS
        pendingExport = PendingExport.restore(savedInstanceState?.getString(STATE_TOKEN), savedInstanceState?.getString(STATE_NAME))
        // 首次初始化会幂等恢复异常退出的活动检查点；活动会话的文件绝不由查看/清除页处理。
        Persistence.initialize(applicationContext)
        try {
            RecordExportFiles.cleanupStale(RecordExportFiles.directory(cacheDir), System.currentTimeMillis())
        } catch (_: RuntimeException) {
            // 清理旧导出暂存失败不影响页面数据；新导出使用全新令牌。
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(palette?.surface ?: 0xFFFAF9FD.toInt())
            isFillViewport = true
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(panel)
        if (Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener { view, insets ->
                val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
                insets
            }
            window.setDecorFitsSystemWindows(false)
        }
        // 必须先安装 DecorView；在 setContentView 之前读取 window.insetsController 会在 PhoneWindow 内抛 NPE。
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 30) {
            val appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val wanted = if (palette?.isDark == true) 0 else appearance
            window.insetsController?.setSystemBarsAppearance(wanted, appearance)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingExport?.let {
            outState.putString(STATE_TOKEN, it.token)
            outState.putString(STATE_NAME, it.suggestedName)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        panel.removeAllViews()
        if (page == Page.TRANSCRIPTS) renderTranscripts() else renderLogs()
        addButton("返回", 18) { finish() }
    }

    /** 会话记录专用渲染与操作；不读取运行日志内容，也不触碰 active-* 检查点。 */
    private fun renderTranscripts() {
        addText("会话记录", 24, 4, ink, true)
        addText("仅显示已保存的字幕会话 TXT，包含正常结束以及异常退出后恢复的已保存会话。每份包含本次会话内存中保留的定稿字幕（最多 200 段）；最多保留最近 5 份。正在录制的活动检查点不在列表中，清除已保存记录不会影响它。", 13, 6)
        if (message.isNotBlank()) addText(message, 14, 8, accent, true)
        val store = Persistence.transcriptStore(this)
        val records = try {
            store.list()
        } catch (_: RuntimeException) {
            addText("无法读取会话记录目录；已保存文件未被改动，请确认本机存储可用后重试。", 14, 10, muted)
            return
        }
        addText("查看只读取开头 ${RecordContent.DEFAULT_PREVIEW_BYTES / 1024} KiB；超大或损坏的文件会显示降级提示。导出在后台为这一份记录建立独立的 UTF-8 快照（上限 ${RecordContent.MAX_TRANSCRIPT_EXPORT_BYTES / (1024 * 1024)} MiB），不会混入运行日志或活动检查点。", 13, 4)
        if (records.isEmpty()) {
            addText("暂无已保存的会话记录。空会话或未能成功保存的会话不会出现在这里。", 14, 10, muted)
            return
        }
        for (record in records) {
            addButton("${displayTime(record.key)} · ${record.sizeBytes} 字节 · 查看 / 导出 TXT", 10) {
                showTranscript(store, record)
            }
        }
        addButton("删除全部已保存会话（${records.size} 份）", 8) {
            confirmClear("删除所有已保存的字幕会话 TXT？此操作只清除完成记录，不会删除正在录制的活动检查点或运行日志，且不可恢复。") {
                val count = try {
                    store.deleteSaved()
                } catch (_: RuntimeException) {
                    -1
                }
                message = if (count >= 0) "已删除 $count 份已保存会话记录；活动检查点和运行日志未改动。" else "清除已保存会话失败：本机存储暂时不可用。"
                render()
            }
        }
    }

    /** 运行日志专用渲染与操作；不列出、不读取、不修改任何字幕会话文件。 */
    private fun renderLogs() {
        addText("运行日志", 24, 4, ink, true)
        addText("仅本机应用私有目录。运行日志只含脱敏元数据（事件、时间、计数、错误分类），不写入字幕正文、译文、凭据、URL、音频或异常消息。", 13, 6)
        if (message.isNotBlank()) addText(message, 14, 8, accent, true)
        val store = Persistence.logStore(this)
        if (store == null) {
            addText("运行日志暂时不可用：无法连接本机日志目录。不会显示或改动会话记录。", 14, 10, muted)
            return
        }
        val files = store.files()
        addText("脱敏运行元数据：单文件上限 1 MiB，当前 + 滚动归档合计最多 5 个文件。与字幕会话的 5 份记录完全独立保存、分别查看、分别导出、分别清除。", 13, 4)
        if (files.isEmpty()) addText("暂无运行日志。", 14, 10, muted)
        for (file in files) {
            addButton("${file.name} · ${file.length()} 字节 · 查看", 8) {
                showLog(store, file)
            }
        }
        addButton("导出当前运行日志（TXT）", 10) {
            beginExport("SubtitleLite-run-logs-${stamp()}.log") { destination ->
                store.snapshotAllForExport(destination, maxChars = RotatingLogStore.EXPORT_TEXT_CHARS)
            }
        }
        addButton("清空运行日志（保留会话记录）", 4) {
            confirmClear("清空应用内所有运行日志文件？仅删除 run.log 与轮转归档；字幕会话记录和活动检查点不受影响，此操作不可恢复。") {
                val count = try {
                    store.clear()
                } catch (_: RuntimeException) {
                    -1
                }
                message = if (count >= 0) "已删除 $count 个运行日志文件；会话记录未改动。" else "清空运行日志失败：本机存储暂时不可写。"
                render()
            }
        }
    }

    private fun showTranscript(store: TranscriptStore, record: TranscriptRecord) {
        val preview = store.preview(record)
        val body = when (preview.state) {
            RecordTextState.OK -> {
                val content = preview.text.ifBlank { "（该会话记录没有可显示的文本。）" }
                if (preview.truncated) {
                    content + "\n\n…（仅显示开头部分；共 ${preview.totalBytes} 字节。导出会校验并保存完整有效文本。）"
                } else content
            }
            RecordTextState.EMPTY -> "（该记录文件为空，无法查看或导出。）"
            RecordTextState.MISSING -> "（该记录已不存在，可能刚被清除或被新会话轮换。）"
            RecordTextState.UNREADABLE -> "（无法读取该记录：本机存储暂时不可用。）"
            RecordTextState.INVALID -> "（记录内容异常：不是有效的 UTF-8 文本，已停止预览且不能导出。）"
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(displayTime(record.key))
            .setView(dialogBody(body))
            .setNeutralButton("删除") { _, _ ->
                confirmClear("删除这份已保存的会话记录 TXT？此操作只删除该份完成记录，不会删除活动检查点或运行日志，且不可恢复。") {
                    val deleted = try {
                        store.delete(record.file)
                    } catch (_: RuntimeException) {
                        false
                    }
                    message = if (deleted) "已删除该份已保存的会话记录。" else "该记录已不存在或无法删除。"
                    render()
                }
            }
            .setNegativeButton("关闭", null)
        if (preview.state == RecordTextState.OK && preview.text.isNotBlank()) {
            builder.setPositiveButton("导出 TXT") { _, _ ->
                beginExport("SubtitleLite-session-${record.key}.txt") { destination ->
                    store.snapshot(record, destination)
                }
            }
        }
        builder.show()
    }

    private fun showLog(store: RotatingLogStore, file: File) {
        val content = store.read(file, DISPLAY_LOG_CHARS)
        val body = content.ifBlank { "（该日志为空、已被清除或轮换，或无法读取。）" }
        val builder = AlertDialog.Builder(this)
            .setTitle("运行日志 · ${file.name}")
            .setView(dialogBody(body))
            .setNegativeButton("关闭", null)
        if (content.isNotBlank()) {
            builder.setPositiveButton("导出此日志") { _, _ ->
                beginExport("SubtitleLite-${file.name.removeSuffix(".log")}-${stamp()}.txt") { destination ->
                    store.snapshot(file, destination)
                }
            }
        }
        builder.show()
    }

    private fun dialogBody(text: String): ScrollView = ScrollView(this).apply {
        setPadding(dp(14), dp(8), dp(14), dp(8))
        addView(TextView(this@LogsActivity).apply {
            this.text = text
            textSize = 13f
            setTextColor(ink)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        })
    }

    private fun confirmClear(messageText: String, action: () -> Unit) {
        AlertDialog.Builder(this).setTitle("确认删除").setMessage(messageText)
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> action() }
            .show()
    }

    private fun snapshotMessage(outcome: SnapshotOutcome): String = when (outcome) {
        SnapshotOutcome.OK -> ""
        SnapshotOutcome.EMPTY -> "导出失败：记录内容为空。"
        SnapshotOutcome.MISSING -> "导出失败：记录已不存在，可能已被清除或轮换。"
        SnapshotOutcome.INVALID -> "导出失败：记录内容异常，不是有效的 UTF-8 文本。"
        SnapshotOutcome.TOO_LARGE -> "导出失败：记录超过本页允许的导出大小上限。"
        SnapshotOutcome.FAILED -> "导出失败：无法在本机准备临时导出文件。"
    }

    /**
     * 在后台建立唯一快照并把令牌挂到当前 Activity（可随实例状态保存）。不把正文放进静态变量、
     * Intent 或日志；失败或离开 Activity 会清理本次令牌对应的暂存文件。
     */
    private fun beginExport(suggestedName: String, prepare: (File) -> SnapshotOutcome) {
        if (exportPreparing || pendingExport != null) {
            message = "已有导出正在进行，请先完成或取消系统文件选择。"
            render()
            return
        }
        val pending = PendingExport.create(suggestedName)
        val directory = RecordExportFiles.directory(cacheDir)
        val destination = pending?.let { RecordExportFiles.path(directory, it.token) }
        if (pending == null || destination == null) {
            message = "导出失败：无法生成本次导出的安全文件名。"
            render()
            return
        }
        exportPreparing = true
        message = "正在准备导出…"
        render()
        val work = Thread({
            val outcome = try {
                prepare(destination)
            } catch (_: RuntimeException) {
                SnapshotOutcome.FAILED
            }
            runOnUiThread {
                exportPreparing = false
                if (isFinishing || isDestroyed) {
                    RecordExportFiles.delete(directory, pending.token)
                    return@runOnUiThread
                }
                if (outcome == SnapshotOutcome.OK) {
                    pendingExport = pending
                    message = "请选择导出的保存位置…"
                    render()
                    openExportPicker(pending)
                } else {
                    RecordExportFiles.delete(directory, pending.token)
                    message = snapshotMessage(outcome)
                    render()
                }
            }
        }, "SubtitleLite-RecordPrepare")
        try {
            work.start()
        } catch (_: RuntimeException) {
            exportPreparing = false
            RecordExportFiles.delete(directory, pending.token)
            message = "导出失败：无法启动导出准备。"
            render()
        }
    }

    @Suppress("DEPRECATION")
    private fun openExportPicker(pending: PendingExport) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain").putExtra(Intent.EXTRA_TITLE, pending.suggestedName)
        try {
            startActivityForResult(intent, EXPORT_REQUEST)
        } catch (_: RuntimeException) {
            pendingExport = null
            RecordExportFiles.delete(RecordExportFiles.directory(cacheDir), pending.token)
            message = "无法打开系统文件保存对话框。"
            render()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != EXPORT_REQUEST) return
        val pending = pendingExport
        pendingExport = null
        val directory = RecordExportFiles.directory(cacheDir)
        val uri: Uri? = data?.data
        if (pending == null) return
        val snapshot = RecordExportFiles.path(directory, pending.token)
        if (resultCode != RESULT_OK || uri == null) {
            RecordExportFiles.delete(directory, pending.token)
            render()
            return
        }
        if (snapshot == null || !snapshot.isFile) {
            RecordExportFiles.delete(directory, pending.token)
            message = "导出失败：临时导出快照已失效，请重新导出。"
            render()
            return
        }
        val resolver = applicationContext.contentResolver
        val outputName = pending.suggestedName
        val token = pending.token
        val work = Runnable {
            var exported = false
            var failure = ""
            try {
                val raw = resolver.openOutputStream(uri, "wt") ?: throw IOException("output unavailable")
                raw.use { output ->
                    FileInputStream(snapshot).use { input ->
                        val buffer = ByteArray(8 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count > 0) output.write(buffer, 0, count)
                        }
                    }
                    output.flush()
                }
                exported = true
            } catch (_: IOException) {
                failure = "导出失败：无法写入所选位置。"
            } catch (_: SecurityException) {
                failure = "导出失败：请确认所选位置可写。"
            } catch (_: RuntimeException) {
                failure = "导出失败：请确认所选位置可写。"
            } finally {
                RecordExportFiles.delete(directory, token)
            }
            val result = if (exported) "已导出 UTF-8 TXT：$outputName" else failure
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    message = result
                    Toast.makeText(this, result, Toast.LENGTH_SHORT).show()
                    render()
                }
            }
        }
        try {
            Thread(work, "SubtitleLite-RecordExport").start()
        } catch (_: RuntimeException) {
            RecordExportFiles.delete(directory, token)
            message = "导出失败：无法启动导出写入。"
            render()
        }
    }

    private fun displayTime(key: String): String {
        val ms = key.substringBefore('-').toLongOrNull() ?: return key
        return try {
            TIME.format(Instant.ofEpochMilli(ms))
        } catch (_: RuntimeException) {
            key
        }
    }

    private fun stamp(): String = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
        .withZone(ZoneOffset.UTC).format(Instant.now())

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun addText(value: String, size: Int, top: Int, color: Int = muted, bold: Boolean = false): TextView {
        val view = TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        addView(panel, view, top)
        return view
    }

    private fun addButton(value: String, top: Int, action: () -> Unit): Button {
        val view = Button(this).apply {
            text = value
            isAllCaps = false
            minWidth = 0
            minHeight = dp(48)
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            backgroundTintList = null
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(tint)
            }
            stateListAnimator = null
            setTextColor(onTint)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { action() }
        }
        addView(panel, view, top)
        return view
    }

    private fun addView(panel: LinearLayout, view: View, top: Int) {
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.topMargin = dp(top)
        panel.addView(view, params)
    }
}
