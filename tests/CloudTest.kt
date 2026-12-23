package com.harness.subtitlelite

import java.io.IOException

/** 纯 JVM 测试。不访问网络，不调用 android.jar 中的 Keystore、SharedPreferences 或 JSON 桩方法。 */
fun main() {
    fun badAddress(value: String, allowHttp: Boolean = true) {
        check(runCatching { Endpoint.parse(value, allowHttp) }.exceptionOrNull() is SettingError)
    }
    val endpoint = Endpoint.parse("https://example.test:9443/v1/", false)
    check(endpoint.completionUrl == "https://example.test:9443/v1/chat/completions")
    check(Endpoint.parse(endpoint.completionUrl, false).completionUrl == endpoint.completionUrl)
    check(Endpoint.parse("https://example.test", false).completionUrl == "https://example.test/chat/completions")
    check(Endpoint.parse("https://model.local:9443/api", false).lan)
    listOf("10.0.1.7", "192.168.0.1", "172.16.0.1", "172.31.255.254").forEach {
        badAddress("http://$it:1234/v1", false)
        val lan = Endpoint.parse("http://$it:1234/v1", true)
        check(lan.lan && lan.cleartext)
        val profile = Profile(3, lan.base, "test", false, true)
        profile.validate(lan, "")
        check(runCatching { profile.validate(lan, "not-empty") }.exceptionOrNull() is SettingError)
    }
    listOf("http://example.test", "http://127.0.0.1", "http://169.254.1.1", "http://172.32.0.1",
        "http://172.15.255.255", "http://192.169.1.1", "http://192.168.1.1.example.test", "http://012.0.0.1",
        "http://10.1.1.1@public.test", "http://10.1.1.1:0", "http://10.1.1.1:65536", "http://10.0.0.256",
        "https://user:password@example.test", "https://example.test#fragment", "https://example.test?key=x",
        "https://example.test/v1\\@evil.test", "https://example.test/%2f", "https://example.test/../v1",
        "https://example.test/\r\nHost:example.test", "file:///etc", "not a url", "https://", ""
    ).forEach { badAddress(it) }

    val required = Profile(0, endpoint.base, "test", false, false)
    listOf("", " ", "bad\r\nheader", "a".repeat(2049)).forEach {
        check(runCatching { required.validate(endpoint, it) }.exceptionOrNull() is SettingError)
    }
    val protected = CloudService(endpoint, "private-model", "sample-value")
    val config = TranslationConfig(2, 1, protected)
    check(config.toString() == "TranslationConfig(mode=2, target=1)")
    check(!protected.toString().contains("sample-value"))
    val transport = CloudTransport(config)
    transport.cancel()
    check(runCatching { transport.translate("test", 1) {} }.exceptionOrNull() is IOException)
    for (mode in 0..1) {
        val blocked = CloudTransport(TranslationConfig(mode, 0))
        check(runCatching { blocked.translate("test", 1) {} }.exceptionOrNull() is IOException)
    }

    fun events(value: String): List<String> {
        val received = mutableListOf<String>()
        LimitedInput(value.byteInputStream()).bufferedReader().use { reader ->
            readEvents(reader) { received.add(it); it == "stop" }
        }
        return received
    }
    check(events(": keepalive\r\n\r\ndata: 你好\r\n\r\ndata:one\ndata: two\n\ndata: [DONE]\n\n") == listOf("你好", "one\ntwo"))
    check(events("data: stop\n\ndata: unexpected\n\n") == listOf("stop"))
    listOf("", "data: truncated\n\n", "data: " + "a".repeat(20_000) + "\n\ndata: stop\n\n",
        ("data: 12345678\n").repeat(2048) + "\n", (": comment\n").repeat(30_000) + "data: stop\n\n").forEach {
        check(runCatching { events(it) }.exceptionOrNull() is IOException)
    }
    println("CloudTest passed: endpoint and key policy, redaction, cancellation, off/local, SSE framing, truncation and size caps")
}
