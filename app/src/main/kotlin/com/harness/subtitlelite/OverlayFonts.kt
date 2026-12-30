package com.harness.subtitlelite

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 字体只从应用私有目录加载；导入时经系统文档 picker 读取一次并复制为受控文件名，
 * 不保存外部绝对 URI、不申请持久 URI 权限。临时文件在最终落位前校验魔数、字节上限与 Typeface 解析。
 */
internal object OverlayFonts {
    private const val DIR = "overlay_fonts"
    private const val MAX_BYTES = 16 * 1024 * 1024
    private val cache = HashMap<String, Typeface?>()

    private fun directory(context: Context): File = File(context.filesDir, DIR)

    @Synchronized
    fun typeface(context: Context, key: String): Typeface? {
        val safe = OverlayStyleRules.sanitizeFontKey(key)
        if (safe.isEmpty()) return null
        val file = File(directory(context), safe)
        if (!file.isFile) return null
        val stamp = "$safe:${file.lastModified()}:${file.length()}"
        if (cache.containsKey(stamp)) return cache[stamp]
        val loaded = try { Typeface.createFromFile(file) } catch (_: RuntimeException) { null }
        cache[stamp] = loaded
        return loaded
    }

    fun resolve(context: Context, key: String, italic: Boolean = false, regular: Boolean = false): Typeface {
        val base = typeface(context, key) ?: Typeface.create(if (regular) "sans-serif" else "sans-serif-medium", Typeface.NORMAL)
        return if (italic) Typeface.create(base, Typeface.ITALIC) else base
    }

    @Suppress("DEPRECATION")
    fun displayName(key: String): String =
        if (OverlayStyleRules.sanitizeFontKey(key).isEmpty()) "系统默认字体" else key

    /**
     * 读取 picker 返回的 Uri，只写入私有目录的 `<slot>.tmp`，校验通过后原子替换为 `<slot>.ttf|otf`。
     * 失败时不改动旧字体并删除临时文件；异常信息不含原始 Uri。
     */
    @Synchronized
    fun import(context: Context, uri: Uri, slot: String): String {
        require(slot == "source" || slot == "translation") { "unknown font slot" }
        val directory = directory(context)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create font directory")
        val staging = File(directory, "$slot.tmp")
        val magic = ByteArray(4)
        var magicLength = 0
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("cannot open font")
            input.use { source ->
                FileOutputStream(staging).use { output ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (total + count > MAX_BYTES) throw IOException("font too large")
                        if (magicLength < 4) {
                            val copy = minOf(count, 4 - magicLength)
                            System.arraycopy(buffer, 0, magic, magicLength, copy)
                            magicLength += copy
                        }
                        output.write(buffer, 0, count)
                        total += count
                    }
                    if (total == 0L) throw IOException("empty font")
                    output.fd.sync()
                }
            }
            if (magicLength < 4) throw IOException("truncated font")
            val tag = String(magic, Charsets.US_ASCII)
            val ttf = (magic[0].toInt() == 0 && magic[1].toInt() == 0 && magic[2].toInt() == 1 && magic[3].toInt() == 0) ||
                tag == "true"
            val otf = tag == "OTTO"
            if (!ttf && !otf) throw IOException("not a TTF/OTF font")
            // Android 对无效/不支持的字体会抛 RuntimeException；在替换旧字体之前验证。
            try { Typeface.createFromFile(staging) } catch (_: RuntimeException) { throw IOException("font cannot be parsed") }
            val extension = if (otf) "otf" else "ttf"
            val key = "$slot.$extension"
            val target = File(directory, key)
            try {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            // 同一 slot 只保留一种扩展名，避免旧文件占空间或误被加载。
            val other = if (otf) File(directory, "$slot.ttf") else File(directory, "$slot.otf")
            try { Files.deleteIfExists(other.toPath()) } catch (_: IOException) { }
            cache.clear()
            return key
        } finally {
            try { Files.deleteIfExists(staging.toPath()) } catch (_: IOException) { }
        }
    }

    /** 恢复系统字体时清理该 slot 的私有字体文件。 */
    @Synchronized
    fun remove(context: Context, key: String) {
        val safe = OverlayStyleRules.sanitizeFontKey(key)
        if (safe.isEmpty()) return
        val directory = directory(context)
        val target = File(directory, safe)
        if (target.parentFile?.canonicalFile == directory.canonicalFile) {
            try { Files.deleteIfExists(target.toPath()) } catch (_: IOException) { }
        }
        cache.clear()
    }
}
