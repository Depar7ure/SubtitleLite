# PLaMo 3 Translate 0.8B GGUF · 端侧翻译模型

核对日期：2026-12-23。模型不属于源代码，也未嵌入 APK 或本项目的 GitHub Release。

**Built with PLaMo.** SubtitleLite 的可选端侧翻译使用 Preferred Networks 的 **PLaMo 3 Translate 0.8B**。模型来源为 [ModelScope `pfnet/plamo-3-translate-0.8b-GGUF`](https://modelscope.cn/models/pfnet/plamo-3-translate-0.8b-GGUF)。本项目未修改权重，按上游页面建议优先取 `Q4_K_M` 作为速度/精度折中。

| 文件 | 字节数 | SHA-256 |
| --- | ---: | --- |
| `plamo-3-translate-0.8b-Q4_K_M.gguf` | 573,126,848 | `70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6` |

## 获取与导入

在「模型中心 · 下载或导入」点「下载 PLaMo 翻译模型」即可在手机上下载和校验。如需离线导入，可在电脑上取得同一份 GGUF，再复制到手机。下面的脚本可以下载或校验原件：

```powershell
python .\_Scripts\Get-MTPLaMo.py --verify-only '.\plamo-3-translate-0.8b-Q4_K_M.gguf'
# 如果还没有该文件：
python .\_Scripts\Get-MTPLaMo.py
```

默认下载目标是 `work/mt-models/plamo-3-translate-0.8b-Q4_K_M.gguf`。脚本按固定大小与 SHA-256 校验，不用覆盖已有文件。也可从[官方模型页](https://modelscope.cn/models/pfnet/plamo-3-translate-0.8b-GGUF)手工取得同一文件。

手动安装时打开「模型中心 · 下载或导入」→「手动导入翻译模型 GGUF」，选择上述 `.gguf` 原文件。安装不会自动改变翻译方式，请在开始字幕前选择「本地翻译」。应用使用 llama.cpp 的 CPU 推理（arm64-v8a，2 线程），支持中英互译；原文先显示，可修订预译随后更新，终译完成后替换预览。

## 许可

模型按 **PLaMo Community License Agreement** 提供；本项目随附[完整英文许可](LICENSES/PLaMo-Community-License-en.txt)，公开说明与界面文档按许可要求注明 **Built with PLaMo**。个人、学术及其他非商业用途可按协议免费使用；商业用途、对外提供或分发模型前，请自行阅读许可并履行登记、同一性标注、许可随附和限制等适用义务。该模型为翻译专用模型，不是通用聊天模型。
