# Third-party notices

SubtitleLite 自有项目代码按根目录 `LICENSE` 的 **MIT + NO CLAUDE License（MITNC-1.0，常简称为 MIT-NC）** 发布：除许可定义的 Anthropic/Claude 相关 Excluded Party 外，适用 MIT 式使用、修改、分发和商业使用许可；具体排除与下游 notice/flow-down 条款以 `LICENSE` 原文为准，这不是 Non-Commercial 非商业限制。以下第三方组件与模型另按其各自许可；它们不因与本项目一同使用而改变许可。

| 组件 | 用途 | 许可 / 说明 |
| --- | --- | --- |
| Kotlin standard library 2.3.21 | Kotlin 运行时 | Apache License 2.0；JetBrains 版权声明见 `LICENSES/Kotlin-NOTICE.txt` 与 `LICENSES/Apache-2.0.txt`。 |
| Rust standard library 1.99.1 | 原生核心 | MIT OR Apache-2.0；见 `LICENSES/Rust-COPYRIGHT`、`LICENSES/Rust-LICENSE-MIT`、`LICENSES/Apache-2.0.txt`。 |
| Sherpa-ONNX 1.13.8 | 流式/离线 ONNX 推理 C API | Apache License 2.0；见 `LICENSES/Sherpa-ONNX-LICENSE.txt`。 |
| ONNX Runtime 1.28.2 | 模型推理后端 | MIT；随附声明与第三方公告见 `LICENSES/ONNX-Runtime-1.28.2-LICENSE.txt`、`LICENSES/ONNX-Runtime-1.28.2-ThirdPartyNotices.txt`。 |
| llama.cpp（[固定提交 `7b923e6`](https://github.com/ggml-org/llama.cpp/commit/7b923e60af99239b876f33c192b736623ab573cf)） | PLaMo CPU 推理 | MIT；见 `LICENSES/llama.cpp-LICENSE.txt`。 |
| Android NDK r30 notices | 原生编译/运行时声明 | 见 `LICENSES/NDK-NOTICE.toolchain.txt`。 |
| Zipformer bilingual zh-en streaming model + Silero VAD | 流式识别/VAD；固定 `SubtitleLite-M2-models.zip` 作为 v1.0.0 Release 资产单独提供，不嵌入 APK 或 Git 仓库 | 见 `M2Models.md`、`LICENSES/Apache-2.0.txt` 与 Silero MIT 声明；ZIP 字节未改，上游署名与许可见模型声明附件。 |
| PLaMo 3 Translate 0.8B GGUF | 本地翻译；不随 APK、Git 仓库或 Release 再分发 | PLaMo Community License；见 `PLAMOModel.md`、`LICENSES/PLaMo-Community-License-en.txt`。**Built with PLaMo.** |
| SenseVoiceSmall int8 ONNX（可选） | 句末二次精修；固定 `SubtitleLite-SenseVoiceSmall-int8.zip` 作为 v1.0.0 Release 资产单独提供，不嵌入 APK 或 Git 仓库 | 镜像标 Apache 2.0，上游模型卡指向 FunASR 模型许可 1.1；见 `FinalModel.md` 与 Release 模型声明附件；公开分发前请核对权利方适用条款。 |

APK 的 `assets/licenses/` 还包含构建时打包的对应许可文本。若你需要从上游复制或重新分发权重，请直接核对各模型当前许可及适用条件。
