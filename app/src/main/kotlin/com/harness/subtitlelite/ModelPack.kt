package com.harness.subtitlelite

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Looper
import java.io.File
import java.io.IOException

/**
 * M2 固定模型包：手动导入与模型中心下载共用 [ModelInstaller] 的严格成员校验、同盘暂存与原子发布。
 * 旧版根下直接存放模型；Alpha3 起统一为 `filesDir/models/asr-m2`，Rust 以该目录父目录定位另外两个模型。
 */
object ModelPack {
    val spec: ModelSpec get() = ModelCatalog.asr

    fun installedDir(context: Context): File = ModelStoragePolicy.dir(context.filesDir, ModelKind.ASR)

    /** 首页只做目录/文件名/大小结构检查（不读 200 MB）；空目录或缺少成员不当作已安装。 */
    fun hasModel(context: Context): Boolean = try {
        ModelInstalledPolicy.presence(installedDir(context), spec) == ModelPresence.READY
    } catch (_: SecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    /** 读磁盘并校验每个文件，约 200 MB；只在工作线程调用。初始化/迁移失败时不报告已安装。 */
    fun isInstalled(context: Context): Boolean {
        requireWorker()
        return try {
            ModelStoragePolicy.initialize(context.filesDir)
            ModelInstalledPolicy.verify(installedDir(context), spec)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    /** 同步导入并返回安装路径；调用方仅传系统文件选择器返回的 URI，并在工作线程调用。 */
    @Throws(IOException::class)
    fun importFromZip(context: Context, uri: Uri): File {
        requireWorker()
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            throw ModelPolicyException("请选择系统文件选择器中的模型 ZIP。")
        }
        ModelStoragePolicy.initialize(context.filesDir)
        val target = installedDir(context)
        return ModelInstaller.install(target, spec) {
            context.contentResolver.openInputStream(uri) ?: throw ModelPolicyException("无法打开选中的模型 ZIP。")
        }
    }

    private fun requireWorker() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "ModelPack I/O requires a worker thread" }
    }
}
