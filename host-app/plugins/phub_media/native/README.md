# HostVideo 单源授权播放

调用方已获得某条自有媒体的合法播放授权时，可使用 [HostVideo 接口](../../../../sdk/miniapp/README.md)。域名、来源和用户同意由各端原生网络层校验。小程序自行管理内容目录和授权流程。这个播放器不含站点协议、签名生成或许可证获取服务。

## 数据与边界

- `clear_key.hpp` 是四端共享的 C++17 适配器。每次播放单独创建 `ClearKeyMovie`。原生网络层交付已获授权的媒体数据，FFmpeg 不打开 URL、文件或外部轨道。先通过 MOV demuxer 检查各样本的加密类型与 KID，再用其 [decryption_keys 接口](https://ffmpeg.org/ffmpeg-formats.html#mov_002fmp4_002f3gp) 只为对应 KID 设置本次授权。在内存重封装，播放器仍用 Media3、AVPlayer 或 Media Foundation 解码。
- 一次仅接收单个 MP4，单个 KID，`cenc` 样本，视频为 AVC 或 HEVC，可带一条 AAC 音轨。能否解码取决于设备。轮换 KID、混合明文、外部引用、HLS、DASH、备用源和双流不在此版本内。KID 匹配本身不能验证密钥是否正确。错误密钥可能在播放器解码阶段才报错。
- 准备在后台进行。需要完整缓冲后才开始播放。密文和待播放缓冲区各最多 64 MiB，样本数不超过 250000。准备期间两块可同时存在，另有容器索引及播放器开销。64 KiB 分页，不写磁盘，不在会话间复用。播放器通过范围读取访问当前会话，退出后释放并清除自管内存。JS 字符串、系统解码和媒体库的内部副本没有强制清零保证。
- 不开放受保护播放源的备课、下载、导出和分析权限。撤权时中止准备并拒绝后续读取。Android 退到后台会关闭该会话，需重新提交授权。Windows 已发出的同步网络操作可能等到返回或超时，迟到的结果不会进入新的会话。
- 旧的 `mediaDecrypt` 能力无法代替 `clearKey`。新实现不广播旧能力。缺少 KID、未启用原生后端、权限不足时均不可降级至明文播放。

## 可选构建

默认构建无需 FFmpeg。测试基线为 FFmpeg 8.1.1，使用已审核的源码及各平台独立输出目录。[build-mp4.sh](build-mp4.sh) 只生成静态 libavformat、libavcodec、libavutil，关掉程序、网络、外部协议、编解码器和依赖自动探测。发布前重新核验版本、许可、分发说明和可重链接材料。本地测试不更改正式渠道开关。

在本目录执行 `sh build-mp4.sh /path/to/ffmpeg /path/to/output macos`。Apple Silicon、iOS 设备、Linux 上的 Android NDK 构建目标分别为 `macos`、`ios`、`android`。Android 另设置 `ANDROID_NDK_HOME`。

| 平台 | 构建配置 |
| --- | --- |
| Android arm64 | Gradle 传 `-PphubMediaFfmpegRoot=<output>`，仅打包成功加载的 JNI 才声明能力 |
| macOS arm64 | 原生直连模板启用 `PHUB_APPLE_DIRECT_PREVIEW=1`，设置 `PHUB_MEDIA_CLEARKEY=1` 与 `PHUB_MEDIA_FFMPEG_ROOT=<output>` |
| iOS arm64 | 使用经审核的原生直连模板，将同名开关和对应 iOS 库路径传入 Xcode build settings |
| Windows x64 | 见 [Windows 构建说明](../../../flutter/windows/helpers/media/README.md)，CMake 启用 `PHUB_WINDOWS_MEDIA` 与 `PHUB_MEDIA_CLEARKEY`，提供 `PHUB_FFMPEG_ROOT`。MinGW 交叉链接另见 [cross-ffmpeg.sh](../../../flutter/windows/helpers/media/tests/cross-ffmpeg.sh) |

## 本地测试

```sh
d=$(mktemp -d)
sh tests/fixture.sh "$d"
c++ -std=c++17 -Wall -Wextra -fsanitize=address,undefined \
  -I"$PHUB_MEDIA_FFMPEG_ROOT/include" -L"$PHUB_MEDIA_FFMPEG_ROOT/lib" \
  tests/playback.cpp -lavformat -lavcodec -lavutil -o "$d/playback"
"$d/playback" "$d/licensed.mp4" "$d/plain.mp4"
```

样片由本地 FFmpeg 命令行程序用测试图和单频信号生成，测试数据使用固定公开值。覆盖中途取消、明文拒绝、KID 不符、首尾读取和超限。Android 真机验证时，在隔离测试构建额外指定 `-PvideoQualitySandbox -PphubMediaFixtureDir=<仅含测试样片的目录>`，运行 `ClearKeyDeviceTest`。测试媒体仅进入测试 APK。Apple 端使用 `native/apple/tests/check-authorized-movie.sh`，Windows 端用 `PHUB_MEDIA_CLEARKEY_FIXTURES` 配合 CTest。
