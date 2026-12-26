package com.harness.subtitlelite

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.widget.*
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

internal object ExtraModels {
    data class Member(val name:String, val size:Long, val sha:String)
    val local = listOf(Member("model.gguf",573126848L,"70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6"))
    val final = listOf(
        Member("model.int8.onnx",239233841L,"c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
        Member("tokens.txt",315894L,"f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"))
    val busy = AtomicBoolean(false)
    fun prefs(c:Context) = c.getSharedPreferences("models_050", Context.MODE_PRIVATE)
    fun dir(c:Context, refine:Boolean) = File(c.filesDir, if(refine) "final-sense" else "mt-plamo")
    fun enabled(c:Context) = prefs(c).getBoolean("refine",false)

    private fun check(input:InputStream, member:Member, output:OutputStream? = null) {
        val sha = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(128 * 1024)
        var left = member.size
        while (left > 0) {
            val count = input.read(block, 0, minOf(left,block.size.toLong()).toInt())
            if (count <= 0) throw IOException("short input")
            sha.update(block,0,count)
            output?.write(block,0,count)
            left -= count
        }
        val digest = sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (input.read() != -1 || digest != member.sha) throw IOException("invalid model")
    }

    fun verified(c:Context, refine:Boolean):Boolean = try {
        val root = dir(c,refine)
        Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS) && (if(refine) final else local).all { m ->
            val f = File(root,m.name)
            Files.isRegularFile(f.toPath(),LinkOption.NOFOLLOW_LINKS) && f.length() == m.size &&
                f.inputStream().use { check(it,m); true }
        }
    } catch (_:Exception) { false }

    fun import(c:Context, uri:Uri, refine:Boolean) {
        require(uri.scheme == "content")
        val target = dir(c,refine)
        if (target.exists()) throw IOException("already present")
        val temp = Files.createTempDirectory(c.filesDir.toPath(),".model-stage-").toFile()
        fun save(source:InputStream, m:Member) = File(temp,m.name).outputStream().use { out ->
            check(source,m,out); out.fd.sync()
        }
        try {
            val stream = c.contentResolver.openInputStream(uri) ?: throw IOException("no input")
            stream.buffered(131072).use { input ->
                if (!refine) save(input,local.single()) else ZipInputStream(input).use { zip ->
                    for (m in final) {
                        val entry = zip.nextEntry ?: throw IOException("missing model")
                        if (entry.name != m.name || entry.size != m.size || entry.compressedSize != m.size || entry.method != 0) throw IOException("invalid entry")
                        save(zip,m)
                    }
                    if (zip.nextEntry != null) throw IOException("unexpected entry")
                }
            }
            if (target.exists()) throw IOException("already present")
            Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE)
        } finally { temp.deleteRecursively() }
    }
}

class ModelCenterActivity:Activity() {
    private lateinit var panel:LinearLayout
    private lateinit var status:TextView
    private lateinit var palette: ThemeRoles
    private val buttons = mutableListOf<Button>()
    private var picking = false
    private fun dp(x:Int) = (x * resources.displayMetrics.density).toInt()
    private fun label(s:String, size:Int = 15, bold:Boolean = false) = TextView(this).apply {
        text=s; textSize=size.toFloat(); setTextColor(if(bold) palette.onSurface else palette.onSurfaceVariant)
        if(bold) setTypeface(null,Typeface.BOLD)
        setPadding(0,dp(if(bold) 18 else 6),0,dp(5)); panel.addView(this,-1,-2)
    }
    private fun button(s:String, action:()->Unit) = Button(this).apply {
        text=s; isAllCaps=false; setTextColor(palette.onPrimary); backgroundTintList=android.content.res.ColorStateList.valueOf(palette.primary)
        setOnClickListener { action() }; buttons.add(this); panel.addView(this,-1,-2)
    }
    override fun onCreate(state:Bundle?) {
        val initial = AppTheme.roles(this)
        setTheme(if (initial.isDark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(state)
        palette = AppTheme.roles(this)
        val scroll=ScrollView(this).apply { setBackgroundColor(palette.surface) }
        panel=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL; setPadding(dp(22),dp(18),dp(22),dp(32))}
        scroll.addView(panel)
        if(Build.VERSION.SDK_INT>=30) scroll.setOnApplyWindowInsetsListener { v, i ->
            val a=i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()); v.setPadding(a.left,a.top,a.right,a.bottom); i
        }
        setContentView(scroll)
        picking = state?.getBoolean("picking") ?: false
        refresh()
    }
    override fun onSaveInstanceState(out:Bundle) { out.putBoolean("picking",picking); super.onSaveInstanceState(out) }
    private fun refresh(message:String = "") {
        panel.removeAllViews(); buttons.clear()
        label("离线模型",26,true)
        label("识别和翻译都在手机上运行。导入的文件会复制到应用私有目录；删除应用内副本不会删除原文件。")
        val c=applicationContext
        val asr=ModelPack.installedDir(c)
        label("中英流式识别  ·  200 MB",18,true)
        label(if(asr.isDirectory) "已安装，启动识别前自动复核。" else "请从首页导入中英识别模型 ZIP。")
        if (asr.isDirectory) remove("流式识别", asr)
        for(refine in listOf(false,true)) {
            val dir=ExtraModels.dir(c,refine)
            val title=if(refine) "SenseVoice 句末精修" else "PLaMo 端侧翻译"
            label("$title  ·  ${if(refine) "240" else "573"} MB",18,true)
            label(if(refine) "可选。分句结束后再识别一次，会增加耗电。导入随附的 SenseVoice ZIP，不要解压。" else "中英互译，无需 API Key。选择 0.8B Q4_K_M 的原始 GGUF 文件，不要选识别模型 ZIP。")
            if (dir.isDirectory) {
                label("已安装 · 仅在使用前校验")
                if(refine) panel.addView(Switch(this).apply {
                    text="启用句末精修"; isChecked=ExtraModels.enabled(c); setPadding(0,dp(12),0,dp(12))
                    setOnCheckedChangeListener { _,on -> ExtraModels.prefs(c).edit().putBoolean("refine",on).apply() }
                },-1,-2)
                remove(title,dir)
            } else button(if(refine) "导入精修模型 ZIP" else "导入翻译模型 GGUF") { pick(if(refine) 12 else 11) }
        }
        status=label(message)
        button("返回首页") { finish() }
        if(ExtraModels.busy.get()) waitForImport()
    }
    private fun remove(title:String, dir:File) = button("移除${title}副本") {
        AlertDialog.Builder(this).setTitle("移除$title？").setMessage("只移除本应用私有目录中的此模型，之后可重新导入。")
            .setNegativeButton("取消",null).setPositiveButton("移除") { _,_ ->
                operate {
                    require(dir.parentFile==filesDir && dir.name in setOf("mt-plamo","final-sense","asr-m2"))
                    if (!Files.isDirectory(dir.toPath(),LinkOption.NOFOLLOW_LINKS)) throw IOException()
                    val members = when(dir.name) {
                        "mt-plamo" -> ExtraModels.local.map { it.name }
                        "final-sense" -> ExtraModels.final.map { it.name }
                        else -> listOf("encoder.onnx","decoder.onnx","joiner.onnx","tokens.txt","silero_vad.onnx")
                    }
                    if (dir.list()?.any { it !in members } != false) throw IOException()
                    members.forEach { Files.deleteIfExists(File(dir,it).toPath()) }
                    Files.deleteIfExists(dir.toPath())
                    if(dir.name=="final-sense") ExtraModels.prefs(this).edit().putBoolean("refine",false).apply()
                    "已移除应用内副本。"
                }
            }.show()
    }
    @Suppress("DEPRECATION")
    private fun pick(code:Int) {
        if (picking || ExtraModels.busy.get() || CaptureService.state().busy) return
        try {
            picking=true
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),code)
        } catch (_:RuntimeException) { picking=false; status.text="无法打开系统文件选择器。" }
    }
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(code:Int,result:Int,data:Intent?) {
        super.onActivityResult(code,result,data); picking=false
        val uri = data?.data ?: return
        if (result==RESULT_OK && code in 11..12) operate {
            ExtraModels.import(applicationContext,uri,code==12); "模型校验通过，已导入。"
        }
    }
    private fun operate(block:()->String) {
        if(CaptureService.state().busy || !ExtraModels.busy.compareAndSet(false,true)) return
        outcome=""
        Thread({
            try { outcome=block() } catch (_:Exception) { outcome="未完成。请检查文件版本、可用空间和当前模型状态。" }
            finally { ExtraModels.busy.set(false) }
        },"subtitle-models").start()
        waitForImport()
    }
    private fun waitForImport() {
        if(isDestroyed || isFinishing) return
        if(!ExtraModels.busy.get()) { refresh(outcome); return }
        buttons.forEach { it.isEnabled=false }
        status.text="正在处理模型，请稍候…"
        panel.postDelayed({waitForImport()},300)
    }
    private companion object { @Volatile var outcome="" }
}
