package com.harness.subtitlelite

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 仅供工作线程读取；禁止把密钥带入自动生成的 toString、日志或 JNI。 */
@ConsistentCopyVisibility
data class TranslationConfig internal constructor(
    val mode: Int,
    val target: Int,
    internal val service: CloudService? = null,
    internal val timeoutSeconds: Int = 10,
    val allowCloudDraft: Boolean = false,
    val source: Int = 0
) {
    override fun toString() = "TranslationConfig(mode=$mode, target=$target)"
}

internal class CloudService(val endpoint: Endpoint, val model: String, val key: String)

internal class Endpoint private constructor(val base: String, val lan: Boolean, val cleartext: Boolean) {
    val completionUrl = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

    companion object {
        // 不接受用户信息、查询、转义字符、反斜杠和非规范端口；URI 和 HTTP 栈必须指向同一主机。
        fun parse(input: String, allowLanHttp: Boolean): Endpoint {
            val base = input.trim().trimEnd('/')
            val uri = runCatching { URI(base) }.getOrNull() ?: throw SettingError("请检查服务地址格式。")
            val host = uri.host ?: throw SettingError("请填写完整地址，例如 https://api.example.com/v1。")
            val authority = if (uri.port == -1) host else "$host:${uri.port}"
            if (base.length > 512 || uri.rawAuthority != authority || uri.port != -1 && uri.port !in 1..65535 ||
                uri.rawQuery != null || uri.rawFragment != null || uri.normalize() != uri ||
                uri.rawPath.orEmpty().split('/').any { it == "." || it == ".." } ||
                !uri.rawPath.matches(Regex("[a-zA-Z0-9_./~-]*")) || !host.matches(Regex("[a-zA-Z0-9.-]+"))) {
                throw SettingError("地址只填写协议、主机、可选端口和路径，不能附带密钥或参数。")
            }
            val ip = host.split('.').mapNotNull { it.toIntOrNull() }
            val privateIp = ip.size == 4 && ip.all { it in 0..255 } && ip.joinToString(".") == host &&
                (ip[0] == 10 || ip[0] == 172 && ip[1] in 16..31 || ip[0] == 192 && ip[1] == 168)
            val http = uri.scheme == "http"
            if (uri.scheme != "https" && !(http && allowLanHttp && privateIp)) {
                throw SettingError("请使用 HTTPS。只有手动允许后，才能以 HTTP 连接局域网私有 IPv4 地址。")
            }
            return Endpoint(base, privateIp || host.endsWith(".local", true), http)
        }
    }
}

internal class SettingError(message: String) : Exception(message)

internal class Profile(val index: Int, val base: String, val model: String, val hasKey: Boolean, val http: Boolean) {
    val custom get() = index >= 3

    fun validate(endpoint: Endpoint, key: String) {
        if (model.isBlank() || model.length > 160 || model.any { it.isISOControl() }) {
            throw SettingError("请填写服务支持的模型名称。")
        }
        if (key.isBlank() && !custom) throw SettingError("请输入此服务的 API Key。")
        if (key.length > 2048 || key.any { it !in '!'..'~' }) throw SettingError("请检查 API Key 格式。")
        if (endpoint.cleartext && key.isNotEmpty()) throw SettingError("HTTP 不加密，不能发送 API Key。请改用 HTTPS。")
    }
}

object TranslationSettings {
    internal val providers = listOf("OpenAI", "Kimi", "DeepSeek", "自定义 1", "自定义 2")
    internal val targets = LanguageSettings.targetLabels
    internal val sources = LanguageSettings.sourceLabels
    private val bases = listOf("https://api.openai.com/v1", "https://api.moonshot.cn/v1", "https://api.deepseek.com", "", "")
    private val models = listOf("gpt-4o-mini", "moonshot-v1-8k", "deepseek-v4-flash", "", "")
    private const val ALIAS = "subtitlelite.cloud.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun prefs(context: Context) = context.getSharedPreferences("translation_v1", Context.MODE_PRIVATE)

    internal fun selected(context: Context) = prefs(context).getInt("provider", 2).takeIf { it in providers.indices } ?: 2
    /** 原样返回持久化 int；未知码由 `LanguageSettings.validateSettings` 拒绝，不静默映射成中/英。 */
    internal fun target(context: Context) = prefs(context).getInt("target", 0)
    internal fun source(context: Context) = prefs(context).getInt("source", 0)
    internal fun timeout(context: Context) = prefs(context).getInt("timeout", 10).coerceIn(3, 20)
    internal fun mode(context: Context) = prefs(context).getInt("mode", 1).takeIf { it in 0..2 } ?: 1

    /**
     * 首页三选一入口只写实际会话使用的 mode。选择仅原文或本地会沿用既有撤销行为清除
     * 云端同意与独立预译同意；选择云端仅在原授权仍有效时直接生效，否则返回 false
     * 由设置页重新确认，绝不自动恢复已撤销的授权。运行中禁用由首页控制。
     */
    @Synchronized
    internal fun selectMode(context: Context, mode: Int): Boolean {
        if (mode !in 0..2) return false
        if (mode == 2) return load(context).mode == 2
        if (LanguageSettings.validateSettings(mode, source(context), target(context)) != null) return false
        return prefs(context).edit().putInt("mode", mode)
            .remove("consent").remove("draft_consent").commit()
    }

    internal const val EXTRA_PREFERRED_MODE = "preferred_mode"

    fun summary(context: Context): String {
        val mode = mode(context)
        if (mode == 0) return "关闭翻译 · 仅原文"
        val source = source(context)
        val target = target(context)
        val invalid = LanguageSettings.validateSettings(mode, source, target)
        if (invalid != null) return "语言设置无效 · 请在翻译设置中重新选择"
        val direction = LanguageSettings.describe(source, target)
        return if (mode == 2) "云端 · ${providers[selected(context)]} · $direction"
        else "本地翻译 · $direction"
    }

    internal fun profile(context: Context, index: Int): Profile {
        val p = prefs(context)
        return Profile(index, p.getString("base$index", null) ?: bases[index],
            p.getString("model$index", null) ?: models[index], p.contains("key$index"),
            p.getBoolean("http$index", false))
    }

    /** 授权仅对当前选定的预设和地址有效；切换到本地或关闭翻译同时撤销授权。 */
    @Synchronized
    fun load(context: Context): TranslationConfig {
        val mode = mode(context)
        val target = target(context)
        val source = source(context)
        if (mode != 2) {
            // 本地仅中英互译；不支持的设置 fail-closed 为关闭翻译，绝不把 RU/DE/JA 降级成中/英。
            if (LanguageSettings.validateSettings(mode, source, target) != null) {
                return TranslationConfig(0, target, source = source)
            }
            return TranslationConfig(mode, target, source = source)
        }
        if (LanguageSettings.validateSettings(mode, source, target) != null) {
            return TranslationConfig(0, target, source = source)
        }
        val profile = profile(context, selected(context))
        return try {
            check(prefs(context).getString("consent", null) == binding(profile))
            val timeout = timeout(context)
            resolve(context, profile, target, timeout, "", source).copy(
                allowCloudDraft = prefs(context).getString("draft_consent", null) ==
                    draftBinding(profile, source, target, timeout)
            )
        } catch (_: Exception) {
            // 密钥丢失、被替换或授权失效时绝不退为匿名云端调用；本地也仅在中英设置下可用。
            val fallback = if (LanguageSettings.validateSettings(1, source, target) == null) 1 else 0
            TranslationConfig(fallback, target, source = source)
        }
    }

    private fun binding(profile: Profile) = "v1:${profile.index}:${profile.base}"
    private fun draftBinding(profile: Profile, source: Int, target: Int, timeout: Int) =
        "draft-v2:${binding(profile)}:$source:$target:$timeout:${profile.model}"

    @Synchronized
    internal fun forgetKey(context: Context, index: Int) {
        val editor = prefs(context).edit().remove("key$index")
        // 删除使用中的密钥不能把服务静默改成匿名访问。
        if (mode(context) == 2 && selected(context) == index) {
            editor.putInt("mode", 1).remove("consent").remove("draft_consent")
        }
        if (!editor.commit()) throw SettingError("未能删除密钥，请检查剩余空间。")
    }

    /** 工作线程：仅在测试或已确认保存时解密，不向界面回填已保存的密钥。 */
    internal fun resolve(context: Context, profile: Profile, target: Int, timeout: Int, replacement: String,
        source: Int = 0): TranslationConfig {
        val endpoint = Endpoint.parse(profile.base, profile.custom && profile.http)
        val key = if (replacement.isNotEmpty() || !profile.hasKey) replacement else try {
            val encrypted = prefs(context).getString("key${profile.index}", null) ?: error("missing key")
            val bytes = Base64.decode(encrypted, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, deviceKey(false), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(binding(profile).toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
        } catch (_: Exception) {
            throw SettingError("无法读取已保存的密钥，请重新输入。")
        }
        profile.validate(endpoint, key)
        return TranslationConfig(2, target, CloudService(endpoint, profile.model, key), timeout, source = source)
    }

    @Synchronized
    internal fun save(context: Context, mode: Int, target: Int, timeout: Int, profile: Profile?, replacement: String,
        allowCloudDraft: Boolean = false, source: Int = 0) {
        LanguageSettings.validateSettings(mode, source, target)?.let { throw SettingError(it) }
        val editor = prefs(context).edit().putInt("mode", mode).putInt("target", target)
            .putInt("source", source).remove("consent").remove("draft_consent")
        if (mode == 2) {
            requireNotNull(profile)
            val cloud = requireNotNull(resolve(context, profile, target, timeout, replacement, source).service)
            val i = profile.index
            editor.putInt("provider", i).putInt("timeout", timeout).putString("base$i", profile.base)
                .putString("model$i", profile.model).putBoolean("http$i", cloud.endpoint.cleartext)
                .putString("consent", binding(profile))
            if (allowCloudDraft) editor.putString("draft_consent", draftBinding(profile, source, target, timeout))
            if (cloud.key.isEmpty()) editor.remove("key$i")
            else if (replacement.isNotEmpty()) {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, deviceKey(true))
                cipher.updateAAD(binding(profile).toByteArray())
                check(cipher.iv.size == 12)
                val bytes = cipher.iv + cipher.doFinal(cloud.key.toByteArray())
                editor.putString("key$i", Base64.encodeToString(bytes, Base64.NO_WRAP))
            }
        }
        if (!editor.commit()) throw SettingError("写入失败，请检查剩余空间并重新保存。")
    }

    private fun deviceKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }
}
