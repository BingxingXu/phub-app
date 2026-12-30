# Apple Lynx 网络与媒体直连预览

默认关闭。macOS 每个 helper 持有一个 PHDirect，iOS 每个 PHLynxController 持有一个 PHDirect。宿主传入可信账号、应用、预览身份、已核验的 app.json 和网络白名单。Flutter 不接收源地址、会话 Cookie 或视频数据。原生 Range 管道支持单文件 MP4、主备 MP4 和独立的音视频文件。HLS 点播和直播由宿主读取已授权的同源清单、分片和 AES-128 密钥，通过不透明的 AVURLAsset 提供可定位的媒体数据。支持范围见 [HostVideo SDK](../../../../sdk/miniapp/README.md#播放中切换清晰度)。不解析 DASH 清单。macOS 直连预览支持通过 `sdk.images.load(url)` 申请公开图片，按来源单独授权，支持 JPEG、PNG、WebP，单图最大 1 MiB，最多同时保留 64 个页面句柄。暂不支持图片会话、自定义请求头和解密。iOS 暂未接入图片渲染。macOS 和 iOS 的[本地存储](STORAGE.md)由独立模块处理，网络授权和本地存储权限分开检查。

普通构建的 Lynx helper 拒绝启动 bililite，原 ICE-X、LibreTV 示例继续走离线接口。开发构建从 OpenJDK 自带的 Mozilla 公共后缀表生成本地文本文件，包含私有后缀规则。生成物不提交。分发前应保留 [MPL 2.0 许可](https://mozilla.org/MPL/2.0/)和对应源文件，记录采用的 JDK 版本并及时更新规则。

```bash
# 在 host-app/flutter 运行。要求 Xcode 与真机 SDK，不启动模拟器。
export JAVA_HOME=/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home
bash native/tests/check-apple.sh

# 需要 ffmpeg。指定 PHUB_MEDIA_FFMPEG_ROOT 后额外验证 MPEG-TS 切换。
bash native/apple/tests/check-player.sh
# 需要 .sdk、Bun 和 miniapps/bililite/node_modules。
bash native/apple/tests/check-bridge.sh

# 先准备 .sdk、build/miniapps、BiliLite 构建产物及 Flutter Release app。
export PHUB_APPLE_DIRECT_PREVIEW=1
bash native/compile.sh
bash native/embed.sh
```

## 已审核页面的直连和备课

Apple 两端通过 `PHReviewedApps.h` 固定已审核模板及清单的摘要，按清单中的 `networkHosts`、`mediaDomains` 和 `networkGroups` 限制网络。域组文本请求可用 `responseFields` 保留指定 JSON 路径。将选中的一个路径指定为 `resourceField` 时，页面只收到来源与一次性引用。引用限本页、原域组、原目标来源，有效期 60 秒。资源请求使用 `resourceRef`，不带 Cookie，不跟随重定向。

下载时通过 `page.metaInfo` 的 `video.episode` 核对分集。用户确认备课后，如原页面仍有效，宿主按 `trackSegments.subtitles` 和 `trackSegments.danmaku` 请求 `page.prepTracks({kind, segment, cursor})`。单次备课最多读取 512 页、20,000 行，读取预算 45 秒。只将当前片段的文字和时间交给备课模型。离线、换集或撤权后不再请求分页数据，仍可使用下载时保存的摘要。

## Flutter 下载与分析

选配 BiliLite 后，在应用内打开视频，等播放器加载成功，再返回 Flutter 的「我的 → 下载与分析」确认下载。每个页面最多保留 8 项任务，逐项确认后按顺序下载。暂停或失败时继续下一项，恢复时排到队尾，暂停和继续都依赖原页面的临时授权。关闭页面、撤权或切换账号时中止未完成下载。只使用 PHDirect 的已授权 Range 请求，不持久化源地址、请求头或 Cookie。macOS 通过现有子进程管道传递任务 ID 和进度。iOS 使用同一页面内的播放器对象。

离线文件存储在 Application Support 的 PHub/Videos-v1 账号目录。完成前校验分段范围、轨道、时长和尾部画面。独立音视频离线播放使用两轨共同时间范围。内置「画面亮度」按 Android 样例的 10 秒间隔计算采样点数，最多分析 24 小时，本地读取不超过 96 × 96 的缩略图。Flutter 可预览亮度曲线和暗场帧数。

视频详情页按构建能力提供「AI 备课」「声音分析」和「画面亮度」。备课先转写再分析抽帧，结果按视频复用。陪看在离线播放器单独授权，连接在线窗口只授予播放控制。第三方扩展需要链接受限的 MiniService 解释器。启用条件与操作步骤见[下载视频、分析与 AI 陪看](../../../../docs/video-analysis.md)。

## macOS 使用范围

编译和封装均需设置 PHUB_APPLE_DIRECT_PREVIEW=1。compile.sh 同时定义 PHUB_MAC_PINNED_HTTP 并链接系统 libcurl。embed.sh 从同一份 miniapps/bililite 复制 dist/main.lynx.bundle 和 src/app.json，支持通过 PHUB_MINIAPPS_DIR 指定样例根目录。应使用可信源码构建，并把 public_suffix.txt 一同放入已签名的 helper。封装脚本在签名前用同一个 helper 的 `--media-capabilities` 读取实际支持版本，写入其资源目录下的 bililite/capabilities.json。Flutter 将它与同包 app.json 的要求对照，缺少必需能力或元数据时不展示此入口。仅 BiliLite 能创建直连上下文，原生代码还会复核 API 主机和媒体域名。

Flutter 以 bililite 和可选的 64 位小写十六进制账号摘要启动 helper。未传摘要时，每个进程生成独立身份。开发签名下的 macOS 预览只保留进程内会话，拒绝 persist 请求，也不声明 securePersistence。每次创建会话都需要前台窗口中的用户确认。媒体另行确认具体 HTTPS 来源，重定向只允许同源，媒体请求不携带 Cookie。任何窗口关闭或收到标准输入 EOF 时释放会话。宿主退出账号和切号时应向相关进程逐一发送一行 revoke，触发请求取消、播放器清空及进程退出。

macOS 每跳检查 DNS 结果，把通过检查的地址传给 libcurl，并在创建套接字前再次拒绝非公网地址。TLS 继续校验原始主机名和证书。禁用系统代理、自动跳转和共享 Cookie。启动时只向 Flutter 发送固定状态事件。firstScreen 代表首屏，bridge ready 代表带可用原生上下文的模板加载完成。SDK 回调另由下面的独立测试检查。

iOS 调用方应传入正式发布清单的网络主机列表。账号退出和切号调用 revoke 再释放控制器，单个页面正常销毁调用 close。

## 独立音视频文件

开启预览并初始化授权上下文后，getVideoSupport 返回 splitTracks 版本 1。Lynx 的 media-tracks 接收序列化的 JSON 对象，videoSrc 和 audioSrc 分别包含 src、可选 headers 和可选 sessionId。视频 URL 必须与元素的 src 一致。两条 URL 必须不同，且不能同时设置 media-sources。两个来源分别检查 HTTPS、域名、请求头和会话授权，待用户确认全部具体来源后才开始读取。媒体请求不携带 Cookie，也不会把一轨的请求头转交另一轨。

两条资源各有独立的 Range 加载器。AVMutableComposition 在共同时间范围内合并一条视频轨和一条音频轨，由一个 AVPlayer 负责同步、静音、暂停和跳转。任一轨准备或播放失败都会清空整组并发送一次错误。撤销权限和切换来源会取消两条资源的读取，旧授权回复和迟到数据不能重启播放。

可选的 playback-id 标记同一个视频。仅在同一个播放器中从混合 MP4 切换到双轨或反向切换、且两次 ID 相同时，才继承位置和暂停状态。切换来源会重新校验授权。新 ID、缺少 ID 的后续换源、结束、停止、撤权或失败均从零暂停，等待 play。原有未提供 ID 的首次播放保留自动启动行为。ID 只存在于播放器内存中，不作为凭据或授权依据。

## 编译和测试范围

- check-bridge.sh 使用 macOS Lynx SDK 的软件渲染器和 BiliLite 的公开 SDK，检查网络与播放器能力、无前台窗口拒绝授权、未声明主机拒绝及异步回调。无须启动窗口或访问网络。
- check-player.sh 用本地生成的视频替代传输响应，检查 AVPlayer 主备切换、静音、暂停、跳转、撤权和身份隔离。独立 MP4/M4A 及含初始化信息和索引的分片文件各运行一遍，验证两条轨道启用且共用时间范围、音视频各自失败、换源、迟到授权和取消读取。使用合成数据检查回环地址拦截及 Cookie 回显过滤。HLS 测试覆盖直播窗口更新、切档、独立音轨和结束回调。设置 `PHUB_MEDIA_FFMPEG_ROOT` 时还验证 MPEG-TS、ADTS、AES-128 密钥轮换和范围请求。
- 在 macOS 原生程序检查公共后缀、IP 过滤、Cookie 主机与路径、响应体脱敏、拒绝授权、跨窗口撤销和过期授权回复，复用 shared/fixtures/host/network-media.json。
- 可将 PHUB_LYNX_IOS_HEADERS 设为含 Lynx、LynxBase 和 LynxServiceAPI 公共头文件子目录的绝对路径，再执行 check-apple.sh。测试以 iPhoneOS arm64 编译这两个分支中的一个。未指定路径时只编译关闭 Lynx 的分支。启用时使用了 [Lynx 4.3.0 发布包](https://github.com/lynx-family/lynx/releases/tag/4.3.0)中的同版本接口，校验和如下。

| 源文件 | SHA-256 |
| --- | --- |
| Lynx-4.3.0.zip | 088f33a2c6679a776265d2f0ce44778a03b36d4488b89a90c9095e7c3021a228 |
| LynxBase-4.3.0.zip | 44cd1c6fe2e4b91534531be5a4235d0f0dd81278eb92b63b9d011074f0f36641 |
| LynxServiceAPI-4.3.0.zip | ca081bb5f1fbdff6bc7ae22bd8fc52fe5f3571a21379770fb9967c75d105e0eb |

## 开放前还需验证

- iOS 通过 PHUB_IOS_DIRECT_PREVIEW=1 启用[内置预览包](../../ios/README.md)，同时需要已验证的 Lynx 和公共后缀表。两端新增下载、离线回放和分析路径只完成代码对照，未编译或真机验证。
- iOS 使用的 NSURLSession 每跳前检查解析结果，但系统连接可能重新解析。上线前需要确保最终连接地址也受到相同限制。所有受保护媒体都走资源加载代理，不能绕过播放器去下载或做在线分析。
- 同一进程内的同身份窗口收到撤权通知。macOS 多 helper 的跨进程撤权仍需宿主整体验收。持久化清除需要对不同历史清单的授权记录补做回收。普通构建在完成这些验收前继续返回 unavailable。

## 原生清晰度选择

启用直连预览的 iOS 和 macOS 页面通过 `getVideoSupport` 返回 `qualityVersion: 1`。HostVideo 使用稳定的 `playbackId`、`qualities` 和 `defaultQuality` 声明 MP4 档位。iOS 顶部按钮和 macOS 播放器操作菜单显示当前档位。关闭原生控件后，仍可通过 SDK 查询和选择档位。

`quality-menu` 仅包含档位 ID、标签和当前 ID。原生侧发出 `qualityrequest` 后，SDK 按需提供选中档位的完整媒体参数。解析与加载各限时 15 秒。新来源通过同一套授权检查后才替换当前媒体，第一帧可解码后发送 `qualitychange`。加载失败时先重新检查旧来源的授权，再尝试回退并发送 `qualityerror`。换片、撤权或关闭页面会作废未完成的请求。HLS 的档位直接来自主清单，切档由宿主完成。外置音轨和视频经同一授权读取，使用 AVComposition 同步播放。
