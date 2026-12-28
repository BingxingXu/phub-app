# Android 内置视频服务

在 PHub「设备 → 服务」可查看「视频服务 · Video Service」。Android 9 及以上的 ARM64 宿主启用 Rig 后可运行。按 Android README 准备依赖，在 host-app/native/rig-runtime 执行 bash android.sh。构建默认使用 out/jniLibs，也可用 phubRigRoot 指定。没有 Rig 时服务显示未启用，仍可使用原来的单帧备课。

在「我的 → 自定义 API」填写支持工具调用、图片和 Chat Completions 的 HTTPS 地址、模型 ID 和密钥。验证模型为 gpt-6-luna。进入有陪看能力的小程序，播放点播视频，打开陪伴菜单「本集备课 → 开始多轮备课」。面板列出接收数据的主机和模型。确认后暂停播放，保持应用在前台。下载、模型推理和存储会占用流量、额度和本机空间。

- 内置服务 phub.video v1 暴露给宿主自己的备课任务。HostServiceBroker 按单个时间窗创建工作线程服务，沿用当前小程序的媒体、存储及网络授权。不会向小程序开放本地文件系统或外部监听端口。
- 优先复用已下载 MP4。其他来源通过宿主 VideoDownload 临时下载，沿用 MP4/HLS 校验及授权。局域网需已有记住的服务授权。临时下载上限 512 MiB。结束或取消后清理该临时目录。音画分离线路暂不支持。
- 首次使用下载并校验 SenseVoice INT8、词表和 Silero VAD，共约 240 MB，保存在应用私有目录。来源见 VideoPrepAgent。语音在本机转录。确认后将对白、选中的 JPEG、角色提示、上一段摘要和工具上下文发送给选定模型。若小程序提供 page.metaInfo，任务会保留本集的片名、简介、作者、分集及少量评论、带时标的弹幕和字幕。模型只看到经过筛选的字段。评论和弹幕是观众观点，不能替代画面和原声。
- 每段最多 90 秒，先调用 video_transcribe 识别台词、空白与镜头，再由 Rig 根据模型选择调用 video_inspect，最多 18 张图。第二轮按编号返回解说。新版 Rig 通过 videoTimeline 在本地读取已选帧的锚点和切镜时间，使用四端共用的规则校验编号、去重并裁剪解说。旧动态库返回原文时仍由 Java 校验。总帧数上限 60 万。整集成功后写入以账号、小程序、角色和剧集区分的备课记录，含对白 SRT、解说 SRT 和调用统计。停止后保留原轨道，重新开始需重新推理。
- 陪看由 Rust Rig 的 watch 模式生成回复。播放器只提供近期资料。Rig 读取最近 8 秒内已说完的对白和已出现的画面解说，分别保留起止毫秒，不直接播出备课原文。模型可回复 SILENT。拖动、暂停和退出时取消过期请求。
- 小程序角色菜单默认使用本地模型，可为本次陪看开启自定义云端模型。下载页「开启 AI 陪看」单独确认云端调用，普通离线播放不请求模型。下载播放器每 30 秒媒体时间最多主动请求一次，拖动后重新取当前窗口。

## 可选的外部搜索

在「我的 → 自定义 API → 外部搜索」输入支持 JSON 的 SearXNG HTTPS 实例地址，再打开「允许所有 Agent 搜索」。每个账号在本机独立保存，默认关闭，无需为搜索配置模型密钥。查询使用 [SearXNG Search API](https://docs.searxng.org/dev/search_api.html)。关闭后不再检索，也不再读取已有的会话搜索缓存。

- 聊天和手动陪看可以输入「搜索 Rust」或「/search Rust」。普通消息不搜索。搜索服务只接收关键词，最多三条标题、摘要和链接进入当前模型请求。
- 备课和自动陪看分别按片名检索，复用本次任务或播放会话的结果，只采用标题匹配的第一条。搜索资料不改变 SRT 的时间戳。普通离线播放不搜索。
- 游戏和实时建议使用应用标题，不把局面、手牌、语音、凭证或角色设定发给搜索服务。对局规则和候选项校验仍由原有协议负责。
- 检索超时、实例拒绝 JSON、无匹配时自动任务继续使用原有上下文。公开关键词也可能包含隐私，启用前请确认信任实例。

## 独立测试包

使用新版 Rig 时可在隔离包中单独运行 `VideoPrepDeviceTest#rigTimeline`，用固定的转录、帧时间和模型回执验证真实 JNI 和解说时间轴。此用例无需模型、视频或代理。

使用 -PvideoSandbox -PvideoPrepSandbox 构建 :app:assembleCommunityDebug 及 :app:assembleCommunityDebugAndroidTest。安装到 Android 真机，包名为 com.mydeepdesign.phub.community.prep.videotest。测试使用父仓库 experiments/video-prep-lab 的公开 66 秒样片和本机回环代理。通过 adb reverse tcp:18761 tcp:18761 转发代理，使用 run-as 把 sample.mp4 和一次性 token 写到 cache/prep-acceptance/。可将已校验的模型部署到 no_backup/video-sensevoice-20240717/。禁止上传密钥或使用真实账号私密视频。

运行 VideoPrepDeviceTest.searxng 可通过回环测试服务验证禁用、关键词、会话缓存和凭据隔离。实际实例测试须在沙盒中显式传入 searchAddress、publicTitle 和 publicPrep=true，使用 preparePublicClip 读取 cache/prep-acceptance/public.mp4 并输出 public-plan.json。

运行 VideoPrepDeviceTest.rigWatch 和 seekDropsOldWatchTurn 可检查 Rig 主动回应与拖动取消。使用 savedWatch 时需明确传入 watchCloud=true，并把已获授权的备课 JSON 复制到 cache/prep-acceptance/watch.json。运行 VideoPrepDeviceTest.realClip 可检查服务列表、真实 MCP 工具与两轮模型调用、保存恢复、播放器实际触发时间和弹幕绘制。代理只在 AndroidTest 内使用。该测试直接挂载播放器和陪看弹幕组件，未模拟第三方小程序授权流程。测试后撤销端口映射并停止代理。
