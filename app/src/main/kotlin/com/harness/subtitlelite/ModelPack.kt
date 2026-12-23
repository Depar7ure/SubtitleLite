package com.harness.subtitlelite

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Looper
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/** M2 固定模型包：只从用户选择的 SAF 文档导入，不联网。 */
object ModelPack {
    private const val ZIP_BYTES = 200_078_837L
    private const val ZIP_SHA256 = "c31aa50088252d93430412fa403e7e66bdc1bc83fdad11f38ffb4b2fdb287d8a"
    private const val BUFFER_SIZE = 64 * 1024
    private val installLock = Any()

    private data class Model(val name: String, val size: Long, val sha256: String)

    private val models = listOf(
        Model("encoder.onnx", 181_895_032L, "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b"),
        Model("decoder.onnx", 13_091_040L, "1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa"),
        Model("joiner.onnx", 3_228_404L, "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0"),
        Model("tokens.txt", 56_317L, "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3"),
        Model("silero_vad.onnx", 1_807_522L, "a35ebf52fd3ce5f1469b2a36158dba761bc47b973ea3382b3186ca15b1f5af28"),
    )
    private val allowedNames = models.map { it.name }.toSet()

    fun installedDir(context: Context): File = File(context.filesDir, "asr-m2")

    /** 读磁盘并校验每个文件，约 200 MB；只在工作线程调用。 */
    fun isInstalled(context: Context): Boolean {
        requireWorker()
        val dir = installedDir(context)
        return try {
            Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) &&
                dir.list()?.toSet() == allowedNames &&
                models.all { model ->
                    val file = File(dir, model.name)
                    Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() == model.size &&
                        file.inputStream().use { verifyModel(it, model) }
                }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** 同步导入并返回安装路径；调用方仅传系统文件选择器返回的 URI，并在工作线程调用。 */
    @Throws(IOException::class)
    fun importFromZip(context: Context, uri: Uri): File {
        requireWorker()
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("请选择系统文件选择器中的模型 ZIP。")
        return installVerifiedZip(installedDir(context)) {
            context.contentResolver.openInputStream(uri) ?: throw IOException("无法打开选中的模型 ZIP。")
        }
    }

    private fun installVerifiedZip(target: File, openSource: () -> InputStream): File {
        return synchronized(installLock) {
            requireNewTarget(target)
            val stage = Files.createTempDirectory(target.toPath().parent, ".asr-m2-stage-").toFile()
            try {
                val bounded = ZipSource(openSource())
                ZipInputStream(bounded).use { zip ->
                    for (model in models) {
                        val entry = zip.nextEntry ?: throw IOException("模型 ZIP 缺少文件。")
                        if (entry.name != model.name || entry.isDirectory || entry.method != ZipEntry.STORED ||
                            entry.size != model.size || entry.compressedSize != model.size
                        ) throw IOException("模型 ZIP 文件名、顺序或格式不匹配。")

                        // 只用内置文件名创建普通文件，ZIP 成员名不参与路径生成。
                        FileOutputStream(File(stage, model.name)).use { output ->
                            if (!verifyModel(zip, model, output)) throw IOException("模型文件完整性校验失败。")
                            output.fd.sync()
                        }
                    }
                    if (zip.nextEntry != null) throw IOException("模型 ZIP 包含额外文件。")
                    bounded.verifyCompleteZip()
                }
                requireNewTarget(target)
                // 暂存目录和目标同处 filesDir；只允许原子发布，不回退为逐个文件复制。
                // 应用内仅本模块创建目标目录，所有导入在同一应用进程串行执行。
                Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE)
                target
            } catch (failure: SecurityException) {
                throw IOException("无法读取用户选中的模型 ZIP。", failure)
            } catch (failure: IllegalArgumentException) {
                // 部分 ZIP 实现把无法解码的文件名报告为 IllegalArgumentException。
                throw IOException("模型 ZIP 格式无效。", failure)
            } finally {
                stage.deleteRecursively()
            }
        }
    }

    private fun requireWorker() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "ModelPack I/O requires a worker thread" }
    }

    private fun requireNewTarget(target: File) {
        if (!Files.notExists(target.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("模型目录已存在或无法确认；为保护既有模型，未执行覆盖。")
        }
    }

    private fun sha256() = MessageDigest.getInstance("SHA-256")

    private fun matches(digest: MessageDigest, expected: String): Boolean =
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } == expected

    private fun verifyModel(source: InputStream, model: Model, output: OutputStream? = null): Boolean {
        val digest = sha256()
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = model.size
        while (remaining > 0) {
            val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count <= 0) return false
            digest.update(buffer, 0, count)
            output?.write(buffer, 0, count)
            remaining -= count
        }
        return source.read() == -1 && matches(digest, model.sha256)
    }

    /** 限流并计算原始 ZIP 哈希，覆盖 ZipInputStream 不解析的中央目录和结束记录。 */
    private class ZipSource(private val source: InputStream) : InputStream() {
        private val digest = sha256()
        private var remaining = ZIP_BYTES
        private val singleByte = ByteArray(1)

        override fun read(): Int = if (read(singleByte, 0, 1) == -1) -1 else singleByte[0].toInt() and 0xff

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) {
                if (source.read() != -1) throw IOException("模型 ZIP 大于规定大小。")
                return -1
            }
            val count = source.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (count == 0) throw IOException("读取模型 ZIP 时数据流停止推进。")
            if (count > 0) {
                digest.update(buffer, offset, count)
                remaining -= count
            }
            return count
        }

        override fun close() = source.close()

        fun verifyCompleteZip() {
            val buffer = ByteArray(BUFFER_SIZE)
            while (read(buffer) != -1) {
                // 已被 ZIP 解析器预读的数据已计入；这里只读取剩余的原始字节。
            }
            if (remaining != 0L || !matches(digest, ZIP_SHA256)) {
                throw IOException("模型 ZIP 完整性校验失败；请选择固定模型包，不要重新压缩。")
            }
        }
    }
}
