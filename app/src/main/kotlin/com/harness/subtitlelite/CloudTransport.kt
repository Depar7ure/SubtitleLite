package com.harness.subtitlelite

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 只执行一次平台 I/O，不选语言、不排队、不重试。Rust 传入已定稿文本及明确的目标语言。 */
class CloudTransport(private val config: TranslationConfig) {
    private companion object {
        // DNS 或系统网络栈可能不响应中断。即使如此也限制遗留线程数，不堆积新请求。
        val slots = Semaphore(2)
    }

    private class Call {
        @Volatile var connection: HttpURLConnection? = null
        val partial = AtomicReference<String?>(null)
        lateinit var task: FutureTask<String>

        fun stop() {
            if (task.cancel(true)) {
                val active = connection ?: return
                // disconnect 有可能等待系统网络锁；不能让停止采集的线程等待它。
                Thread({ runCatching { active.disconnect() } }, "subtitle-close").apply { isDaemon = true }.start()
            }
        }
    }

    @Volatile private var stopped = false
    private val current = AtomicReference<Call?>(null)

    fun cancel() {
        stopped = true
        current.get()?.stop()
    }

    /** 阻塞调用；在调用方线程上回调累积译文，便于 JNI 从同一线程更新。失败不透传服务端响应。 */
    internal fun translate(text: String, direction: TranslationDirection, onPartial: (String) -> Unit): String {
        val service = config.service
        if (stopped || config.mode != 2 || service == null ||
            !TranslationCapabilities.cloudSupports(direction) || text.isBlank() || text.length > 4096
        ) {
            throw IOException("云端翻译不可用。")
        }
        val call = Call()
        call.task = FutureTask { request(call, service, text, direction) }
        if (!current.compareAndSet(null, call)) throw IOException("翻译请求进行中。")
        try {
            if (stopped || !slots.tryAcquire()) throw IOException("翻译已停止或网络繁忙。")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.timeoutSeconds.toLong())
            Thread({ try { call.task.run() } finally { slots.release() } }, "subtitle-http").apply {
                isDaemon = true
                start()
            }
            while (!stopped) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw SocketTimeoutException("翻译超时。")
                val result = try {
                    call.task.get(minOf(remaining, 35_000_000L), TimeUnit.NANOSECONDS)
                } catch (_: java.util.concurrent.TimeoutException) {
                    null
                }
                if (stopped) break
                call.partial.getAndSet(null)?.let(onPartial)
                if (result != null) return result
            }
            throw IOException("翻译已停止。")
        } catch (failure: ExecutionException) {
            when (val cause = failure.cause) {
                is SettingError -> throw cause
                is SocketTimeoutException -> throw SocketTimeoutException("翻译超时。")
                else -> throw IOException("网络或服务响应异常。")
            }
        } catch (_: java.util.concurrent.CancellationException) {
            throw IOException("翻译已停止。")
        } finally {
            call.stop()
            current.compareAndSet(call, null)
        }
    }

    private fun request(
        call: Call,
        service: CloudService,
        text: String,
        direction: TranslationDirection
    ): String {
        val messages = JSONArray()
            .put(
                JSONObject().put("role", "system").put(
                    "content",
                    CloudPrompt.system(direction)
                )
            )
            .put(JSONObject().put("role", "user").put("content", text))
        val body = JSONObject().put("model", service.model).put("messages", messages).put("stream", true)
            .put("temperature", 0.2).put("max_tokens", 384)
        if (service.model == "deepseek-v4-flash" || service.model == "deepseek-v4-pro") {
            body.put("thinking", JSONObject().put("type", "disabled"))
        }
        val payload = body.toString().toByteArray()
        val url = URL(service.endpoint.completionUrl)
        val connection = (if (service.endpoint.cleartext) url.openConnection(Proxy.NO_PROXY)
            else url.openConnection()) as HttpURLConnection
        call.connection = connection
        try {
            if (call.task.isCancelled) throw IOException()
            connection.apply {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = minOf(config.timeoutSeconds * 1000, 4000)
                readTimeout = minOf(config.timeoutSeconds * 1000, 7000)
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(payload.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream, application/json")
                if (service.key.isNotEmpty()) {
                    check(!service.endpoint.cleartext && url.protocol == "https")
                    setRequestProperty("Authorization", "Bearer ${service.key}")
                }
            }
            connection.outputStream.use {
                if (call.task.isCancelled) throw IOException()
                it.write(payload)
            }
            val status = connection.responseCode
            if (status != 200) throw SettingError(when (status) {
                401, 403 -> "服务拒绝访问，请检查 API Key 和模型权限。"
                429 -> "服务限流或余额不足，请稍后再试。"
                in 300..399 -> "服务要求重定向，已拦截。请填写最终地址。"
                else -> "请求失败（HTTP $status），请检查地址和模型。"
            })
            return LimitedInput(connection.inputStream).bufferedReader().use { reader ->
                if (connection.contentType.orEmpty().startsWith("application/json", true)) {
                    val message = choice(JSONObject(reader.readText())).getJSONObject("message")
                    checkedText(message.get("content") as String)
                } else {
                    val output = StringBuilder()
                    readEvents(reader) { data ->
                        if (call.task.isCancelled) throw IOException()
                        val json = JSONObject(data)
                        if (json.has("error")) throw IOException()
                        if (json.getJSONArray("choices").length() == 0) return@readEvents false
                        val part = choice(json)
                        val token = part.optJSONObject("delta")?.opt("content") as? String
                        if (!token.isNullOrEmpty()) {
                            output.append(token)
                            if (output.length > 4096) throw IOException()
                            call.partial.set(output.toString())
                        }
                        part.optString("finish_reason") == "stop"
                    }
                    checkedText(output.toString())
                }
            }
        } finally {
            call.connection = null
            connection.disconnect()
        }
    }

    private fun checkedText(text: String): String {
        if (text.isBlank() || text.length > 4096) throw IOException()
        return text.trim()
    }

    private fun choice(json: JSONObject): JSONObject {
        val choice = json.getJSONArray("choices").getJSONObject(0)
        if (!choice.isNull("finish_reason") && choice.optString("finish_reason") != "stop") throw IOException()
        return choice
    }
}

/** 先限定解压后的字节数，再让 readLine 分配内存，拒绝超长行、无限心跳和截断的事件流。 */
internal class LimitedInput(input: InputStream) : FilterInputStream(input) {
    private var left = 256 * 1024
    override fun read(): Int {
        val value = super.read()
        if (value != -1 && --left < 0) throw IOException()
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val size = super.read(buffer, offset, minOf(left + 1, length))
        if (size > left) throw IOException()
        if (size > 0) left -= size
        return size
    }
}

internal fun readEvents(reader: BufferedReader, event: (String) -> Boolean) {
    val data = StringBuilder()
    while (true) {
        val line = reader.readLine() ?: throw IOException()
        if (line.length > 16_384) throw IOException()
        if (line.startsWith("data:")) {
            if (data.isNotEmpty()) data.append('\n')
            data.append(line.substring(5).removePrefix(" "))
            if (data.length > 16_384) throw IOException()
        } else if (line.isEmpty() && data.isNotEmpty()) {
            val value = data.toString()
            if (value.trim() == "[DONE]" || event(value)) return
            data.setLength(0)
        }
    }
}
