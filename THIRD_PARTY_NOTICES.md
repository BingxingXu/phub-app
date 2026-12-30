# 第三方内容

HostVideo 的授权播放后端以及 Apple 和 Windows 的 HLS 分片重封装及 AES-128 播放使用 [FFmpeg](https://ffmpeg.org/) 的 libavformat、libavcodec 和 libavutil。自有样片测试基线为 [FFmpeg 8.1.1 源码](https://ffmpeg.org/releases/ffmpeg-8.1.1.tar.xz)，SHA-256 为 `b6863adde98898f42602017462871b5f6333e65aec803fdd7a6308639c52edf3`。本地最小构建的配置报告为 LGPL 2.1 或更高版本，未开启 GPL 或 nonfree。见[构建脚本与说明](host-app/plugins/phub_media/native/README.md)。对外分发前需按实际构建核对许可通知、对应源码和重新链接材料。

LtVox 引擎、模型及词典见 host-app/flutter/android/app/src/main/cpp/ltvox/README.md 和 assets/licenses/ltvox。Gradle Wrapper 和构建时获取的 QuickJS、Lynx、Sherpa 等遵循各自上游许可。第三方标识、头像、游戏插图、音频、模型和示例包内依赖须逐项复核，不在原创代码许可范围内。

本仓库根目录许可仅适用于有权授权的原创代码。第三方软件、素材和商标保留各自条款。候选阶段不得据此认定全部内容已获公开再分发授权。

本地推理使用 [llama.cpp](https://github.com/ggml-org/llama.cpp/tree/d0a75b311e636c2aee571ba7ef0b555a60370523)，构建时将其 LICENSE 复制到 APK 的 assets/licenses/llama.cpp.txt。可选的 [MiniCPM5-1B](https://huggingface.co/openbmb/MiniCPM5-1B-GGUF) 文本模型、Qwen3.5 GGUF 模型和视觉投影由用户单独下载或导入，遵循各自的授权条款。

Android 动态角色功能使用 [Ayatsuri2D v0.6.6 的 Android arm64 SDK](https://github.com/Ayatsuri2D/ayatsuri_2d/releases/tag/v0.6.6)。构建脚本校验归档并将 SDK 提供的 LICENSE、LICENSE-MIT、THIRD-PARTY.md 复制到 APK 的 assets/licenses/ayatsuri。真机调试用 [Free Slime Model](https://rhapsperhaps.itch.io/free-slime-model) 的美术和绑定由 Rhaps 创作，模型须单独获取，不随代码或应用分发。

### PHub Companion
[PHub Qwen3.5-0.8B Companion GGUF](https://huggingface.co/BingXingXu/PHub-Qwen3.5-0.8B-Companion-GGUF) is a text-only fine-tune of Qwen3.5-0.8B (Apache-2.0). The optional download includes license information in the model repository.

## Tiny Mix 离线朗读

Android 使用 Tiny Voca Mix 的符号表与发音规则、Misaki 美式英语词典、pypinyin 词典、Flite CMU LTS、PCRE2 和 ONNX Runtime。代码及数据来源和转换说明见 [Tiny Mix](host-app/flutter/android/tinymix/README.md)，随包许可及上游声明见 [licenses/tinymix](host-app/flutter/android/app/src/main/assets/licenses/tinymix/)。播音员权重由用户从上游单独下载，使用条件以模型发布者为准。

## TinyASR 离线语音识别

[dkaraush/tinyasr](https://github.com/dkaraush/tinyasr/tree/39021c5372df3d311c9968583c60331e03ab097b) 的 Rust 代码、中文 zh 和英文 en-ru-uk 权重采用 [GPL-3.0-or-later](host-app/flutter/native/tinyasr/LICENSE)。上游训练数据说明及署名见 [README](host-app/flutter/native/tinyasr/README.md#license)。Silero VAD 来自 [Silero](https://github.com/snakers4/silero-vad)，使用 MIT 许可。

构建时需要支持 Rust 2024 的 rustc 及目标平台标准库，例如 Android arm64 使用 rustup target add aarch64-linux-android。Flutter 原生资产钩子使用本地源码构建动态库。两种语言共用 VAD，运行时只解压当前语言所需的文件。
