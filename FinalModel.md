# SubtitleLite 可选句末精修模型 · SenseVoiceSmall int8

核对日期：2026-12-23。供个人侧载、参考和学习。此包不含流式识别模型、VAD、翻译模型或测试音频，不嵌入 APK。**先安装流式识别包**。若不需要二次精修，可不导入此包并保持精修关闭；原文仍由流式模型生成。

## 导入与核验

将 `SubtitleLite-SenseVoiceSmall-int8.zip` 原样复制到手机，使用应用的精修模型导入入口选择 ZIP，再按需开启精修。外部文件名可以改变，包内文件不要解压重打、增删或调整顺序。除 ZIP 外，应用私有存储至少还需 239,549,735 字节及文件系统余量。精修会额外占用内存和 CPU，设备负载过高时建议关闭。

| 文件 | 字节 | SHA-256 |
| --- | ---: | --- |
| 独立 ZIP | 239,549,959 | `e6605169e11caf162b391bf14ef368b961bb11a1ea6d3a8d49224e8b344239e7` |
| `model.int8.onnx` | 239,233,841 | `c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51` |
| `tokens.txt` | 315,894 | `f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc` |

## 从源工程复现

在项目根目录使用 Python 3.10 以上版本，仅用标准库，工作目录须支持硬链接：

```powershell
python .\_Scripts\Get-FinalModel.py
python .\_Scripts\Get-FinalModel.py --verify-only
```

生成脚本只获取上表两项模型文件。缓存为 `work/final-model/weights/`，固定 ZIP 输出在 `work/final-model/`。已有 ZIP 时只校验，不覆盖；ZIP 不存在且两项缓存均在时可用 `--offline` 离线构建。`--verify-only` 不联网、不生成文件。ZIP 固定条目顺序、时间、权限，不压缩。伴随许可与说明独立提供，不加入 ZIP。

PC 已验证固定源文件长度与摘要、打包与复核、Android arm64 离线模块编译链接，以及模拟接口下的资源回收与失败回退。未以此证明手机实际导入、识别效果、峰值内存、延迟或稳定性。SenseVoice 整句推理耗时不等于屏幕首次出词延迟。

## 来源、署名与许可须知

- 原模型 **SenseVoiceSmall**：阿里巴巴集团 FunAudioLLM / SenseVoice 团队。Copyright (C) [2023-2028] [Alibaba Group]. All rights reserved. [原模型卡](https://huggingface.co/FunAudioLLM/SenseVoiceSmall)及[项目许可说明](https://github.com/FunAudioLLM/SenseVoice#license)将权重与代码许可分开。
- ONNX int8 转换与词表：**csukuangfj** 的 [sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/tree/2365baeacb507f821a0c8120fcee3d484dba7a07)。[转换仓库 LICENSE](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/blob/2365baeacb507f821a0c8120fcee3d484dba7a07/LICENSE)指向 FunASR 许可说明。模型摘要与导出仓库 LFS 摘要一致，词表与该版本原始字节摘要一致。
- 获取来源：[ModelScope 镜像 poloniumrock/SenseVoiceSmallOnnx](https://modelscope.cn/models/poloniumrock/SenseVoiceSmallOnnx)，[固定提交及文件清单](https://modelscope.cn/api/v1/models/poloniumrock/SenseVoiceSmallOnnx/repo/files?Revision=04863049b3ce33537d791bf0ef11cfa6e92cb6b0&Recursive=true)。SubtitleLite 仅另行打包，不修改模型、词表或文件名。
- **许可标注不一致**：[镜像](https://modelscope.cn/api/v1/models/poloniumrock/SenseVoiceSmallOnnx/repo?Revision=04863049b3ce33537d791bf0ef11cfa6e92cb6b0&FilePath=README.md)和 [ModelScope 原模型卡](https://modelscope.cn/models/iic/SenseVoiceSmall)标注 [Apache 2.0](https://www.apache.org/licenses/LICENSE-2.0.txt)，而上述原模型卡明确指向 [FunASR 模型开源协议 1.1（核对版本）](https://github.com/modelscope/FunASR/blob/58830eca4012644aac0c3218c3ccc7d98f003fda/MODEL_LICENSE)。不能据镜像将权重认定为仅受 Apache 2.0 约束，也不可用推理引擎的许可代替模型许可。
- FunASR 模型协议适用于权重及衍生品，要求注明作者、出处并保留模型名称；协议第 3 条说明仅供参考和学习，风险自负；第 4 至 6 条涉及社区行为、许可终止及自动修订。请阅读[当前协议全文](https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE)，保留本说明及相关许可。商用、上架或进一步公开分发前，请先向权利方确认适用条款与授权范围。
