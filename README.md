# SubtitleLite

**v1.0.0 · 正式版第一版 · Android 流式字幕与翻译**

无 Root 的 Android 跨应用播放音频字幕程序。程序捕获其他应用允许采集的播放音频，在本地做中英流式识别，并通过悬浮窗显示原文、可修订预译和正式译文。默认本地翻译，也可在单独授权后使用云端翻译。

> **Built with PLaMo.** 本地翻译可选 Preferred Networks 的 PLaMo 3 Translate 0.8B；推理用 llama.cpp 在手机 CPU 上运行，不依赖 PC。

正式发布：[v1.0.0](https://github.com/Depar7ure/SubtitleLite/releases/tag/v1.0.0)。此前 [v0.1.0rc2](https://github.com/Depar7ure/SubtitleLite/releases/tag/v0.1.0rc2) 与 [v0.1.0rc1](https://github.com/Depar7ure/SubtitleLite/releases/tag/v0.1.0rc1) 保留为历史预发布版本；rc1/rc2 的真机结果只属于其各自版本。v1.0.0 是首个正式版，不再以 rc/测试标记发布。

## 下载

Release 页面同时提供：

- `SubtitleLite-1.0.0.apk` — arm64-v8a / Android 10+（API 29+）/ target 37，`versionCode=9`、`versionName=1.0.0`，发布密钥签名、非可调试构建。
- `SubtitleLite-M2-models.zip` — 固定 M2 中英流式识别 Zipformer + Silero VAD 模型包（200,078,837 字节），供应用首页“导入识别模型 ZIP”原样选择，**先安装此包**。详见 [M2Models.md](M2Models.md)。
- `SubtitleLite-SenseVoiceSmall-int8.zip` — 可选句末精修 SenseVoiceSmall int8（239,549,959 字节），在精修模型导入入口原样选择；不使用精修可保持关闭。其上游许可与下载/复现注意事项见 [FinalModel.md](FinalModel.md)。
- `SubtitleLite-1.0.0-source.zip` — 与 `v1.0.0` 标签对应的源码快照（不含模型权重、签名凭据、内部规划记录）。
- `SubtitleLite-1.0.0-checksums.txt` — 正式发布资产的 SHA-256 清单。
- 模型来源与许可公告见 Release 页面的模型声明附件及仓库中的 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

模型权重不嵌入 APK 或源码。固定模型 ZIP 必须原样复制到手机，不要解压重压或改动；应用安装器会验证固定哈希与清单。固定 ZIP 不额外包含许可证文件，模型来源、署名、完整许可和注意事项随 ZIP 外附件及仓库文档提供。SenseVoice 的镜像/上游许可标注不一致，详情与权利提示务必阅读 [FinalModel.md](FinalModel.md)。

## v1.0.0 功能

- **首词立即预译、随词重译整句前缀**：Rust `DraftPlanner` 在首个有效识别词/字出现时立即送预译（首选等待0 ms、最少1词/字）；后续每次新增可译词，在同一自然句32源token短窗内把从窗口起点的完整前缀交给翻译，结果原位替换上一版，不拼接逐词碎片。追加文字期间在途旧前缀仍可先显示，再由新前缀覆盖；改词进入已译前缀才从段首清空重译。950 ms保留为内容不足候选兜底，超过32 token才滚下一窗。
- **草稿与正式终译隔离**：`P`/`F` 带段号与修订，新增 `V` 累计预览、`Q` 云端草稿请求；草稿只进入 `CaptionLiveSnapshot.liveDraft`，不创建 200 条历史、不增加未读、不影响 48 项终译缓存。`F` 原位移交草稿到预览位，`R` 改文使失配译文失效，`D` 成功终译原子替换并清草稿，迟到 `V` 被拒绝。只有真实 `F` 建立历史，`D` 完成正式译文。
- **授权默认收紧**：云端定稿授权不自动允许临时原文预译。设置页「允许云端预译未定稿片段」默认关闭，需独立确认并绑定预设、基础地址、模型、目标和时限；切换、改配置或撤销后失效。旧授权下路由不启动草稿发送；无本地模型又没有新授权时只保留 rc2 兼容的定稿翻译，不承诺实时预译。
- **自适应悬浮窗**：无字输入保留近透明底板，目标宽 2085 px、高100 px、Alpha0.10；宽度受安全可用宽度限制（1264×2780 设备实测竖屏1264×100、横屏2085×100）。有字后按最新句原文/译文实际字体测量宽度增长，最大宽度内自动换行增高，Alpha提高为样式设置值（默认0.78）；竖屏主窗高≤695 px、横屏≤316 px。若换行超过高度上限，采用既有双行横向连续滚动保留全部文字。手动回看时锁定尺寸，回到实时后恢复自适应。展开历史列表仍为原2/5屏。
- **连续横向阅读**：收起态支持句内任意位置与跨句连续横滚，原文/译文按各自溢出量比例联动；有界非循环，惯性使用 `OverScroller` 按显示帧刷新，抬手按停；手动回看不被新 `P/V/R/D/F` 拉回，到末端后向更新方向继续滑并于抬手恢复实时。稳定段键让 `P→F`、修订、宽度变化保持段内锚点，满200段淘汰后定位剩余最旧段并提示。
- **保留 rc2 能力**：`CaptionFormatter` 仅对显示层做英文大小写规范；同会话双语历史最多200段、每段文本最多2000 UTF-16单元、停止即清空；事件队列优先级与溢出报告；默认长按拖动整个窗，固定/移动两态与独立圆键；展开列表、未读、7秒静默。应用不新增权限；字幕正文不写日志、通知、Intent、偏好或文件。
- **调试与签名分离**：默认构建为发布签名且非可调试（无`--debug-mode`、`BuildConfig.DEBUG=false`、`SUBTITLE_DEBUG=0`）。仅显式 `-DebugBuild` 开启调试标记/日志/WAV入口；`-DebugSigning` 只切换调试签名。

## 已验证范围（1.0.0 构建前最终源码）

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

`Build-Test.ps1` 默认 `VersionName=1.0.0`、`VersionCode=9`，默认发布密钥签名并做16KiB对齐检查。`-DebugBuild` 只开启可调试行为，`-DebugSigning` 只改用调试密钥，两者独立。默认签名凭据在仓库外，不进入源码/Release；签名密钥、口令与凭据不得公开。模型生成/核验脚本：

```powershell
python .\_Scripts\Get-M2Models.py --verify-only
python .\_Scripts\Get-FinalModel.py --verify-only
```

上述脚本仅用标准库，从固定提交/固定摘要校验；详细来源与许可见 `M2Models.md`、`FinalModel.md`、`PLAMOModel.md` 和 `LICENSES/`。

## 目录

- `app/src/main/` — AndroidManifest、资源与 Kotlin 源码；纯逻辑模块含 `CaptionFormatter/CaptionEvents/CaptionHistory/OverlayReader/OverlayGeometry/OverlayGestures/CompactViewport/AdaptiveOverlayPolicy`，视图含 `CompactCaptionView`。
- `rust/src/` — Rust采音、流式识别、可选精修、翻译调度、`event_queue.rs` 与 `draft_planner.rs`；`native/` — JNI/FFI桥。
- `tests/kotlin/`、`tests/fixtures/` — 离线表驱动测试与 Rust/Kotlin 共用线协议样本。
- `_Scripts/` — 版本固定的依赖/构建/模型校验脚本。
- `LICENSES/` — 第三方许可与声明；模型另见文档。

**许可证：** 项目自有代码按 [MIT + NO CLAUDE License（MITNC-1.0）](LICENSE) 发布：除许可定义的 Anthropic/Claude 相关 Excluded Party 外，适用 MIT 式使用、修改、分发和商业使用许可；具体排除与下游 notice/flow-down 条款以 LICENSE 原文为准，这不是 Non-Commercial 非商业限制。第三方库、模型分别保留各自许可，见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
