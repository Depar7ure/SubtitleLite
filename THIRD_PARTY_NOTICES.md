# Third-party notices

SubtitleLite 自有项目代码按根目录 `LICENSE` 的 **MIT + NO CLAUDE License（MITNC-1.0，常简称为 MIT-NC）** 发布：除许可定义的 Anthropic/Claude 相关 Excluded Party 外，适用 MIT 式使用、修改、分发和商业使用许可；具体排除与下游 notice/flow-down 条款以 `LICENSE` 原文为准，这不是 Non-Commercial 非商业限制。以下第三方组件与模型另按其各自许可；它们不因与本项目一同使用而改变许可。

| 组件 | 用途 | 许可 / 说明 |
| --- | --- | --- |
| Kotlin standard library 2.3.21 | Kotlin 运行时 | Apache License 2.0；JetBrains 版权声明见 `LICENSES/Kotlin-NOTICE.txt` 与 `LICENSES/Apache-2.0.txt`。 |
| Rust standard library 1.99.1 | 原生核心 | MIT OR Apache-2.0；见 `LICENSES/Rust-COPYRIGHT`、`LICENSES/Rust-LICENSE-MIT`、`LICENSES/Apache-2.0.txt`。 |
| Sherpa-ONNX 1.13.8 | 流式/离线 ONNX 推理 C API | Apache License 2.0；见 `LICENSES/Sherpa-ONNX-LICENSE.txt`。 |
| ONNX Runtime 1.28.2 | 模型推理后端 | MIT；随附声明与第三方公告见 `LICENSES/ONNX-Runtime-1.28.2-LICENSE.txt`、`LICENSES/ONNX-Runtime-1.28.2-ThirdPartyNotices.txt`。 |
| llama.cpp（提交 `7b92360` 所对应的 1.2.0-dev 源码） | PLaMo CPU 推理 | MIT；见 `LICENSES/llama.cpp-LICENSE.txt`。 |
| Android NDK r30 notices | 原生编译/运行时声明 | 见 `LICENSES/NDK-NOTICE.toolchain.txt`。 |
| Zipformer bilingual zh-en streaming model + Silero VAD | 流式识别/VAD；不随 APK 或 Git Release 再分发 | 见 `M2Models.md` 与 `LICENSES/Apache-2.0.txt`；部署时从上游获取。 |
| PLaMo 3 Translate 0.8B GGUF | 本地翻译；不随 APK 或 Git Release 再分发 | PLaMo Community License；见 `PLAMOModel.md`、`LICENSES/PLaMo-Community-License-en.txt`。**Built with PLaMo.** |
| SenseVoiceSmall int8 ONNX（可选） | 句末二次精修；不随 APK 或 Git Release 再分发 | 镜像标 Apache 2.0，上游模型卡指向 FunASR 模型许可 1.1；见 `FinalModel.md`。 |

APK 的 `assets/licenses/` 还包含构建时打包的对应许可文本。若你需要从上游复制或重新分发权重，请直接核对各模型当前许可及适用条件。
