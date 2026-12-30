# SubtitleLite

**给正在播放的声音加字幕。** 在 Android 手机上看视频、听课程时，SubtitleLite 能把其他应用允许采集的中英文语音转成文字，悬浮在播放器上方。听漏一句，可以展开回看，不必退出播放器。识别在手机上完成；装好翻译模型后，中英互译也可以离线运行。

**[下载 v1.1.0 正式版 APK](https://github.com/Depar7ure/SubtitleLite/releases/download/v1.1.0/SubtitleLite-1.1.0.apk)** · [更新说明与源码](https://github.com/Depar7ure/SubtitleLite/releases/tag/v1.1.0) · [SHA-256 校验](https://github.com/Depar7ure/SubtitleLite/releases/download/v1.1.0/SubtitleLite-1.1.0-checksums.txt)

Android 10 及以上 · 64 位 ARM（`arm64-v8a`）· 无需 Root · 无需电脑常驻

> **第一次用？** APK 包含推理引擎，不含模型。安装后先到「模型中心」下载 **M2 中英流式识别**，再选「仅原文」试播。这样只需下载约 **222.52 MiB**，不需要 API 密钥。

## 实时字幕与回看

| 实时字幕 | 回看本次会话 |
| :--- | :--- |
| <img src="image/overlay/word.png" alt="首词出现时只有一条窄字幕" width="240"><br><br><img src="image/overlay/compact.png" alt="两行英文与两行中文分组显示，每行各有半透明底色" width="420"> | <img src="image/overlay/expanded.png" alt="深色面板显示两组双语字幕，当前句高亮，上一句淡显" width="420"> |
| 只有原文时不留译文空行。译文到达后再增高，句末换行，长句尽量不拆英文单词。 | 点 `⇅` 展开，向前翻阅时新句不抢位置。点选旧句再收起，从那句开头横滑阅读；点 `↩` 回到实时。 |

截图来自 Android 17（API 37）模拟器上的同源悬浮窗组件，使用示例字幕。单行是默认 19 sp；双语图使用「字幕样式 → 套用轻透白字」，原文和译文均为 16 sp。

- **少挡画面。** 高度滑杆设置的是上限，不会把短句撑到半屏。常规模式用深底，在浅色画面上更容易读；「字幕样式」中可分别设原译字体、14–28 sp 字号和颜色。
- **随时切换。** 点 `⇄` 隐藏或显示译文，不会中断翻译。只想识别、不想运行翻译模型或发请求，请在开始前选「仅原文」。
- **方便移动。** 默认长按字幕条或展开标题拖动。也可选「悬浮按钮」，点 `◬` / `◯` 在固定和移动间切换。键面为 32×24 dp 圆角矩形，触摸范围为 48×48 dp。约 7 秒无新字幕时，底板淡出并让出触摸，`⇅` 仍可打开历史。

## 第一次使用

1. **安装应用和识别模型。** 打开「模型中心 · 下载或导入」，下载 M2，或选择下表中的原始 ZIP。模型下载只在点按后发起；校验通过才会安装。手动导入时不要解压或重新打包。
2. **选字幕模式。** 「仅原文」只做识别；「本地翻译」需要 PLaMo，缺少模型时仍显示原文；「云端翻译」需配置服务并确认授权。句末精修独立可选，下载后不会自动开启。
3. **开始字幕。** 如需跨应用显示，先开启「悬浮字幕」并允许显示在其他应用上层。点「开始字幕」，按系统提示授权录音、通知和本次投屏。跨应用采集时选择「整个屏幕」，切回播放器并保持亮屏。只在应用内看字幕可以不开悬浮窗。
4. **结束与导出。** 点首页或通知栏的「停止采集」。有定稿的会话可在「会话记录」查看、导出为 UTF-8 文本或删除。应用保留最近 5 份已完成会话，每份只含结束时缓存的最近 200 段。长节目可能缺少较早的内容。

| 你要做什么 | 需要的模型 | 单项下载量 | 手动获取与说明 |
| :--- | :--- | ---: | :--- |
| 实时中英文原文，所有模式必需 | M2：Zipformer int8 + Silero VAD | 190.81 MiB | [原始 ZIP](https://github.com/Depar7ure/SubtitleLite/releases/download/v1.0.0/SubtitleLite-M2-models.zip) · [校验与许可](M2Models.md) |
| 在手机上中英互译 | PLaMo 3 Translate 0.8B，Q4_K_M | 546.58 MiB | [ModelScope 原件](https://modelscope.cn/models/pfnet/plamo-3-translate-0.8b-GGUF) · [GGUF 文件名与校验](PLAMOModel.md) |
| 在停顿后再识别一遍整句，可选 | SenseVoiceSmall int8 | 228.45 MiB | [原始 ZIP](https://github.com/Depar7ure/SubtitleLite/releases/download/v1.0.0/SubtitleLite-SenseVoiceSmall-int8.zip) · [许可注意事项](FinalModel.md) |

**从旧版升级：** v1.1.0 的包名和发布证书未变，版本代码为 14。直接覆盖安装即可，不要先卸载。上表两份 ZIP 仍指向 v1.0.0，这是有意复用相同的模型，并非要安装旧版应用。升级后会尝试把旧模型移入应用私有的 `files/models/`，有冲突时不覆盖。建议保留模型原件并提前导出重要会话。

## 一句字幕是怎样生成的？

以听到 “Even with the curtains closed…” 为例。说话的人还没停顿，原文就可以逐步出现；译文根据后续内容改写。识别器判定一句结束后，才产生一条历史记录。**屏幕上的四行双语字幕，可能只对应一条记录。**

| 环节 | 实现 | 从哪里读代码 |
| :--- | :--- | :--- |
| 取得播放音频 | Kotlin 前台服务通过 `MediaProjection` 和 `AudioPlaybackCapture` 获取允许捕获的单声道 PCM。Rust 将 48 kHz 输入滤波降至 16 kHz；16 kHz 输入直接使用。 | [CaptureService](app/src/main/kotlin/com/harness/subtitlelite/CaptureService.kt) · [采样转换](rust/src/capture.rs) |
| 识别与断句 | Sherpa-ONNX 驱动流式 Zipformer。Silero VAD 判断语音活动，停顿策略影响何时收句；可选 SenseVoice 对整句做第二次识别。 | [流式识别](rust/src/streaming_asr.rs) · [句界策略](rust/src/boundary.rs) · [精修](rust/src/final_asr.rs) |
| 先预译，再定稿 | 有可用预译路径时，首个有效词或字即可触发调度。后续按前缀重译并替换旧草稿，不把逐词译文拼起来。定稿译文按段号与修订号更新，迟到的草稿不能盖回去。 | [预译调度](rust/src/draft_planner.rs) · [终译与回退](rust/src/postprocess.rs) · [字幕历史](app/src/main/kotlin/com/harness/subtitlelite/CaptionHistory.kt) |
| 排版与回看 | 首页和浮窗从同一帧快照选取原译文。实时条按实际字体宽度和 48 个半角格双重限行，中文约 24 字。用 `StaticLayout` 测量回退字体，按整行绘制。换行不触发额外翻译。 | [展示选择](app/src/main/kotlin/com/harness/subtitlelite/CaptionPresentation.kt) · [断行](app/src/main/kotlin/com/harness/subtitlelite/CaptionLineBreaker.kt) · [绘制](app/src/main/kotlin/com/harness/subtitlelite/CompactCaptionView.kt) |

## Lite 轻在哪里？

**能省下的主要是可选模型的下载和推理开销。** v1.1.0 的签名 APK 为 **31.71 MiB**（33,252,888 字节），比 [v1.0.0](https://github.com/Depar7ure/SubtitleLite/releases/tag/v1.0.0) 增加 **160 KiB**，约 0.50%。三个原生库合计占 APK 的 **96.1%**，其中最大的单项是 ONNX Runtime。只看原文、不启用精修，首次下载就能比完整离线配置少 **775.03 MiB**。

| 从零开始下载 | APK 加所需模型 | 运行时的区别 |
| :--- | ---: | :--- |
| 仅原文 | **222.52 MiB** | 不加载翻译模型，不发翻译请求 |
| 离线双语 | **769.10 MiB** | 不开启句末二次识别 |
| 离线双语 + 句末精修 | **997.55 MiB** | 三种模型都安装，额外使用 CPU 和内存 |

以上按发布文件字节数相加，1 MiB = 1,048,576 字节。**下载量不等于安装后占用，也不等于运行内存。** 手动导入还要为原件、应用私有副本及临时文件留空间。手机容易发热时，建议先关闭精修；仍吃紧时改用「仅原文」。

| 做法 | 具体限制与取舍 |
| :--- | :--- |
| 减少随包内容 | [构建脚本](_Scripts/Build-Test.ps1) 仅打包 `arm64-v8a`，Rust 按体积优化，链接时去掉未使用的节和符号。[llama.cpp 构建](_Scripts/Build-LocalRuntime.ps1) 关闭服务端、示例和命令行工具。代价是不提供 32 位和 x86 安装包。 |
| 控制端侧推理 | [本地翻译桥](native/plamo_bridge.cpp) 使用量化模型、CPU 双线程和 512 token 上下文。预译最多同时执行 1 个请求，长句按输入预算分块。设备忙时，可能跳过中间草稿。 |
| 限制积压 | [原生事件队列](rust/src/event_queue.rs) 最多 16 项，合并过时预览；[终译队列](rust/src/final_plan.rs) 最多等待 8 段，待精修音频按 4 MiB 预算管理。超预算时该段改用流式原文，队满会提示，不能保证每段都完成翻译。 |
| 避免重复工作 | [模型检查](app/src/main/kotlin/com/harness/subtitlelite/ModelPack.kt) 在首页只检查文件结构和大小，使用前再在工作线程完整校验。[浮窗](app/src/main/kotlin/com/harness/subtitlelite/SubtitleOverlay.kt) 复用未变化的字幕快照与布局，不为每个字或每行创建系统窗口。 |

这些是可从源码和发布包核对的限制。尚未在多款手机上完成相同音源、相同时长下的峰值内存、耗电、温升和端到端延迟对比，不能据此声称节电百分比或固定出字速度。

## 权限、隐私与常见问题

**为什么要求录音和投屏？** Android 通过这些权限开放播放音频捕获。应用只取允许采集的播放音频，不录麦克风或屏幕画面。正式包关闭调试 WAV 导出。前台通知提供停止入口，撤销投屏授权会结束采集。

**为什么某些视频没有字幕？** 先确认 M2 已安装，再选「仅原文」播放一段允许采集的本地视频。如果应用内有字幕但播放器上方看不到，检查悬浮权限和播放器限制；如果只有特定内容无字幕，可能是播放器或系统禁止捕获。更换翻译模型无法解决无音频输入的问题。

**什么时候会联网？** 下载模型、测试云端连接或使用已授权的云端翻译时会联网。本地识别和本地翻译装好模型后可离线使用。云端默认只发送定稿文字，不上传音频；另行开启「允许云端预译未定稿片段」后，临时文字也可能被重复发送。第三方服务可能留存文本或计费。仅隐藏译文不等于撤销授权。

**能识别日语、俄语或德语吗？** 当前流式语音识别只支持中文和英语。本地翻译限中英互译；云端文本翻译还支持俄、德、日分别与中、英互译，不支持三者之间直接互译。自动源语言只判断中英文。[语言能力表](app/src/main/kotlin/com/harness/subtitlelite/LanguageCapabilities.kt)

**哪些内容留在手机上？** 「会话记录」包含字幕正文和译文，保存在应用私有目录，导出前请留意隐私。「运行日志」只记录筛选后的诊断元数据，每份最多 1 MiB、最多 5 份。两者可以分别查看、导出和清除。[会话存储](app/src/main/kotlin/com/harness/subtitlelite/TranscriptStore.kt) · [日志策略](app/src/main/kotlin/com/harness/subtitlelite/RunLogStore.kt)

## 构建与验证

v1.1.0 已通过 Android API 37 全量 Kotlin 编译、**125 项 Kotlin 测试和 44 项 Rust 主机测试**。发布包已核对 v3 签名及 ZIP、ELF 的 16 KiB 对齐。同源悬浮组件在 API 37 模拟器、1080×2400、420 dpi 下，用 19 sp 显示首词时窗高为 64 px，即使把上限调至半屏也不变。[查看单行实测截图](image/overlay/word.png)。这些检查不代替真实音源和不同厂商设备的验收。

<details>
<summary>在 Windows 上运行测试和构建 APK</summary>

使用 PowerShell 7。准备 JDK 21、Kotlin 2.3.21 编译器、Android SDK 37、Build Tools 37.0.0、NDK r30、Rust 1.99.1 及 `aarch64-linux-android` 标准库。主机测试还需要 `x86_64-pc-windows-gnu` 和 MinGW GCC。构建脚本使用本机现有工具，不自动安装依赖。

原生依赖为 [Sherpa-ONNX 1.13.8 和 ONNX Runtime 1.28.2](_Scripts/Get-M2Runtime.py) 以及 [llama.cpp 固定提交](https://github.com/ggml-org/llama.cpp/tree/7b923e60af99239b876f33c192b736623ab573cf)。按 [构建脚本](_Scripts/Build-Test.ps1) 的参数准备依赖目录，包含 `android-ndk-r30/`、Rust Android sysroot、`sherpa/` 与 `mt-make/`。后者为 llama.cpp 的 ARM64 静态库输出。

```powershell
# 从仓库根目录执行。以下两个路径替换为本机实际目录。
$deps = '<deps-root>'
$llama = '<llama.cpp-source>'
pwsh -NoProfile -File .\_Scripts\Test-Offline.ps1
pwsh -NoProfile -File .\_Scripts\Build-Test.ps1 -DepsRoot $deps -LlamaSource $llama -DebugSigning
```

`-DebugSigning` 仅使用本机调试签名，不能覆盖安装官方签名版。`-DebugBuild` 才会开启调试行为。默认构建需要另行配置自己的发布签名，仓库不提供签名凭据或模型权重。测试代码见 [Kotlin 测试](tests/kotlin/) 和 [Rust 模块](rust/src/)。

</details>

## 许可与致谢

项目自有代码采用 [MIT + NO CLAUDE License（MITNC-1.0）](LICENSE)，包含特定排除和下游传递条款，并非 Non-Commercial 许可。第三方库和模型适用各自许可，详见 [第三方声明](THIRD_PARTY_NOTICES.md)。SenseVoice 模型的上游和镜像许可标注不一致，商用或再分发前请核实[适用条款](FinalModel.md)。

**Built with PLaMo.** 可选本地翻译使用 Preferred Networks 的 PLaMo 3 Translate 0.8B，适用 [PLaMo Community License](LICENSES/PLaMo-Community-License-en.txt)。
