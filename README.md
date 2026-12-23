# SubtitleLite

**v0.1.0rc2 · Android 流式字幕测试版（Pre-release）**

无 Root 的 Android 跨应用播放音频字幕测试程序。程序捕获其他应用允许采集的播放音频，在本地做中英流式识别，可通过悬浮窗同时显示原文与本地/云端译文。

> **Built with PLaMo.** 本地翻译可选 Preferred Networks 的 PLaMo 3 Translate 0.8B；推理用 llama.cpp 在手机 CPU 上运行，不依赖 PC。

当前公开测试版：[v0.1.0rc2](https://github.com/Depar7ure/SubtitleLite/releases/tag/v0.1.0rc2)。上一测试版 [v0.1.0rc1](https://github.com/Depar7ure/SubtitleLite/releases/tag/v0.1.0rc1) 的标签与附件保持原样。rc1 的真机结果仅属于 rc1，不代表 rc2 已通过完整真机功能验收。

## 本版做了什么

- **显示层原文规范**：`CaptionFormatter` 只对 `P/F/R` 的完整显示候选做英文大小写规范：句首和标点后的英文首字母大写、其余 ASCII 小写、独立 `i` 及 `i'm/i’ve/i'd/i’ll` 等缩写大写；保留中文、数字、标点、空白与撇号字形，不补标点，不读取地区设置。首页、悬浮条与回看列表都读同一份格式化结果；翻译输入、方向、缓存键和译文正文不改。
- **本次识别会话的双语历史**：`CaptionHistory` 按会话身份与 `seq` 保存最多 200 段，原文、译文、临时行各最多 2,000 个 UTF-16 单元且不拆代理对。临时 `P` 只更新实时行；`F` 才建段并保留同文不同序号；`R` 原地精修并清除失配译文；`T` 只是翻译中预览；`D(seq, provider, 正文)` 原子给出成功终态。缺失译文、失败和未完成不冒充成功。历史与快照只在内存，正文不写日志、通知、Intent、偏好或文件，停止/引擎结束时清空并拒绝迟到事件。
- **原生事件队列**：Rust `event_queue` 有界 16 项；队列压力时先合并或丢弃可替代的 `P`、流式 `T` 与进度状态，保护 `F/R/D`、失败终态与 `C/E`。关键事件本身溢出时淘汰最旧关键事件，并发出 `O` 报告累计丢弃数量及序号范围。`D` 覆盖同句未消费预览；缓存命中、云端、端侧与回退成功统一走 `D`。
- **可触摸悬浮层**：默认长按字幕条后可向任意方向拖动；也可在「字幕样式」选「悬浮按钮」，首次固定，由独立圆形移动键切换移动/固定。两种方式都有独立圆形放大键。主窗按内容测量宽度并限制在安全区，圆键各自独立小窗（视觉约 34 dp、触区 48×48 dp），窗外触摸交给下层，不设置全屏透明捕获窗。
- **回看、放大与静默**：收起态点按读下一段，右滑更早、左滑更新，越过最新回实时；展开为含标题与列表的主窗，总高 `round(2H/5)`（2400→960 px，1080→432 px），列表可纵向滚动，点段落锚定，新定稿只在非跟随态计数，不强制跳尾。回到实时不强制收起；阅读、展开、拖动中不自动过期。实时收起态临时行单独 7 秒，定稿与译文成对 7 秒；有历史时静默只留放大键，点击可打开最新历史。尺寸、位置、固定/移动与阅读状态只保留在本次会话内，不新增持久化。
- **既有能力保留**：Kotlin Android 外壳、Rust 流式识别与 VAD、可选 SenseVoice 句末精修、PLaMo 本地翻译、云端翻译及回退、48 项翻译缓存与最新句优先取消策略继续保留；未更换模型，未新增权限。
- **调试行为与签名分离**：默认构建是发布签名且非可调试行为（无 `--debug-mode`、`BuildConfig.DEBUG=false`、`SUBTITLE_DEBUG=0`）。仅显式 `-DebugBuild` 才开启可调试标记、运行日志/WAV 诊断入口和原生诊断宏；`-DebugSigning` 只控制是否使用调试密钥库，两者独立。

## 下载与运行

发布附件在 [v0.1.0rc2 Release](https://github.com/Depar7ure/SubtitleLite/releases/tag/v0.1.0rc2)：

- `SubtitleLite-0.1.0rc2.apk` — arm64-v8a / Android 10+（API 29+）/ target 37，`versionCode=7`、`versionName=0.1.0rc2`，发布密钥签名、非可调试构建；
- `SubtitleLite-0.1.0rc2-source.zip` — 与 `v0.1.0rc2` 标签对应的源码快照；
- `SubtitleLite-0.1.0rc2-checksums.txt` — APK 与源码快照的 SHA-256。

APK 的 SHA-256 为 `0144bc2e811196670f7ad8fc9c2d835d9718e830d0c8f6153b3a3b018ad1094c`（33,007,128 字节）。

模型权重不嵌入源码或 APK。已有模型说明见 [M2Models.md](M2Models.md)、[PLAMOModel.md](PLAMOModel.md)、[FinalModel.md](FinalModel.md)。固定 M2 流式识别模型包由 `_Scripts/Get-M2Models.py` 从官方固定提交生成；在应用首页「导入识别模型 ZIP」选择未解压、未重压缩的固定 ZIP。可选 PLaMo GGUF 与 SenseVoice ZIP 按模型文档从官方来源获取并在「模型管理」导入。

## 已验证的范围

- **rc2 已自动验证（离线）**：Kotlin 纯逻辑 32 项（原文格式 3、时间线与队列协议 6、容量/生命周期/隐私边界 5、手势 6、阅读状态 6、几何 6）和 Rust 主机测试 16 项（新增队列/协议 9 项 + 原采音/翻译回归 7 项）通过；全部 Android Kotlin 源码针对 API 37 `android.jar` 编译通过；含 Android 条件模块的 Rust 元数据编译通过；修改的 Rust 文件通过格式检查。
- **rc2 完整构建与安装准备已验证**：使用 NDK r30、Rust 1.99.1 Android 标准库、Sherpa/ONNX Runtime 1.28.2/1.13.8 与固定 llama.cpp `7b923e6` 静态库先构建未改动基线，再完成 rc2 原生库与 APK 构建。`aapt2` 核对版本/平台且无 `application-debuggable`；`zipalign -c -P 16 4` 通过，三个原生库 ELF LOAD 段为 `0x4000`；`apksigner` 验证 v3 签名且发布证书与 rc1 相同。已安装同哈希 rc2 到 OPPO PKC110（Android 17 / API 37）并用固定 M2 模型包完成应用内导入，冷启动后仍显示已找到识别模型。
- **rc2 未验证**：尚未实际授予录音/通知/投屏并启动识别会话；未完成真机触摸、悬浮窗、全屏播放器、API 29/31/37 视觉、端到端识别翻译、性能或内存回归。构建与自动测试不能替代这些验收项。
- **历史 rc1 结果**：曾在 OPPO PKC110 上做过受控中英样本端到端冒烟；未完成 30 分钟、100+ 标注样本的时延测量，不能宣称达到 1500 ms p100；云端未用真实密钥实网验证；未逐一验证全部播放器、OEM 权限和 DRM 场景。这些只说明 rc1。

## 权限与隐私

- `RECORD_AUDIO`：播放音频捕获 API 所需；不采集麦克风。
- `MediaProjection` / `AudioPlaybackCapture`：只能读取已获用户授权且应用允许捕获的播放音频；不绕过 DRM/应用策略，不采集画面。
- `FOREGROUND_SERVICE_MEDIA_PROJECTION` 与通知：采集时显示持续通知，可从通知或首页停止。
- `SYSTEM_ALERT_WINDOW`：显示可交互悬浮字幕与圆键，用户手动授权，可关闭。仅主窗/圆键的实际小窗区域接收触摸；不申请新的存储权限。
- `INTERNET` / `ACCESS_LOCAL_NETWORK`：仅云翻译需经同意使用；不因回看重新请求云端，也不新增遥测。

字幕历史只在当前识别会话内存中，停止、通知停止、任务移除、投影撤销或服务结束即清空；桌面偏好只保存样式选项，不保存字幕正文或历史。

## 构建

Windows / PowerShell 7 环境需要 JDK 21、Android SDK API 37、Build Tools 37.0.0、NDK r30、Rust 1.99.1、`aarch64-linux-android` 标准库、Kotlin 2.3.21 编译器及 Sherpa 1.13.8 / ONNX Runtime 1.28.2、固定 llama.cpp `7b923e6` 静态库。脚本不会自动安装系统软件或下载依赖。

可把缺失的 Android 依赖集中放到任意目录（以下称 `<deps-root>`），包含 `android-ndk-r30/`、解压后的 `rust-std-1.99.1-aarch64-linux-android/`、`sherpa/` 与 `mt-make/`。已有固定 llama.cpp 源码使用 `-LlamaSource` 指定，无需复制。

```powershell
$deps = '<deps-root>'
# 仅重新构建 llama.cpp 静态库时需要；已有静态库位于 $deps\mt-make
pwsh -File .\_Scripts\Build-LocalRuntime.ps1 -Ndk "$deps\android-ndk-r30" `
    -Source '<llama.cpp-source>' -Out "$deps\mt-make"
pwsh -File .\_Scripts\Build-Test.ps1 -DepsRoot $deps `
    -LlamaSource '<llama.cpp-source>'
```

`Build-Test.ps1` 默认 `VersionName=0.1.0rc2`、`VersionCode=7`，用发布密钥签名并做 16 KiB 对齐检查。`-DepsRoot` 可从参数或环境变量 `SUBTITLELITE_DEPS_ROOT` 提供，自动使用其中的 NDK、Rust sysroot、Sherpa 与 `mt-make`；旧 `-Ndk/-RustAndroidSysroot/-SherpaRoot/-LlamaSource/-LlamaBuildDir` 仍可分别覆盖。`-DebugBuild` 只开启调试行为（`--debug-mode`、`BuildConfig.DEBUG=true`、`SUBTITLE_DEBUG=1`、诊断/WAV 入口）；`-DebugSigning` 只改用调试密钥签名，二者可独立组合。默认读取 `%USERPROFILE%\my-release-key.jks`（PKCS12，别名 `my-alias`）和 `%LOCALAPPDATA%\SubtitleLite\signing\release-keystore.credential`；口令也可由环境变量 `SUBTITLELITE_RELEASE_KEYSTORE_PASSWORD` 提供，不写入仓库。签名密钥库、口令和凭据不属于源码或发布附件。

### 离线自动检查（不需要 NDK/模型/设备）

```powershell
pwsh -File .\_Scripts\Test-Offline.ps1
```

脚本只使用本机已有 JDK、Kotlin 编译器、Android API 37 平台包与 Rust 主机编译器：编译全部 Kotlin 应用源码、编译并运行纯逻辑测试、编译并运行 Rust 主机测试。默认用本机 MinGW 链接器编译 `x86_64-pc-windows-gnu` 测试目标；没有链接器时会明确失败，不会自动安装。Kotlin 测试报告与运行摘要写入 `work/offline-test/<时间>/`。

## 目录

- `app/src/main/` — AndroidManifest、资源和 Kotlin 源码；纯逻辑模块为 `CaptionFormatter.kt`、`CaptionEvents.kt`、`CaptionHistory.kt`、`OverlayReader.kt`、`OverlayGeometry.kt`、`OverlayGestures.kt`、`CaptionPresentation.kt`
- `native/` — JNI/FFI 薄桥接
- `rust/src/` — Rust 采音、流式识别、可选精修、翻译调度；新增 `event_queue.rs`
- `tests/kotlin/`、`tests/fixtures/` — 离线 Kotlin 表驱动测试与 Rust/Kotlin 共用线协议样本
- `_Scripts/` — 固定版本依赖获取、构建与离线测试脚本；`Build-LocalRuntime.ps1 -Out` 支持把静态库构建到独立依赖目录
- `LICENSES/` — 第三方软件许可与声明文本；模型具体许可见上述模型文档

**归档状态**：`v0.1.0rc1` 仍是原标签与公开 Release 的历史快照，其源码 ZIP、APK 与校验和未被改写。`v0.1.0rc2` 是新的 Pre-release 快照，包含本轮实现、测试与构建脚本；模型权重和签名凭据不在仓库或 Release 附件中。

**许可证**：项目自有代码按 [MIT + NO CLAUDE License（MITNC-1.0）](LICENSE) 发布，这是常被简称为 MIT-NC 的“非 Claude / No Claude”许可，除许可定义的 Anthropic/Claude 相关 Excluded Party 外，允许按 MIT 条款使用、复制、修改、合并、发布、分发、再许可及销售；下游须保留第 1 条 notice 并将第 2 条 NO CLAUDE EXCLUSION 继续传递。第 2 条是许可范围的排除与权利保留，不是 OSI/FSF 认可的开源许可。第三方库、模型保留各自许可，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。许可原文来源：[the-shop/mitnc](https://github.com/the-shop/mitnc)。
