# SubtitleLite M2 离线模型包

核对日期：2026-12-23。此固定包用于 M2 中英流式识别和 Silero 语音活动检测。不含 SenseVoice、翻译模型或测试音频，权重不嵌入 APK。

## 生成、核验与安装

从项目根路径运行（Python 3.10+，仅标准库；工程工作目录须支持硬链接）：

```powershell
python .\_Scripts\Get-M2Models.py
python .\_Scripts\Get-M2Models.py --verify-only
```

脚本从已固定提交的官方 HTTPS 地址单独下载并验证文件；原件缓存于 `work/m2-models/weights/`。已存在的文件或 ZIP 不覆盖；缓存中已有五份合法权重时可用 `--offline` 完全离线重建。`--verify-only` 不下载、不写入。输出为 `work/m2-models/SubtitleLite-M2-models.zip`，**200,078,837 字节**，SHA-256：

```text
c31aa50088252d93430412fa403e7e66bdc1bc83fdad11f38ffb4b2fdb287d8a
```

将该 ZIP 原样复制到手机本地存储（例如「下载」），使用 Android 应用提供的系统文件选择器选取。不要解压再压缩，也不要给 ZIP 增添目录、许可证、文档或备注；安装器接受的是这一份固定字节布局。模型总净大小为 **200,078,315 字节**；手机应额外有独立 ZIP 之外至少约 200 MB 的应用私有存储剩余空间。

Android 安装器不会自行联网，也不会取任意文件路径。它对原始 ZIP 限长并校验 SHA-256，同时校验五个顶层普通文件的名称、次序、长度和 SHA-256。在同一应用进程，导入串行执行；数据先写入应用私有暂存目录，校验成功后通过同一文件系统原子移动至 `context.filesDir/asr-m2`。失败时尝试清理暂存；如果应用被强制终止或设备掉电，可能留下未提交的暂存目录，但其不会被当作已安装模型。已有目标（包括不完整的目录）一律拒绝覆盖；如果手机已有损坏的 M2 模型，先备份所需调试数据后，才可由用户通过 Android 设置清除应用数据，重新导入。

`ModelPack.isInstalled(Context)` 会重新核验五份已安装文件，而非只检查目录是否存在；它和 `ModelPack.importFromZip(Context, Uri)` 都只能在工作线程调用。

**验证状态：** 官方源下载与全部文件校验通过；本机缓存离线重建得到相同 ZIP 哈希；安装器通过 Android SDK 37 编译。桌面 JVM 验证了成功安装、拒绝覆盖、坏包不提交及暂存清理；Android 系统文件选择器和目标型号上的导入仍待真机验证。

## 固定模型清单

| ZIP 顶层文件 | 源文件 | 字节数 | SHA-256 |
| --- | --- | ---: | --- |
| `encoder.onnx` | `encoder-epoch-99-avg-1.int8.onnx` | 181,895,032 | `8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b` |
| `decoder.onnx` | `decoder-epoch-99-avg-1.int8.onnx` | 13,091,040 | `1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa` |
| `joiner.onnx` | `joiner-epoch-99-avg-1.int8.onnx` | 3,228,404 | `1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0` |
| `tokens.txt` | `tokens.txt` | 56,317 | `a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3` |
| `silero_vad.onnx` | `silero_vad.onnx` | 1,807,522 | `a35ebf52fd3ce5f1469b2a36158dba761bc47b973ea3382b3186ca15b1f5af28` |

## 来源、许可及署名

- **中英 Zipformer 与词表。** [ModelScope `pkufool` 模型卡](https://modelscope.cn/models/pkufool/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20)声明 Apache License 2.0；[仓库 API](https://modelscope.cn/api/v1/models/pkufool/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/repo/files?Revision=fe4123ca09cd7efaef00fe0ed88219211bc5b77e&Recursive=true)提供源文件字节数与 SHA-256，下载提交固定为 `fe4123ca09cd7efaef00fe0ed88219211bc5b77e`。[原始导出模型卡](https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20)注明 [TorchScript 上游](https://huggingface.co/pfluo/k2fsa-zipformer-chinese-english-mixed)与 [Icefall 训练实现](https://github.com/k2-fsa/icefall/tree/master/egs/librispeech/ASR/pruned_transducer_stateless7_streaming)。SubtitleLite 仅重命名三份 ONNX 文件，未修改模型及词表字节。分发时将[完整 Apache 2.0 许可文本](https://www.apache.org/licenses/LICENSE-2.0.txt)和必要的上游通知作为伴随文档，而不是加入固定模型 ZIP。
- **Silero VAD。** 文件来自 [Hugging Face `csukuangfj/vad`](https://huggingface.co/csukuangfj/vad/tree/fba88cd2e921609e7675c3aaf51e0b9b295da4bc)，固定提交为 `fba88cd2e921609e7675c3aaf51e0b9b295da4bc`；[Hugging Face LFS 元数据](https://huggingface.co/api/models/csukuangfj/vad/tree/fba88cd2e921609e7675c3aaf51e0b9b295da4bc)的大小及 SHA-256 与项目实施手册一致。不是仓库中并列的 `silero_vad_v5.onnx`。原项目为 [Silero VAD](https://github.com/snakers4/silero-vad)，依据[上游 MIT LICENSE](https://github.com/snakers4/silero-vad/blob/master/LICENSE)；模型字节未修改。分发固定 ZIP 时将下列许可作为伴随文档。

```text
MIT License

Copyright (c) 2020-present Silero Team

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
