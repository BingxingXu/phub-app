# Android 视频下载、分析与陪看

面向用户的步骤见[下载视频、分析与 AI 陪看](../../../docs/video-analysis.md)。扩展开发见[时间轨道协议](../../../docs/video-timeline.md)。本文说明 Android 构建、授权、数据和验证边界。

## 两类入口

**小程序中的在线播放。** [HostVideoView](../../debug-verifier-overlay/HostVideoView.kt) 通过 `VideoLibrary.offer` 显示下载面板。用户选择可用的画质、是否记住来源授权和网络条件。新下载写入空分析计划。启用页面资料能力时，面板会提示可一并保存简介、热门评论、弹幕、字幕等信息。旧的在线 `prepare` 动作会提示用户下载后到「我的 → 下载与分析」选择 AI 备课。新分析统一从下载详情发起。

已有小程序陪伴能力仍由小程序注册状态及用户授权控制。当前集与本地视频匹配时，在线播放器可以尝试复用已保存的备课。使用在线陪伴功能时，还需核对当前页面、账号与角色授权。小程序不会因此得到任意本机文件、模型凭据或完整轨道。

使用自定义模型在线陪看时，打开角色菜单中的「本集使用云端陪看」。云端授权只对本次登录、当前分集、播放标识、角色及已确认的模型有效。相同 `playbackId` 的清晰度切换可以保留授权。没有稳定标识时，地址变化会使授权失效。切集、换角、停止、解除绑定或撤销小程序网络和存储授权后，需要重新开启。宿主会在发送前再次核对当前账号和自定义模型配置。

**下载视频。** 在「我的 → 下载与分析」打开已下载视频，选择内置或导入的分析扩展，或直接点「离线播放」。Flutter 通过 [phub_media](../../plugins/phub_media/README.md) 和 [Android 视频桥接](../../plugins/phub_media/android/src/main/kotlin/com/mydeepdesign/phub/FlutterSettingsVideo.kt) 调用当前账号的 `profile.videos`。可用动作和字段见[宿主接口](../../../docs/phub-media-wire.md)。下载任务、分析任务与播放器会话各自管理。普通播放不会调用陪看模型。

## 构建能力

- 按 [Android README](README.md) 准备宿主依赖和 Flutter 本地包。需要 Rig 的构建请在 `host-app/native/rig-runtime` 运行 `bash android.sh`，核对目标 ABI 及 `phubRigRoot`。代码以 `BuildConfig.PHUB_RIG` 和 Android API 28 及以上判断备课能力，仍需可用的模型和语音识别组件。
- 「设备 → 服务」中的 `phub.video` 是宿主内置服务，当前服务版本为 1.0.0。下载页 `mediaVersion=2` 和导入扩展的 `apiVersion=2` 分别表示桥接和脚本协议，不能互相推断。
- Android API 27 起可使用内置亮度采样。导入 JS 扩展需要 API 29 及以上。每个账号最多安装 32 个导入项。可直接导入[暗场提示 v2](app/src/main/assets/video-hooks/dark-scene.js) 验证事件轨道。内置亮度按随包脚本摘要选择原生路径，其他获准读画面的脚本仍会得到缩略图。
- 本机声音分析按需获取并校验约 27 MB 的分类模型和标签表。缓存状态通过 `audioCached` 展示。该模型与语音转文字所选的 ASR 相互独立。

## 下载和存储

[VideoLibrary](../../debug-verifier-overlay/VideoLibrary.kt) 按账号隔离本地记录。媒体、备课和轨道位于应用私有 `noBackupFilesDir/video-library` 下，导入脚本另存于当前账号的 `video-plugins` 子目录。来源 URL 的签名变化可能生成新任务。不要把实际媒体 URL、Cookie、鉴权头和令牌写入示例或测试报告。

Android 可通过 JobScheduler 调度下载。非计费网络由系统判断，可能包括以太网。局域网或非默认端口的后台下载需要当前账号和小程序记住相应协议、主机与端口的授权。只允许本次访问时，下载面板会要求另行确认。HTTP 未加密，仅应在可信局域网使用。撤销授权后须重新授权才能继续。

[下载器](../../debug-verifier-overlay/VideoDownload.kt) 支持符合授权与存储条件的 MP4、未加密 HLS 点播及受支持的 HLS AES-128 identity 点播。MP4 续传依赖强 ETag 和范围请求。HLS 会保留已完成的分片并在本机合并，需要额外存储空间。直播、DRM、SAMPLE-AES、缺片、不受支持的播放列表、禁止存储或超出授权范围的请求可能失败。编解码能力还取决于设备。

## 分析和授权

在「我的 → 对话模型」选择支持图片和工具调用的 PHub 云端模型，或在「我的 → 自定义 API」配置兼容 Chat Completions 的 HTTPS 模型。在「我的 → 语音识别模型」核对使用本机 TinyASR 或自定义语音服务。启动 AI 备课前，核对确认框里的模型、语音服务和费用。角色在播放时选择，下载视频的备课不会绑定特定角色。

1. `analyze` 传入视频 ID、选择的生产者和是否从头执行。仅包含 AI 备课的计划需传入已确认的模型目的地与私有 ASR 工作目录。原生侧重新校验，任务由 [DownloadPrep](../../debug-verifier-overlay/DownloadPrep.kt) 按阶段执行。请保持应用在前台，返回下载列表可继续查看进度。
2. [VideoPrepAgent](../../debug-verifier-overlay/VideoPrepAgent.kt) 最多读取 60 万个视频采样时间戳，将视频分为每段最多 90 秒的窗口。`HostServiceBroker` 只为当前窗口创建 [VideoService](app/src/main/java/com/mydeepdesign/phub/VideoService.java)。`video_transcribe` 提供对白、空白和切镜信息。音轨按 16 kHz 单声道、16 位 PCM 交换。本机 TinyASR 直接读私有文件，自定义 ASR 将非静音音频分成每次最多 10 秒的请求发送至所选服务。
3. 模型可通过 `video_inspect` 提出取帧时间。宿主最多保留 12 个候选时间，补充切镜等上下文后总计最多 12 张图。每段最多两轮模型请求，输入可能包含对白、关键帧、上一段摘要和已取得的视频资料。宿主根据实际帧锚点整理结果。整片备课完成后保存 `prep.json`，再执行选定的本机分析。
4. 分析列表只显示简要状态。详情按需查询轨道和分段预览，可按生产者重算或删除。取消会阻止后续阶段，已成功发布的结果可能仍然存在。请检查失败提示，恢复依赖后重试。不要假设所有阶段能从上次位置恢复，也不能由一次取消推断已发出的请求没有产生费用。

## 播放、换角和搜索

下载播放器使用原生 Media3。已有可读的备课或本地分析轨道时可以开启 AI 陪看。选择已安装的角色并确认当前模型后，原生侧按账号重新读取角色卡。角色资料、片名、位置、近期对白、解说、分析轨道和近期回应可能发送至确认的模型。普通离线播放和轨道预览均不触发该调用。

播放器按媒体时间和可见性筛选近期证据。角色可以返回 `SILENT`。当前下载陪看按约 30 秒媒体时间间隔尝试主动请求，缺少合适证据时会跳过。暂停、跳转或退出会使旧请求失效。在线和下载播放器都会取消超过 12 秒播放时间的自动请求。下载播放器发现时钟回退会先清除历史，即使此时还没有收到跳转事件。切换角色需重新确认，会清除旧历史并保留播放位置。

外部搜索在「我的 → 自定义 API → 外部搜索」单独配置受信任的 SearXNG HTTPS 实例，默认关闭。开启后，Android 备课和部分在线陪伴路径可用片名查询背景，关键词会发往实例，筛选后的资料可能进入模型上下文。当前下载播放器的自动陪看路径没有注入搜索服务。搜索设置与自定义 API 密钥分开，关闭搜索不影响普通离线播放。

## 验证范围

按项目规则在 Linux 构建，使用空闲的 Android 真机和独立测试包。先完成 [README](README.md) 的准备步骤，再在本目录执行下列命令。命令仅用于构建和测试，不表示相应设备已经通过验收。

```sh
./gradlew -PvideoSandbox -PvideoPrepSandbox \
  :app:testCommunityDebugUnitTest --tests '*Video*' --tests '*WatchToolsTest*' \
  :app:assembleCommunityDebug :app:assembleCommunityDebugAndroidTest
```

- 隔离包为 `com.mydeepdesign.phub.community.prep.videotest`。请安装同一构建且匹配设备 ABI 的应用包和测试包。[VideoPrepDeviceTest](app/src/androidTest/java/com/mydeepdesign/phub/VideoPrepDeviceTest.kt) 的 `rigTimeline` 使用固定输入检查 JNI 与时间轴。
- `videoQualitySandbox` 与 `videoPrepSandbox` 都收录 [DownloadWatchDeviceTest](app/src/androidTest/java/com/mydeepdesign/phub/DownloadWatchDeviceTest.kt)。`rigWatch` 和 `seekDropsOldWatchTurn` 用于核对主动回复和跳转失效。`automaticWatchExpiresAndRewindDiscardsCompletedHistory` 通过真实 Rig 和受控的本机模型回调，验证到期取消、回退前已显示的内容以及迟到回复都不会进入新一轮。
- `videoQualitySandbox` 中的 `SplitTracksDeviceTest.replacementWhilePausedKeepsPosition` 验证同集换源保留播放位置及授权标识，切集时标识失效。
- `timelinePlayback` 需显式设置 `timelinePlayback=true` 和 `publicTitle`，使用回环地址 `127.0.0.1:18762/sample.mp4` 的已授权公开视频及 `127.0.0.1:18761` 的测试代理。仅在隔离应用私有的 `cache/prep-acceptance/` 放一次性令牌及已核准的 `persona.txt`。不要将真实密钥写入应用、仓库或日志。
- 该辅助用例使用测试角色、测试模型路径和独立播放界面，输出 `timeline.json` 与 `public-play.json`。SenseVoice 测试结果不能当作默认 TinyASR 的验收。另走真实 UI 验证只下载、取消确认、选择三项分析、选择真实安装角色、普通播放、静默、拖动、换角和播放结束。
- 测试结束后，仅清理本轮创建的端口映射、测试代理、临时凭据、测试资料和不再使用的临时 APK。保留正式签名包及其他任务的文件。
