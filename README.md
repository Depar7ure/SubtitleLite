# SubtitleLite

**v0.1.0rc1 · 首个公开测试版**

无 Root 的 Android 跨应用播放音频字幕测试程序。程序捕获其他应用允许采集的播放音频，在本地做中英流式识别，可通过悬浮窗同时显示原文与本地/云端译文。

> **Built with PLaMo.** 本地翻译可选 Preferred Networks 的 PLaMo 3 Translate 0.8B；推理用 llama.cpp 在手机 CPU 上运行，不依赖 PC。

## 当前版本做了什么

- **Kotlin Android 外壳**：`MainActivity`、`CaptureService`、`SubtitleOverlay`，以及设置、模型管理、平台 HTTP/SSE I/O 与安全存储。
- **Rust 核心**（编译进 `libsubtitle_core.so`）：`StreamingAsr`、`Vad`（Silero）、`FinalAsr`（可选 SenseVoice 小模型精修）、`TranslationManager`（仅处理定稿、最新句覆盖旧句、过期结果丢弃、缓存与回退）及音频重采样/缓冲。C/C++ 文件只提供 JNI/FFI 桥接。
- **本地优先**：不填 API Key 时，识别和翻译都可离线运行；翻译模型未安装时仍显示原文并说明状态。可选 SenseVoice 精修默认关闭。
- **云端可切换**：翻译设置支持关闭、本地、云端三种方式；提供 OpenAI、Kimi、DeepSeek、自定义 1、自定义 2 五个可编辑预设。BaseURL、模型、API Key、超时、目标语言可改；Key 用 Android Keystore 的 AES-GCM 保存，不写入日志、不回填到界面；仅在明确同意后发送定稿文字，不上传音频。
- **悬浮字幕**：TYPE_APPLICATION_OVERLAY、触摸穿透、不抢焦点；可设位置、字号、不透明度及是否显示译文。
- **调试日志**：可导出 UTF-8 TXT；保留最近 1000 条运行元数据，不包含音频、字幕、URL 或密钥。只在调试构建提供最近 10 秒 WAV 快照按钮；不会自动保存音频。

## 下载与运行

首个 GitHub Release：[v0.1.0rc1](https://github.com/Depar7ure/SubtitleLite/releases/tag/v0.1.0rc1)。发布附件包括 APK、源码快照和校验和。

1. 安装 arm64 APK（Android 10+ / API 29+；目标 API 37；发布密钥签名；若已安装旧调试签名版本须先卸载）。
2. 模型权重不嵌入 APK，也不在本仓库或 GitHub Release 中再分发。按 [M2Models.md](M2Models.md)、[PLAMOModel.md](PLAMOModel.md)、[FinalModel.md](FinalModel.md) 从官方来源下载并用脚本核对大小与 SHA-256。
3. 在应用首页「导入识别模型 ZIP」导入中英流式识别模型包；打开「模型管理 · 离线翻译与句末精修」可导入 PLaMo `.gguf`（本地翻译）以及可选的 SenseVoice ZIP。
4. 点「开始字幕」，按系统提示同意投屏并在需要时授予「显示在其他应用上层」，然后切换到允许采集的播放器。每次开始都需系统投屏授权，通知栏可停止。停止按钮/状态都可见。

模型来源、固定版本和下载脚本：

```powershell
python .\_Scripts\Get-M2Models.py       # 流式识别模型 ZIP（含 Silero VAD）
python .\_Scripts\Get-MTPLaMo.py       # 可选本地翻译 GGUF（573 MB）
python .\_Scripts\Get-FinalModel.py    # 可选 SenseVoice 精修 ZIP
```

**公开再分发注意**：PLaMo 与 SenseVoice 具有各自的模型许可；本项目不在 GitHub 发布附件中托管权重，使用者从上游取得并自行遵守许可。详见 [PLAMOModel.md](PLAMOModel.md)、[FinalModel.md](FinalModel.md) 与 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 已验证的范围

在 OPPO PKC110（Android 17 / API 37）上用公开中英语音测试样本做了受控端到端冒烟：本地 PLaMo 给出英文译文，跨应用浮层同时显示原文与译文，可选 SenseVoice 对定稿做了二次精修，手动停止后 MediaProjection 会话释放，TXT 日志导出成功。

这不是完整性能验收：**尚未完成 30 分钟、100+ 标注样本的“词到首次屏幕显示”延迟测试，不能宣称达到 1500 ms p100**；云端接口尚未用真实密钥和服务实网验证；未逐一验证哔哩哔哩、其他本地播放器、DRM/主动禁止捕获内容和全部 OEM 权限策略。已验证版本 `v0.1.0rc1` 的标签保留了当时的完整测试说明、测试夹具与发布记录。

## 权限与隐私

- `RECORD_AUDIO`：播放音频捕获 API 所需；不采集麦克风。
- `MediaProjection` / `AudioPlaybackCapture`：只能读取已获用户授权且应用允许捕获的播放音频；受 DRM/应用策略保护的内容不会被绕过。
- `FOREGROUND_SERVICE_MEDIA_PROJECTION` 与通知：采集时显示持续通知。
- `SYSTEM_ALERT_WINDOW`：显示悬浮字幕，用户手动授权，可关闭。
- `INTERNET` / `ACCESS_LOCAL_NETWORK`：仅云翻译需经同意使用；也可连接用户明确允许的无密钥私有 IPv4 HTTP 局域网端点。

不会绕过 Root/DRM/应用屏蔽，不后台静默开启投屏，不默认保存音频；不收集遥测。

## 构建

Windows / PowerShell 7 环境参考如下。需要 JDK 21、Android SDK API 37、Build Tools 37.0.0、NDK r30、Rust 1.99.1、`aarch64-linux-android` 标准库及 Kotlin 2.3.21 编译器。脚本不会自动安装系统软件。

```powershell
python .\_Scripts\Get-M2Runtime.py
# 取 ggml-org/llama.cpp 提交 7b923e60af99239b876f33c192b736623ab573cf 的源码并解包至 work/llama.cpp
pwsh -File .\_Scripts\Build-LocalRuntime.ps1 -Ndk '<NDK r30>' -Source '<llama.cpp源码>'
pwsh -File .\_Scripts\Build-Test.ps1 -Sdk '<Android SDK>' -Jdk '<JDK 21>' -Ndk '<NDK r30>' `
    -KotlinLibDir '<Gradle 9.6.1>/lib' -LlamaSource '<llama.cpp源码>'
```

`Build-Test.ps1` 用 NDK clang/clang++ 和 Rust 静态库生成单一原生库，再用 Android Build Tools 生成、16 KiB 对齐并默认用发布密钥签名 APK。默认读取 `%USERPROFILE%\my-release-key.jks`（PKCS12，别名 `my-alias`）；口令来自当前 Windows 用户的 DPAPI 加密凭据 `%LOCALAPPDATA%\SubtitleLite\signing\release-keystore.credential`，可用 `_Scripts\Set-ReleaseSigningCredential.ps1` 首次保存或更换口令，也可临时设置 `SUBTITLELITE_RELEASE_KEYSTORE_PASSWORD`。密钥库、别名、类型和凭据文件可分别通过 `-ReleaseKeyStore`、`-ReleaseKeyAlias`、`-ReleaseKeyStoreType`、`-ReleaseKeyCredentialFile` 覆盖；`-DebugSigning` 仍保留原调试密钥行为。默认输出 `SubtitleLite-0.1.0rc1.apk`。默认版本参数 `-VersionName 0.1.0rc1 -VersionCode 6` 可按需覆盖。模型不会打进 APK。

## 目录

- `app/src/main/` — AndroidManifest、资源和 Kotlin 源码
- `native/` — JNI/FFI 胶合层
- `rust/src/` — Rust 采音、流式识别、可选精修、翻译调度
- `_Scripts/` — 固定版本依赖获取与构建脚本
- `LICENSES/` — 第三方软件许可与声明文本；模型具体许可见上述模型文档

**归档状态**：初步版本已验证。临时验证脚本、测试夹具、Rust 编译中间目录和本地工具链缓存已清理；完整测试与发布说明作为 `v0.1.0rc1` 标签及 GitHub Release 的归档保留，不再属于当前 `main` 的构建输入。2026-12-23 已将 Release 的 APK 改为发布密钥签名并重新上传 APK、校验值和说明；源码快照 ZIP 保持原始 `v0.1.0rc1` 标签内容不变，`main` 已加入默认发布签名配置。

**许可证**：项目自有代码按 [MIT + NO CLAUDE License（MITNC-1.0）](LICENSE) 发布，这是常被简称为 MIT-NC 的“非 Claude / No Claude”许可，除许可定义的 Anthropic/Claude 相关 Excluded Party 外，允许按 MIT 条款使用、复制、修改、合并、发布、分发、再许可及销售；下游须保留第 1 条 notice 并将第 2 条 NO CLAUDE EXCLUSION 继续传递。第 2 条是许可范围的排除与权利保留，不是 OSI/FSF 认可的开源许可。第三方库、模型保留各自许可，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。许可原文来源：[the-shop/mitnc](https://github.com/the-shop/mitnc)。
