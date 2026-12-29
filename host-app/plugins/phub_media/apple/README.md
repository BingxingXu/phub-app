# Apple 视频宿主

iOS 和 macOS 的 Runner 共用本目录的会话、时间轴与原生播放器。Flutter 通过 `profile.videos` 访问[宿主接口](../../../../docs/phub-media-wire.md)。

本地视频使用已完成下载的 ID 打开。普通播放不创建模型任务。陪看需要当前安装角色、有效模型目的地和至少一条可用轨道。用户已启用外部搜索时，陪看可按片名查询背景。

在线控制使用 `read.authorizedSourceId`。仅当当前账号最近激活的小程序窗口已有授权、可操作的原生播放器时，宿主才会返回句柄。`MediaSource.authorized` 保持当前播放位置、暂停状态、双流组合和静音设置。关闭控制会话后，原播放器仍由小程序掌管。窗口切换、换源、切换清晰度或撤权后，旧句柄失效，调用方需重新读取快照。下载仍需使用单独的 `candidate` 确认。在线会话拒绝角色与模型授权，不接受 URL，也不调用模型或发起下载。

## 构建

下列选项为 Xcode Build Settings，使用 Flutter 构建时可放入 `XCODE_XCCONFIG_FILE` 指定的配置文件中，并保留原有宿主配置。Rust 静态库需与目标平台和架构一致。

- 在线控制依赖已审核的媒体小程序。macOS 沿用 `PHUB_APPLE_DIRECT_PREVIEW=1`。iOS 先按 `ios/prepare-lynx.py` 校验 Lynx 4.3.0，再用 `PHUB_IOS_DIRECT_PREVIEW=1` 启用审核过的媒体预览。两个平台都必须提供已有的审核清单、匹配的模板和公共后缀列表。
- macOS 的备课与陪看使用 `PHUB_VIDEO_PREP = YES` 和 `PHUB_VIDEO_RIG_LIB`，后者为 rig-runtime 的 `libphub_rig_runtime.a` 绝对路径。iOS 由既有的 PHubRig.framework 提供相应符号。
- 启用 QuickJS 视频扩展时设置 `PHUB_SERVICE_RUNTIME = YES`，并将 `PHUB_VIDEO_HOOKS_LIB` 指向 service-runtime/video 的 `libphub_video_hooks.a`。
- 声音分析为可选功能。先在本目录运行 `bash prepare-sherpa.sh /绝对路径/尚不存在的输出目录`，再设置 `PHUB_SHERPA = YES` 和 `PHUB_SHERPA_ROOT = /绝对路径/尚不存在的输出目录`。脚本校验 Sherpa-ONNX 2.0.3 的 macOS arm64 静态包和 iOS arm64 设备 framework，源码树无需保存二进制文件。构建会复制许可文件。用户还需在宿主中安装视频声音模型。分析仅解码视频关联的音轨，不访问麦克风。

## 本地验证

在装有 Xcode、Python 3 和 ffmpeg 的 Apple Silicon Mac 上，进入本目录运行 `bash tests/check.sh`。测试使用临时目录生成空应用目录和短视频并隔离应用数据，无需账号、API 密钥、模拟器或真机。

完整测试需在运行脚本前导出以下环境变量。未设置对应变量时，脚本仅执行已提供依赖的测试。

- `PHUB_VIDEO_RIG_LIB` 和 `PHUB_VIDEO_HOOKS_LIB` 指向上述 macOS 静态库。
- `PHUB_SHERPA_ROOT` 指向已准备的 SDK，`PHUB_AUDIO_FIXTURE` 指向包含 `model.int8.onnx` 和 `class_labels_indices.csv` 的 Zipformer 声音分类模型目录，`PHUB_WAV_FIXTURE` 指向语音 WAV 样本。脚本验证实际解码、推理、三条声音曲线和原生事件保存。

原生在线播放器可通过 `host-app/flutter/native/apple/tests/check-player.sh` 验证。该脚本需设置 `JAVA_HOME` 并已生成原生资源清单。测试使用合成本地 MP4、M4A 和分片文件替代网络响应，验证 AVPlayer 控制、失效、双流同步和切换清晰度。
