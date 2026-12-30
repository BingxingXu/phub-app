# HostVideo 单源授权播放

调用方已获得某条自有媒体的合法播放授权时，可使用 [HostVideo 接口](../../../../sdk/miniapp/README.md)。域名、来源和用户同意由各端原生网络层校验。小程序自行管理内容目录和授权流程。这个播放器不含站点协议、签名生成或许可证获取服务。

## 数据与边界

- `clear_key.hpp` 是四端共享的 C++17 适配器。每次播放单独创建 `ClearKeyMovie`。原生网络层交付已获授权的媒体数据，FFmpeg 不打开 URL、文件或外部轨道。先通过 MOV demuxer 检查各样本的加密类型与 KID，再用其 [decryption_keys 接口](https://ffmpeg.org/ffmpeg-formats.html#mov_002fmp4_002f3gp) 只为对应 KID 设置本次授权。在内存重封装，播放器仍用 Media3、AVPlayer 或 Media Foundation 解码。
- 一次仅接收单个 MP4，单个 KID，`cenc` 样本，视频为 AVC 或 HEVC，可带一条 AAC 音轨。能否解码取决于设备。轮换 KID、混合明文、外部引用、HLS、DASH、备用源和双流不在此版本内。KID 匹配本身不能验证密钥是否正确。错误密钥可能在播放器解码阶段才报错。
- 准备在后台进行。需要完整缓冲后才开始播放。密文和待播放缓冲区各最多 64 MiB，样本数不超过 250000。准备期间两块可同时存在，另有容器索引及播放器开销。64 KiB 分页，不写磁盘，不在会话间复用。播放器通过范围读取访问当前会话，退出后释放并清除自管内存。JS 字符串、系统解码和媒体库的内部副本没有强制清零保证。
- 不开放受保护播放源的备课、下载、导出和分析权限。撤权时中止准备并拒绝后续读取。Android 退到后台会关闭该会话，需重新提交授权。Windows 已发出的同步网络操作可能等到返回或超时，迟到的结果不会进入新的会话。
- 旧的 `mediaDecrypt` 能力无法代替 `clearKey`。新实现不广播旧能力。缺少 KID、未启用原生后端、权限不足时均不可降级至明文播放。

## 默认构建

Android arm64、macOS arm64、iOS 真机和 Windows x64 默认启用 ClearKey。首次构建通过 [prepare.sh](prepare.sh) 下载并校验 FFmpeg 8.1.1 源码，按目标平台缓存静态库和许可文本。构建使用 avformat、avcodec 和 avutil，禁用外部协议、网络和程序。Apple 和 Windows 默认构建另启用 MPEG-TS 和 ADTS 解复用、H.264 与 AAC 解析及 AAC 处理，用于在内存中重封装已授权的 HLS 直播和点播分片。标准 HLS AES-128 分片用 libavutil 和清单授权的密钥处理，独立于单文件 CENC 接口。更新旧的外置 SDK 时需按新配置重新构建。发布前仍需核对许可说明和可重链接材料。

Android 使用项目 NDK，也可通过 Gradle 的 phubMediaFfmpegRoot 指定 SDK。Apple 通过 PHUB_MEDIA_FFMPEG_ROOT 覆盖，iOS 与 macOS 须使用各自的库。Windows 使用 MSVC 与 MSYS2，也可指定 PHUB_FFMPEG_ROOT，见[构建说明](../../../flutter/windows/helpers/media/README.md)。需要离线准备时可执行 bash prepare.sh 目标平台 输出目录，平台取 android、macos、ios，Windows 使用 prepare-windows.cmd 输出目录。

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
