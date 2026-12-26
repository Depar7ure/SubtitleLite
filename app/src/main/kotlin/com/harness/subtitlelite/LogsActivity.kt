package com.harness.subtitlelite

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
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
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 普通用户可用的记录中心：运行日志（脱敏元数据）与字幕会话 TXT（最多 5 份）分别列表、查看、导出、清除。
 * 所有内容都来自应用私有目录；导出经系统 ACTION_CREATE_DOCUMENT，不静默覆盖外部文件。
 */
class LogsActivity : Activity() {
    private companion object {
        const val EXPORT_REQUEST = 41
        var exportContent: String? = null
        var exportName: String = "SubtitleLite.txt"
        val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC)
    }

    private lateinit var palette: ThemeRoles
    private val ink: Int get() = palette.onSurface
    private val muted: Int get() = palette.onSurfaceVariant
    private val accent: Int get() = palette.primary
    private val tint: Int get() = palette.secondaryContainer
    private val onTint: Int get() = palette.onSecondaryContainer
    private lateinit var panel: LinearLayout
    private var message = ""

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        val initial = AppTheme.roles(this)
        setTheme(if (initial.isDark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        palette = AppTheme.roles(this)
        Persistence.initialize(applicationContext)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(palette.surface)
            isFillViewport = true
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(panel)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            scroll.setOnApplyWindowInsetsListener { view, insets ->
                val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
                insets
            }
            val appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val wanted = if (palette.isDark) 0 else appearance
            window.insetsController?.setSystemBarsAppearance(wanted, appearance)
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        panel.removeAllViews()
        addText("运行日志与会话记录", 24, 4, ink, true)
        addText("仅本机应用私有目录。运行日志只含脱敏元数据（事件、时间、计数、错误分类），绝不写字幕正文、凭据、URL、音频或异常消息；字幕会话 TXT 单独保存并在下方列出。", 13, 6)
        if (message.isNotBlank()) addText(message, 14, 8, accent, true)
        val transcripts = Persistence.transcriptStore(this).let { store ->
            addText("字幕会话记录", 19, 18, accent, true)
            addText("每成功开始并关闭一次有字幕的会话保存一份 UTF-8 TXT；最多保留最近 5 份，完成文件经临时文件落盘后原子转正。", 13, 4)
            val records = store.list()
            if (records.isEmpty()) addText("暂无已保存的会话记录。空会话或启动失败的会话不会保存。", 14, 8, muted)
            for (record in records) {
                addButton("${displayTime(record.key)} · ${record.sizeBytes} 字节 · 查看 / 导出 TXT", 8) {
                    showTranscript(store, record)
                }
            }
            if (records.isNotEmpty()) {
                addButton("删除全部会话记录（${records.size} 份）", 6) { confirmClear("删除所有已保存的字幕会话 TXT？此操作不可恢复。") {
                    val count = store.deleteAll()
                    message = "已删除 $count 个会话文件。"
                    render()
                } }
            }
            records
        }
        if (transcripts.isEmpty()) { /* 空态已显示 */ }

        addText("运行日志", 19, 20, accent, true)
        RunLog.attach(Persistence.logDirectory(this))
        val store = RunLog.current()
        addText("脱敏运行元数据：单文件上限 1 MiB，当前 + 滚动归档合计最多 5 个文件。与上面的字幕会话五份完全独立、分别清除。", 13, 4)
        val files = store?.files().orEmpty()
        if (files.isEmpty()) addText("暂无运行日志。", 14, 8, muted)
        for (file in files) {
            addButton("${file.name} · ${file.length()} 字节 · 查看", 8) { showLog(store!!, file) }
        }
        addButton("导出当前运行日志（TXT）", 8) {
            val current = RunLog.current()
            if (current == null) { message = "运行日志尚未初始化。"; render(); return@addButton }
            val text = buildString {
                append("SubtitleLite 运行日志导出（UTF-8，仅脱敏元数据）\n")
                append("导出时间(UTC): ${TIME.format(Instant.now())}\n")
                append("文件数: ${current.files().size}，单文件上限 1 MiB\n")
                for (file in current.files()) {
                    append("\n===== ${file.name} =====\n")
                    append(current.read(file, 250_000))
                    if (length > 900_000) break
                }
            }
            requestExport(text, "SubtitleLite-run-logs-${stamp()}.log")
        }
        addButton("清空运行日志（保留会话 TXT）", 4) { confirmClear("清空应用内所有运行日志文件？字幕会话 TXT 不受影响，此操作不可恢复。") {
            val count = RunLog.current()?.clear() ?: 0
            message = "已删除 $count 个运行日志文件。"
            render()
        } }
        addButton("返回", 18) { finish() }
    }

    private fun showTranscript(store: TranscriptStore, record: TranscriptRecord) {
        val content = store.readRecord(record)
        val dialog = AlertDialog.Builder(this)
            .setTitle(displayTime(record.key))
            .setView(dialogBody(if (content.isBlank()) "（读取失败或文件为空）" else content))
            .setPositiveButton("导出 TXT") { _, _ ->
                requestExport(content, "SubtitleLite-session-${record.key}.txt")
            }
            .setNeutralButton("删除") { _, _ ->
                confirmClear("删除这份会话 TXT？此操作不可恢复。") {
                    store.delete(record.file)
                    message = "已删除该会话记录。"
                    render()
                }
            }
            .setNegativeButton("关闭", null)
            .create()
        // 删除后不保留旧对话框内容；先置空再确认关闭由按钮默认处理。
        dialog.show()
    }

    private fun showLog(store: RotatingLogStore, file: File) {
        val content = store.read(file, 150_000)
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setView(dialogBody(if (content.isBlank()) "（暂无内容）" else content))
            .setPositiveButton("导出此日志") { _, _ ->
                requestExport(content, "SubtitleLite-${file.name.removeSuffix(".log")}-${stamp()}.txt")
            }
            .setNegativeButton("关闭", null)
            .show()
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

    @Suppress("DEPRECATION")
    private fun requestExport(content: String, name: String) {
        exportContent = content
        exportName = name
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain").putExtra(Intent.EXTRA_TITLE, name)
        try {
            startActivityForResult(intent, EXPORT_REQUEST)
        } catch (_: RuntimeException) {
            exportContent = null
            message = "无法打开系统文件保存对话框。"
            render()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != EXPORT_REQUEST) return
        val content = exportContent
        exportContent = null
        val uri: Uri? = data?.data
        if (resultCode != RESULT_OK || uri == null || content == null) return
        Thread({
            val result = try {
                val output = contentResolver.openOutputStream(uri, "wt") ?: throw IOException("output unavailable")
                output.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                "已导出 UTF-8 TXT：$exportName"
            } catch (_: IOException) {
                "导出失败：无法写入所选位置。"
            } catch (_: RuntimeException) {
                "导出失败：请确认所选位置可写。"
            }
            runOnUiThread {
                if (!isDestroyed) {
                    message = result
                    Toast.makeText(this, result, Toast.LENGTH_SHORT).show()
                    render()
                }
            }
        }, "SubtitleLite-RecordExport").start()
    }

    private fun displayTime(key: String): String {
        val ms = key.substringBefore('-').toLongOrNull() ?: return key
        return TIME.format(Instant.ofEpochMilli(ms))
    }

    private fun stamp(): String = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
        .withZone(ZoneOffset.UTC).format(Instant.now())

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun addText(value: String, size: Int, top: Int, color: Int = muted, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            setLineSpacing(dp(2).toFloat(), 1f)
            addView(panel, this, top)
        }

    private fun addButton(value: String, top: Int, action: () -> Unit): Button =
        Button(this).apply {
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
            addView(panel, this, top)
        }

    private fun addView(panel: LinearLayout, view: View, top: Int) {
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.topMargin = dp(top)
        panel.addView(view, params)
    }
}
