package com.harness.subtitlelite

import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** 进程级模型任务状态：Activity 旋转/重建后仍可读取当前进度、最后结果与失败重试入口。 */
internal object ModelTasks {
    enum class Phase { IDLE, RUNNING, SUCCESS, FAILED }

    data class Snapshot(
        val kind: ModelKind?,
        val phase: Phase,
        val bytes: Long,
        val total: Long,
        val message: String
    )

    private var current = Snapshot(null, Phase.IDLE, 0L, 0L, "")

    @Synchronized
    fun snapshot(): Snapshot = current

    @Synchronized
    fun begin(kind: ModelKind?) {
        current = Snapshot(kind, Phase.RUNNING, 0L, kind?.let { ModelCatalog.spec(it).bytes } ?: 0L, "")
    }

    @Synchronized
    fun progress(kind: ModelKind, bytes: Long) {
        if (current.phase != Phase.RUNNING || current.kind != kind) return
        current = current.copy(bytes = bytes.coerceIn(0L, current.total))
    }

    @Synchronized
    fun succeed(kind: ModelKind?, message: String) {
        current = current.copy(kind = kind, phase = Phase.SUCCESS, message = message)
    }

    @Synchronized
    fun fail(kind: ModelKind?, message: String) {
        current = current.copy(kind = kind, phase = Phase.FAILED, message = message)
    }
}

/** 模型中心的实际 HTTPS 下载胶水；仅在用户点击下载后的工作线程中调用。 */
internal object ModelDownloads {
    private val connections = DownloadConnectionFactory { url, connectTimeoutMs, readTimeoutMs ->
        openHttps(url, connectTimeoutMs, readTimeoutMs)
    }

    /** 调用方必须已持有 ExtraModels.busy 并在工作线程执行；失败抛 IOException/ModelPolicyException，由 UI 显示。 */
    @Throws(IOException::class)
    fun download(context: Context, kind: ModelKind): String {
        val spec = ModelCatalog.spec(kind)
        val root = context.applicationContext.filesDir
        // 先完成本地初始化/迁移；失败时直接抛出，不发起任何网络请求。
        ModelStoragePolicy.initialize(root)
        val target = ModelStoragePolicy.dir(root, kind)
        ModelInstaller.install(target, spec) {
            DownloadPolicy.open(spec, connections) { bytes -> ModelTasks.progress(kind, bytes) }
        }
        DebugLog.event("model.downloaded", "kind=${kind.name}")
        return when (kind) {
            ModelKind.ASR -> "中英流式识别模型已下载、校验并安装，可开始端侧识别。"
            ModelKind.PLAMO -> "PLaMo 端侧翻译模型已下载、校验并安装；翻译方式保持原选择。"
            ModelKind.SENSE_VOICE -> "SenseVoice 句末精修模型已下载、校验并安装；精修开关保持原选择。"
        }
    }

    private fun openHttps(url: URL, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadConnection {
        if (url.protocol != "https") throw ModelPolicyException("模型来源必须使用 HTTPS，已停止下载。")
        val connection = try {
            url.openConnection() as HttpsURLConnection
        } catch (failure: IOException) {
            throw ModelPolicyException("无法连接模型来源，请检查网络后重试。", failure)
        } catch (failure: RuntimeException) {
            throw ModelPolicyException("无法连接模型来源，请检查网络后重试。", failure)
        }
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", "SubtitleLite-Android model-download")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Accept", "application/zip, application/octet-stream, */*")
        } catch (failure: RuntimeException) {
            try { connection.disconnect() } catch (_: RuntimeException) {}
            throw ModelPolicyException("无法配置模型下载连接，请重试。", failure)
        }
        return object : DownloadConnection {
            override val responseCode: Int get() = connection.responseCode
            override fun header(name: String): String? = connection.getHeaderField(name)
            override val input: InputStream get() = connection.inputStream
            override fun disconnect() {
                try { connection.disconnect() } catch (_: RuntimeException) {}
            }
        }
    }
}
