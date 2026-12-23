# PLaMo 3 Translate 0.8B GGUF · 端侧翻译模型

核对日期：2026-12-23。模型不属于源代码，也未嵌入 APK 或本项目的 GitHub Release。

**Built with PLaMo.** SubtitleLite 的可选端侧翻译使用 Preferred Networks 的 **PLaMo 3 Translate 0.8B**。模型来源为 [ModelScope `pfnet/plamo-3-translate-0.8b-GGUF`](https://modelscope.cn/models/pfnet/plamo-3-translate-0.8b-GGUF)。本项目未修改权重，按上游页面建议优先取 `Q4_K_M` 作为速度/精度折中。

| 文件 | 字节数 | SHA-256 |
| --- | ---: | --- |
| `plamo-3-translate-0.8b-Q4_K_M.gguf` | 573,126,848 | `70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6` |

## 获取与导入

模型较大，建议在电脑上下载后再复制到手机，或直接在运行 LM Studio 的 PC 中选用同一个模型：

```powershell
python .\_Scripts\Get-MTPLaMo.py --verify-only 'D:\LLM\pfnet\plamo-3-translate-0.8b-GGUF\plamo-3-translate-0.8b-Q4_K_M.gguf'
# 如果还没有该文件：
python .\_Scripts\Get-MTPLaMo.py
```

默认下载目标是 `work/mt-models/plamo-3-translate-0.8b-Q4_K_M.gguf`。脚本按固定大小与 SHA-256 校验，不用覆盖已有文件。也可从[官方模型页](https://modelscope.cn/models/pfnet/plamo-3-translate-0.8b-GGUF)手工取得同一文件。

在手机应用内打开「模型管理 · 离线翻译与句末精修」→「导入翻译模型 GGUF」，选择上述 `.gguf` 原文件导入。应用使用 llama.cpp 的 CPU 推理（arm64-v8a，2 线程）；支持中英互译目标，先显示原文，定稿后再异步附加译文。

## 许可

模型按 **PLaMo Community License Agreement** 提供；本项目随附[完整英文许可](LICENSES/PLaMo-Community-License-en.txt)，公开说明与界面文档按许可要求注明 **Built with PLaMo**。个人、学术及其他非商业用途可按协议免费使用；商业用途、对外提供或分发模型前，请自行阅读许可并履行登记、同一性标注、许可随附和限制等适用义务。该模型为翻译专用模型，不是通用聊天模型。
