# Flutter 宿主本地语音

iOS、macOS 和 Windows 共用 speech.h。内置 LtVox 直接使用 Android 的引擎、模型和词典，按文件长度与 SHA-256 校验。新配置默认使用 LtVox，老配置保留系统声音。系统语音列表由 Apple 和 SAPI 枚举，未实现 Android 的独立网络语音入口。

## 可选依赖

默认构建无需安装额外语音 SDK。宿主只报告已链接引擎支持的模型。模型下载不含动态库。不要把 Android 的 AAR 或 .so 链接到其他平台。

- 可选语音包和视频声音分析共用构建开关，启用时需配置 [Sherpa-ONNX 2.0.3 C API](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.3/sherpa-onnx/c-api/c-api.h)。SDK 需包含声音分类、语音识别接口及匹配的 ONNX Runtime。
- Windows 设置 CMake 变量 PHUB_SHERPA_ROOT。该目录需有 include/sherpa-onnx/c-api/c-api.h、lib/sherpa-onnx-c-api.lib、bin/sherpa-onnx-c-api.dll 和 bin/onnxruntime.dll。使用将其他依赖静态链接到 C API 的版本。
- Apple 在对应 Runner target 保留继承设置，向 HEADER_SEARCH_PATHS 添加 SDK 的 include 目录，向 GCC_PREPROCESSOR_DEFINITIONS 添加 PHUB_SHERPA=1。为设备架构链接对应的静态 C API、ONNX Runtime 和依赖。工程已引用共享源文件、资源和模块映射。
- Tiny Mix 额外依赖 ONNX Runtime C++ API、Flite 预测表与 PCRE2 10.45。用 android/tinymix/prepare.py --portable 准备固定版本的头文件和表，跳过 Android AAR。使用与该 API 兼容的运行库。Windows 打开 PHUB_TINYMIX，SDK 的 include 提供 pcre2.h，lib 提供 onnxruntime.lib 和 pcre2-8-static.lib。Apple 添加 PHUB_TINYMIX=1 和 PCRE2_STATIC，包含 android/build/tinymix 及 PCRE2 头文件路径，链接 8 位 PCRE2 静态库。许可随资源分发。

- NeuTTS Mini 1 复用可选语音包管理。启用 Sherpa 后，Windows 设置 PHUB_NEUTTS_ROOT，准备 include/neutts.h、lib/neutts.lib、bin/neutts.dll、licenses 和 tts/neutts。Apple 另加 PHUB_NEUTTS=1，包含同一头文件、链接对应架构的运行库，复制 tts/neutts 和许可到应用资源。tts/neutts 应包含官方 lin.mtv 和 neutts-data 目录，版本和文件来源见 android/neutts/prepare.sh。运行库与模型受 NeuTTS Open License 1.1 约束，分发前须检查许可兼容性与商用限制。

## 本地视频声音分析

启用 Sherpa 时，C API 库还需包含 Audio Tagging 接口。视频详情页单独确认下载 [Zipformer 小模型和标签](https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-small-audio-tagging-2024-04-15/tree/main)。文件摘要来自 Android 的 VideoPrepAgent，下载和使用前均检查。Apple 与 Windows 分别通过 AVAssetReader 和 Media Foundation 解码单声道 16 kHz PCM。共享分析器采用两秒窗口、半秒步进，尾窗与文件末尾对齐，保存声音活跃度、人声事件和呢喃三条曲线。模型全机复用，曲线和原视频按宿主账号隔离。与内置亮度、外部扩展共用本地分析进度。原生层在视频旁保存逐帧事件，JSONL 每行最多 256 条，包含时间范围、中心位置、音量和七类分数。新事件先写到另一份文件，曲线文件中的 eventSlot 指向生效的 .events-0.jsonl 或 .events-1.jsonl。取消分析不会覆盖原有事件。仅删除分析或删除视频时清理两份文件。逐帧事件不通过 Flutter 传输。

## 恢复本地分析

每个已下载视频旁的 .analysis-partial 记录媒体文件标识、长度、修改时间、时长、是否分析声音，以及排序后的分析项摘要。每 16 个样本刷新一次。应用重启或停止任务后可以手动继续。声音分析会从头解码，按采样偏移复用七类事件分数，再用实际 PCM 计算音量。画面和扩展直接恢复已有数值与标签。遇到残缺记录或时间位置变化时，从第一个不匹配的位置重新计算。

变更模型、RGB 转换或采样语义时需更新 analysis_cache.inc 中的版本。完成全部分析、仅删除分析和删除视频都会清理进度。从头分析会清除上次未完成的进度，新的分析结果写入成功前保留上次的曲线。

## 可选视频备课

启用 BiliLite 后，Windows 的 PHUB_SHERPA_ROOT 配置同时启用备课。Apple 在 Runner 的 GCC_PREPROCESSOR_DEFINITIONS 中额外设置 PHUB_VIDEO_PREP=1，并把包含 video_page 的同架构 libphub_rig_runtime.a 链接到编译 speech.cpp 的目标。只给独立的 PHubRig 进程链接无法启用此能力。macOS 可通过环境变量 PHUB_VIDEO_PREP=YES 和 PHUB_VIDEO_RIG_LIB 指定静态库。备课识别不再依赖 Sherpa。

用户在视频详情页确认后，原生层按最长 90 秒的窗口解码音轨。宿主用应用私有临时目录交换 16 kHz PCM 和对白时间轴，默认使用内置 TinyASR 中文模型，可选英文。选择自定义 ASR 时，确认界面会显示接收音频的服务地址，按 10 秒分段发送。Rig 调用用户指定的兼容模型，先发送对白、镜头时间和前段摘要，再附加最多 18 张图片。模型须支持工具调用与图片输入。模型密钥、JPEG 和原始文件路径不交给 Flutter。切换账号、修改模型配置或应用失去前台时取消任务，已经发出的请求仍可能计费。只在全部片段成功后替换旧解说。

## 安装与账号

模型目录按包版本隔离，Tiny Mix 两个声音共享模型，NeuTTS Mini 1 从 [PHub 官网](https://phub.mydeepdesign.com/#neutts)下载语音合成与克隆权重和许可，原作者为 [Neuphonic](https://huggingface.co/neuphonic/neutts-mini-1)。下载使用宿主代理设置，保留部分文件，支持取消和断点续传。安装前和首次加载时检查固定大小和 SHA-256。原生侧将用户选择的本地 WAV 或 MP3 转换为单声道 24 kHz PCM16。只接受 16 MiB 以内、时长 1 至 15 秒的非静音样本。参考录音与逐字稿按账号保存在本机，Apple 排除备份，Windows 使用 DPAPI。删除当前音色后恢复该模式内置参考录音。

## 维护

Android 的 HostVoiceDownload.kt 是清单来源。在 Flutter 工程运行 python3 native/voice/manifest.py --check 比较 8 个文件的版本、路径、大小和摘要。审查 Android 变更后去掉 --check 生成 packs.inc。native/tests/check-ltvox.sh 是需编译的独立回归入口。额外模型还需分别在目标平台验证中断续传、损坏文件拒绝、试听停止、切换账号、样本删除和回放。本轮仅做源码检查。
