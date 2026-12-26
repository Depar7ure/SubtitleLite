# SubtitleLite

**v1.0.1rc1 · 公开测试候选 · Android 流式字幕与翻译**

无 Root 的 Android 跨应用播放音频字幕程序。程序捕获其他应用允许采集的播放音频，在本地做中英流式识别，并通过悬浮窗显示原文、可修订预译和正式译文。默认本地翻译，也可在单独授权后使用云端翻译。

> **Built with PLaMo.** 本地翻译可选 Preferred Networks 的 PLaMo 3 Translate 0.8B；推理用 llama.cpp 在手机 CPU 上运行，不依赖 PC。

最新公开测试版：[v1.0.1rc1](https://github.com/Depar7ure/SubtitleLite/releases/tag/v1.0.1rc1)（Pre-release）。稳定版：[v1.0.0](https://github.com/Depar7ure/SubtitleLite/releases/tag/v1.0.0)。更早的 [v0.1.0rc2](https://github.com/Depar7ure/SubtitleLite/releases/tag/v0.1.0rc2) 与 [v0.1.0rc1](https://github.com/Depar7ure/SubtitleLite/releases/tag/v0.1.0rc1) 保留为历史预发布版本；测试版的真机、模型与性能结论只属于各自版本。v1.0.1rc1 尚未在真机或模拟器安装验证，边界见下文。

## 下载

最新测试版 [v1.0.1rc1](https://github.com/Depar7ure/SubtitleLite/releases/tag/v1.0.1rc1) 的 Release 页面提供：

- `SubtitleLite-1.0.1rc1.apk` — arm64-v8a / Android 10+（API 29+）/ target 37，`versionCode=11`、`versionName=1.0.1rc1`，发布密钥签名、非可调试构建。
- `SubtitleLite-1.0.1rc1-source.zip` — 与 `v1.0.1rc1` 标签对应的源码快照（不含模型权重、签名凭据、内部规划记录）。
- `SubtitleLite-1.0.1rc1-checksums.txt` — 上述发布资产的 SHA-256 清单。

模型包未在 rc1 附件中重复上传，继续使用 [v1.0.0 Release](https://github.com/Depar7ure/SubtitleLite/releases/tag/v1.0.0) 的同名附件：

- `SubtitleLite-M2-models.zip` — 固定 M2 中英流式识别 Zipformer + Silero VAD 模型包（200,078,837 字节），供应用首页“导入识别模型 ZIP”原样选择，**先安装此包**。详见 [M2Models.md](M2Models.md)。
- `SubtitleLite-SenseVoiceSmall-int8.zip` — 可选句末精修 SenseVoiceSmall int8（239,549,959 字节），在精修模型导入入口原样选择；不使用精修可保持关闭。其上游许可与下载/复现注意事项见 [FinalModel.md](FinalModel.md)。
- `SubtitleLite-1.0.0-MODELS-AND-LICENSES.md` 与许可原文附件 — 模型来源、署名、完整许可和注意事项。

v1.0.1rc1 未更换识别/翻译模型或模型 ZIP，不需要重新下载模型。`v1.0.0` 的 APK、源码与校验文件仍可继续下载；正式版附件不被 rc1 覆盖。模型来源与许可公告还可见仓库中的 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

模型权重不嵌入 APK 或源码。固定模型 ZIP 必须原样复制到手机，不要解压重压或改动；应用安装器会验证固定哈希与清单。固定 ZIP 不额外包含许可证文件，模型来源、署名、完整许可和注意事项随 ZIP 外附件及仓库文档提供。SenseVoice 的镜像/上游许可标注不一致，详情与权利提示务必阅读 [FinalModel.md](FinalModel.md)。

## v1.0.0 功能

- **首词立即预译、随词重译整句前缀**：Rust `DraftPlanner` 在首个有效识别词/字出现时立即送预译（首选等待0 ms、最少1词/字）；后续每次新增可译词，在同一自然句32源token短窗内把从窗口起点的完整前缀交给翻译，结果原位替换上一版，不拼接逐词碎片。追加文字期间在途旧前缀仍可先显示，再由新前缀覆盖；改词进入已译前缀才从段首清空重译。950 ms保留为内容不足候选兜底，超过32 token才滚下一窗。
- **草稿与正式终译隔离**：`P`/`F` 带段号与修订，新增 `V` 累计预览、`Q` 云端草稿请求；草稿只进入 `CaptionLiveSnapshot.liveDraft`，不创建 200 条历史、不增加未读、不影响 48 项终译缓存。`F` 原位移交草稿到预览位，`R` 改文使失配译文失效，`D` 成功终译原子替换并清草稿，迟到 `V` 被拒绝。只有真实 `F` 建立历史，`D` 完成正式译文。
- **授权默认收紧**：云端定稿授权不自动允许临时原文预译。设置页「允许云端预译未定稿片段」默认关闭，需独立确认并绑定预设、基础地址、模型、目标和时限；切换、改配置或撤销后失效。旧授权下路由不启动草稿发送；无本地模型又没有新授权时只保留 rc2 兼容的定稿翻译，不承诺实时预译。
- **自适应悬浮窗**：无字输入保留近透明底板，目标宽 2085 px、高100 px、Alpha0.10；宽度受安全可用宽度限制（1264×2780 设备实测竖屏1264×100、横屏2085×100）。有字后按最新句原文/译文实际字体测量宽度增长，最大宽度内自动换行增高，Alpha提高为样式设置值（默认0.78）；竖屏主窗高≤695 px、横屏≤316 px。若换行超过高度上限，采用既有双行横向连续滚动保留全部文字。手动回看时锁定尺寸，回到实时后恢复自适应。展开历史列表仍为原2/5屏。
- **连续横向阅读**：收起态支持句内任意位置与跨句连续横滚，原文/译文按各自溢出量比例联动；有界非循环，惯性使用 `OverScroller` 按显示帧刷新，抬手按停；手动回看不被新 `P/V/R/D/F` 拉回，到末端后向更新方向继续滑并于抬手恢复实时。稳定段键让 `P→F`、修订、宽度变化保持段内锚点，满200段淘汰后定位剩余最旧段并提示。
- **保留 rc2 能力**：`CaptionFormatter` 仅对显示层做英文大小写规范；同会话双语历史最多200段、每段文本最多2000 UTF-16单元、停止即清空；事件队列优先级与溢出报告；默认长按拖动整个窗，固定/移动两态与独立圆键；展开列表、未读、7秒静默。应用不新增权限；字幕正文不写日志、通知、Intent、偏好或文件。
- **调试与签名分离**：默认构建为发布签名且非可调试（无`--debug-mode`、`BuildConfig.DEBUG=false`、`SUBTITLE_DEBUG=0`）。仅显式 `-DebugBuild` 开启调试标记/日志/WAV入口；`-DebugSigning` 只切换调试签名。

## v1.0.0 已验证范围（历史记录）

- Kotlin 纯逻辑 **45 项通过**：caption 19（格式、时间线、历史容量/生命周期、授权路由、草稿/首词整句前缀）；overlay 26（手势、阅读、几何、连续滚动、自适应尺寸/Alpha上限）。
- Rust 主机 **25 项通过**：原采音/翻译/事件队列回归及 `DraftPlanner` 9项（首词即时、增长前缀原位替换、在途前缀、回改、直接F、UTF-8、SSE累计、空结束包、取消/超限）。
- Android API37 全量Kotlin编译通过；Android Rust条件元数据、Clippy `-D warnings`、rustfmt通过；完整 APK 构建、aapt2版本/权限核对、发布证书v3签名、`zipalign -c -P 16 4`与ELF 16 KiB对齐通过。
- OPPO PKC110（Android17/API37，1264×2780，20sp）上通过 ADB 覆盖安装 rc3 候选版本证据：真实语音可触发首词立即预译/原句前缀重译（逻辑与设备可见前缀草稿）；自适应悬浮窗实测竖屏无字1264×100 Alpha0.10、有字830×217→1264×573 Alpha0.78、横屏无字2085×100 Alpha0.10、横屏有字1253×217 Alpha0.78；先前收起高度770×2584问题修复为真机770×185等。rc3 的设备测值来自 v1.0.0 同一功能源码的前一构建阶段。
- **未完成/不宣称**：没有完成纲要要求的 30 分钟、100+自然句 T1–T5/U1–U3逐句实机时延/质量/资源验收，没有逐帧证明逐句≤2s目标或≤3s硬上限。首词立即只表示调度无650ms/凑词额外等待，不代表模型毫秒级；本地PLaMo单在途慢时仍可能跳中间版本。部署在特定手机/云端网络可能存在能力差异。API29/31等更多设备、真实云端SSE/限流/断网/额度及长时间内存未全部实测。

## 构建（Windows / PowerShell 7）

需要 JDK21、Android SDK API37、Build Tools37.0.0、NDK r30、Rust1.99.1、`aarch64-linux-android`标准库、Kotlin2.3.21编译器及 Sherpa1.13.8 / ONNX Runtime1.28.2、固定 llama.cpp `7b923e6` 静态库。脚本不自动安装系统软件或下载依赖。

```powershell
$deps = '<deps-root>' # 包含 android-ndk-r30/、Rust sysroot、sherpa/、mt-make/
pwsh -File .\_Scripts\Build-Test.ps1 -DepsRoot $deps -LlamaSource '<llama.cpp-source>'
pwsh -File .\_Scripts\Test-Offline.ps1
```

`Build-Test.ps1` 默认 `VersionName=1.0.1rc1`、`VersionCode=11`，默认发布密钥签名并做16KiB对齐检查。`-DebugBuild` 只开启可调试行为，`-DebugSigning` 只改用调试密钥，两者独立。默认签名凭据在仓库外，不进入源码/Release；签名密钥、口令与凭据不得公开。模型生成/核验脚本：

```powershell
python .\_Scripts\Get-M2Models.py --verify-only
python .\_Scripts\Get-FinalModel.py --verify-only
```

上述脚本仅用标准库，从固定提交/固定摘要校验；详细来源与许可见 `M2Models.md`、`FinalModel.md`、`PLAMOModel.md` 和 `LICENSES/`。

## v1.0.1rc1 功能（公开测试候选）

v1.0.1rc1 是 v1.0.0 之后的公开测试候选，汇总 Alpha1 的稳定化修复与 Alpha2 的增量功能。它**未更换 ASR/翻译模型**：ASR 仍为中英流式识别，本地 PLaMo 仍只允许中英互译，外语翻译仅指云端文本翻译。

### 原文、预译与终译展示

- **纯原文入口**：首页提供仅原文 / 本地翻译 / 云端翻译三选一；纯原文模式只显示单行原文，不占译文空行、不启动翻译或预译。选择仍走既有授权确认流程，不自动恢复已撤销的云端授权。
- **首页与收起窗统一实时展示**：两者共用只读 `CaptionDisplaySelector`，当前临时原文只配当前草稿译文，上句终译单独标注；优先级为 `D > 当前正式流 T > 有效草稿 V > 等待`。同文 `T` 仍视为正式来源，迟到或旧 `V` 不回滚 `T/D`，`R` 改写后按 UTF-8 覆盖区间保留或清除失配预览，失败终态不被迟到 `D` 复活。
- **预译生命周期与终译排队**：预译段按识别流 ID/修订及过期水位管理，空端点/最终化后不复用旧 ID；本地失败、空输出、超时均释放名额并受控退避；请求级截止可取消真实云端草稿传输。正式终译改为有界 FIFO（等待容量 8 段）与唯一执行者，不再被新句覆盖或取消上一段；成功完整结果才写缓存并发布 `D`，队满、失败、超时有显式原因；精修 PCM 队列超预算段降级为流式原文终译而非截断音频。
- **长段与模板预算**：预译按完整词界在 32 源 token 短窗内累计前缀重译；本地终译按真实模板 token 计数、安全边界分块、单块步数/时间与父段总预算控制，结构化区分正常结束、步数耗尽、超时、输入超限、解码失败和取消；残文不作为完整译文或写入缓存。

### 可调悬浮字幕

- **原文/译文热切换**：运行时“显示译文（仅影响显示）”开关只改变会话展示，不暂停或取消翻译、不改授权/路由、不清除 T/V/D、不增加历史版本；切回可立即看到最新状态与译文。新会话默认显示沿用样式设置，旋转/重建由同一会话历史保持。
- **独立原文/译文样式**：字体文件（TTF/OTF）、14–28sp 字号与文字颜色分开设置；字体经系统文档选择器导入至应用私有目录并先校验后原子替换，失败保留旧字体。浮窗宽高上限可调 50–100%，默认 100% 为旧版推荐值，仍受安全区/自适应/回看锁定策略约束；旧版字号等偏好自动兼容。
- **Material You 与可选 Liquid Glass**：API 31+ 默认读取系统动态色资源（由系统根据壁纸生成色板），API 29/30 或品牌色模式回退内置浅/深色；各页面共用色板角色。可选 Liquid Glass 只是轻量半透明渐变、细描边与大圆角拟态，不做真实模糊，默认关闭；文字颜色按对比度校正。
- **保留并改进悬浮阅读**：保留自适应宽高、原文/译文双行连续横向滚动、句内/跨句回看、惯性/按停、静默放大入口；回看/展开/移动等控制块与主窗分离为独立窗口，使用统一圆角与共享透明度，避让安全区并支持窄屏换行降级。

### 分句策略、语言与用户记录

- **句界档位（默认行为不变）**：Rust `boundary.rs` 把 VAD 尾窗倒计时提取为可重放的 `BoundaryGate` 并定义档位。默认“保守”与 Alpha1 参数相同（Silero VAD 尾静音 0.50 s + 7,680 样本尾窗，名义约 0.98 s）；设置中可选“均衡”（0.34 s + 0.30 s，约 0.64 s）或“灵敏”（0.26 s + 0.24 s，约 0.50 s），只调整 Silero VAD 尾静音与尾窗，不改 ASR/翻译模型、不改识别器 endpoint、不按字符数拆句。档位只对下一次开始的会话生效。**实验档位尚未经过真实音频与盲测，默认未改动，不宣称断句准确率已提升。**
- **语言能力与路由**：Kotlin `LanguageCapabilities.kt` / Rust `translation.rs` 统一语言码与方向。本地仅 `{ZH,EN}` 双向；云端支持中英互译，以及 RU/DE/JA 各自与 ZH/EN 的双向共 14 个有序方向，不支持 RU/DE/JA 彼此互译。未知码、同语言、未登记方向、本地越界等在设置、加载、JNI、协议与云端传输各层拒绝或 fail-closed。自动源只区分中英文字符，俄/德/日作为源语言需显式选择；`C/Q` 线协议携带显式 `source+target`，云端系统提示与 Rust 缓存键包含完整方向，云预译授权升级到 `draft-v2` 并绑定源/目标（旧预译授权不自动沿用）。**ASR 仍只有中英模型，不识别俄/德/日语音频；真实云端服务与模型能力未验证。**
- **普通用户日志**：白名单脱敏的元数据经 `RunLogStore` 写入应用私有目录，单文件上限 1 MiB，当前 + 4 个归档共 5 个文件轮转；`LogsActivity` 可列表、查看、导出（系统创建文档）和确认清空。默认不记录字幕正文、音频、密钥、URL 或自由文本异常消息，与调试内存日志分离。
- **字幕会话 TXT**：`TranscriptStore` 只保存有字幕的成功会话，UTF-8 内容含会话时间/方式/方向、原文、译文或未完成/缺译/失败状态；采用临时文件 + `fd.sync` + 原子改名，最多保留最近 5 份完成记录，活动会话最多每秒检查点一次且不占五份名额；正常关闭先取快照再清历史，同 key 并发/重复关闭幂等，启动时把残留活动检查点标记“异常结束”恢复。日志与会话记录分别查看、导出、删除/清空。真实 Android 文件系统/强杀恢复未设备验证。
- **兼容与权限**：保留自适应悬浮窗、200 段会话双语历史、连续滚动与回看、受保护事件队列、首词预译与显示层英文大小写规范等既有能力；仍为 `com.harness.subtitlelite`、arm64-v8a、minSdk 29 / target 37，沿用 7 项权限，无新增权限，发布证书与 v1.0.0 相同。

## v1.0.1rc1 验证与限制

- **离线验证（2026-12-26）**：Android API37 全量 Kotlin 应用编译通过；Kotlin caption **24** + overlay **28** + compatibility probe **5** + alpha2-logic **19**（合计 **76**）全部通过；Rust 主机 **44** 项全部通过。
- **候选包核对**：`SubtitleLite-1.0.1rc1.apk` 为 33,187,352 字节；`aapt2` 包名/版本/权限核对通过；`apksigner` 验证通过、V3 签名、单一签名者，发布证书 SHA-256 与 v1.0.0 相同；`zipalign -c -P 16 -v 4` 通过；三个原生库的 ELF `LOAD` 对齐均为 `0x4000`。APK 的 SHA-256 为 `6de6f784cfeab7250f3e946f3952463922c06cc4be45b42847e0a7645b902483`；正式资产哈希以 Release 的 `SubtitleLite-1.0.1rc1-checksums.txt` 为准。
- **尚未验证（不计作通过）**：未在真机或模拟器安装/运行；未做悬浮窗渲染、字体选择器/字体渲染、动态色/玻璃视觉、旋转/重建、触摸或性能/功耗/内存验收；未运行真实 MP3/真实 M2/SenseVoice/PLaMo/ASR P/F 事件，未做分句准确率、过切率或“高度近似”盲测；未发送真实云端请求，未测 RU/DE/JA 真实云翻译、费用/限流/授权撤销或外语音频端到端；未做 Android 强杀恢复、存储耗尽/权限拒绝与真实壁纸取色验证。默认句界与 Alpha1 等价，实验档位效果待实测。

## 目录

- `app/src/main/` — AndroidManifest、资源与 Kotlin 源码；纯逻辑模块含 `CaptionFormatter/CaptionEvents/CaptionHistory/OverlayReader/OverlayGeometry/OverlayGestures/CompactViewport/AdaptiveOverlayPolicy`，视图含 `CompactCaptionView`。
- `rust/src/` — Rust采音、流式识别、可选精修、翻译调度、`event_queue.rs` 与 `draft_planner.rs`；`native/` — JNI/FFI桥。
- `tests/kotlin/`、`tests/fixtures/` — 离线表驱动测试与 Rust/Kotlin 共用线协议样本。
- `_Scripts/` — 版本固定的依赖/构建/模型校验脚本。
- `LICENSES/` — 第三方许可与声明；模型另见文档。

**许可证：** 项目自有代码按 [MIT + NO CLAUDE License（MITNC-1.0）](LICENSE) 发布：除许可定义的 Anthropic/Claude 相关 Excluded Party 外，适用 MIT 式使用、修改、分发和商业使用许可；具体排除与下游 notice/flow-down 条款以 LICENSE 原文为准，这不是 Non-Commercial 非商业限制。第三方库、模型分别保留各自许可，见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
