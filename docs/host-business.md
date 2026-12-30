# PHub 宿主业务与任务协议

[Flutter 首页](../host-app/flutter/lib/host/shell.dart)读取 [Business](../host-app/flutter/lib/host/services/business.dart) 的状态。页面按原生返回的能力显示操作。账号、角色、历史、应用目录及下载的持久化仍由原生业务层负责。平台实现见 [Android](../host-app/flutter/android/app/src/flutterHost/java/com/mydeepdesign/phub/)、[macOS](../host-app/flutter/macos/Runner/)、[iOS](../host-app/flutter/ios/README.md) 和 [Windows](../host-app/flutter/windows/README.md)。

## 业务通道

在 flutter 目录运行 [python3 native/tests/check-business-methods.py](../host-app/flutter/native/tests/check-business-methods.py)，可按 Android 的 BusinessChannel 分发列表检查三个平台的通道名和方法入口，并核对视频操作、Rig 调用点和部分模型清单。脚本只检查代码，不能确认授权结果、运行库加载或设备行为。各端的条件与差异见[平台支持](platform-support.md)。

使用 `phub/business/v1`。首个调用是 `state`。后续请求附带原生返回的 `scope`，切换账号、重新建立引擎后必须重新取值。它是本次会话的标识，不作为访问令牌。平台端校验当前账号，Dart 在异步返回和流式回调时再次检查。禁止向 Dart 传递服务端密钥、登录令牌、Cookie 或模型文件路径。

| 调用 | 约定 |
| --- | --- |
| state、stateChanged | 获取身份、可用模型、角色、朗读状态和能力列表。可选 appVersion 和 profileDetails 提供显示版本及以页面标识为键的设置摘要。收到变更通知后重读状态 |
| conversations | 支持此能力时读取本账号可见角色的最近会话，返回 role、text、updatedAt（毫秒时间戳），预览最多 160 字符。Android 列出 home 和合法的 home 独立会话，Mac 按会话文件更新时间排序。草稿与临时计分结果不写入摘要 |
| allConversations、restoreConversation、discardConversation | 全部历史返回临时 archive、名称、摘要和时间。已移除的角色隐藏 role 和 thread。接续将原记录移动到另一角色的新独立会话，返回新 thread。仅已移除角色的记录可通过 discardConversation 删除。 |
| chatScene | send 可附带 scene，最多 2000 个 Unicode 码点。场景由 Flutter 按会话保存，原生层将场景送入当前推理，不写入历史。 |
| newThread | 仅当同时具备 threads 和 newThread 能力时调用。输入 role，返回当前账号和角色下的不透明字符串。不写入空对话。同一角色重复申请复用尚未发送的草稿句柄 |
| history、clear | 按当前账号、角色及可选 thread 操作历史。切换角色或会话时丢弃旧请求结果。删除独立会话后返回该角色的默认对话 |
| send、delta、cancel | 一次请求使用一个 requestId。增量文本只进入当前气泡，最终结果一次性提交。取消和账号变更后丢弃迟到结果 |
| replayVoice | 需要同名能力。传 role、可选的 thread 和完整的 text。仅可朗读该会话最近 200 条记录中的助手原文。完整播放返回 true，主动停止或被替换返回 false。原生端重新读取并校验，再交给设备上的语音引擎。临时工具结果、生成中回复和用户输入无朗读按钮 |
| settings、installModel、stopVoice | 选择可用模型、由平台安装校验模型、管理朗读。没有模型时提示安装或切换 |
| hostAccount、logout | Flutter 显示认证、资料编辑和兑换。令牌与头像来源由原生管理。登录和退出后重新读取 scope |
| hostRoles、hostSettings、hostManagement | Android 从 Flutter 页面提交账号范围内的操作，原生端校验权限并读写角色、设置、应用和设备数据 |
| hostScanner | Android 只接受 camera、album、stop，扫码内容留在原生端，清单校验通过后交给独立任务 |
| login、nativePage | 仅用于仍声明这些原生页面能力的平台 |
| market、downloads、download、remove | 仅传条目标识，原生复核来源、账号与安装状态。macOS、iOS 和 Windows 默认显示内置目录。配置 HTTPS 站点后可分页读取公开目录。下载前比对发布清单与内置版本，校验失败的条目不可下载。安装时复查清单及包内容 |
| devices、services | 有列表能力时读取当前授权状态。蓝牙扫描和配对需要用户主动操作。计分板需保持 Flutter 控制栏可见和应用前台。小皮本地聊天的 `/score` 另需 60 秒内的单次只读授权，结果不落入聊天历史 |

模型调用经 [Rig](../host-app/native/rig-runtime/README.md) 进入平台适配器。工具授权、音频设备、播放中断和游戏状态验证归宿主。对局的动作和台词必须来自该席位的可选集合，多个席位完成后再由原有调度器提交。各端的实时语音及多人对局覆盖范围见[平台矩阵](platform-support.md)。

手动朗读不修改自动朗读偏好。再次点击、离开聊天页、切换角色或账号、发起新请求和应用进入后台都会停止播放。Flutter 以请求代次过滤迟到回调。Android 手动回放使用已安装的本地角色音色，云端偏好回退到设备内置音色。Apple 使用 AVSpeechSynthesizer，Windows 仅在 SAPI 支持播放和结束通知时声明能力。

## Flutter 页面与原生能力

按 Android BusinessChannel.kt 的分发入口对照，MacBusiness.swift、DeviceBusiness.swift 和 Windows business.cpp 均有 30 个顶层业务方法的对应分支。此处只核对分发，子操作与可用性以各端能力为准。Android 的 androidPlugins 选择独立插件通道，flutterPages 允许整组页面。其他平台通过 accountPages、hostPreferences、localRoles、scanFrames 等逐项选择同一套 Flutter 页面。

macOS、iOS、Windows 在业务通道按页面声明能力。它们不依赖 Android 插件。未声明的设备操作和设置页面不会通过这些能力开放。

| 能力 | 页面与原生操作 |
| --- | --- |
| localRoles | 三端共用 Flutter 角色列表和编辑器。hostRoles 支持 list、begin、save、remove。支持修改名称、提示词和开场白（分别最多 64、2000 和 8000 个 Unicode 码点），编辑和删除要带 revision。rolePhotoEdit 通过系统文件选择器更换照片，保存时只接受原生发放的临时标识。移除角色保留对应对话，可在全部历史中接续或删除。 |
| role.directory、rolePortrait | 配置 WORKBENCH_RELEASE_ORIGIN 可分页浏览公开角色。登录后获取账号目录，按当前目录 ID 安装、点赞和收藏。角色资料与历史按账号保存，重新安装同一角色恢复未清除的历史。头像从固定服务地址读取，校验 SHA-256 与 256 KiB 上限，校验失败显示占位图。移除目录角色时可保留个人文本和头像设置。安装前按角色和账号校验、保存头像与参考原声。目录通过 recording 试听，编辑器通过 sample 读取本机原声，stop 或进入后台停止播放。参考音频仅接受 1 至 15 秒的 24 kHz 单声道 PCM16。 |
| hostAvatar | 配置[动态形象引擎](../host-app/flutter/native/avatar/README.md)后可预览内置小皮、选择本地 ZIP 或随目录角色安装模型。原生负责文件选择、暂存、按账号保存和位置读写。Flutter 校验资源并绘制编辑器和聊天形象。 |
| hostPreferences | hostSettings 通过 profile.appearance 和 profile.language 读写 Apple UserDefaults 或 Windows 当前用户注册表。其他设置按独立能力开放。 |
| permissions | macOS、iOS 和 Windows 选配 BiliLite 时，grants 只展示当前页面的临时网络来源。revoke 撤销整页授权、取消请求并停止媒体。授权变动或任务重启后旧句柄失效。Cookie、请求路径和页面会话令牌不传给 Flutter。 |
| profile.voice | read、select、preview、stop 用于列出内置 LtVox 和可用的系统声音、按账号选择和试听。新建配置默认使用 LtVox，旧配置保留系统选择。自动朗读与单条回放共用所选声音。支持 roleVoice 的宿主允许在角色编辑器中试听并指定已安装的本地音色。空值跟随账号设置，删除样本会同时清理角色引用。试听不改变自动朗读偏好。配置[本地语音引擎](../host-app/flutter/native/voice/README.md)后，download、cancel 管理额外模型包，import、delete 管理当前账号的 NeuTTS Mini 1 参考录音。Flutter 只传音色名和逐字稿，录音由系统文件选择器提供。 |
| profile.network | 通过 hostSettings 读取、测试和保存应用代理。开启时留空跟随系统，关闭时直连。Apple 支持 HTTP 和 SOCKS5，Windows 支持 HTTP。测试只对配置发布源的 /workspace 发送无凭据 HEAD 请求。新设置对后续登录、对话、市场下载及 Apple 小程序网络请求生效。旧版小程序代理在重新保存前不用于账号请求。 |
| profile.model | 已登录且 PHub 云端可用时，hostSettings 支持 read、cloudList、cloud。通过 /api/models 获取启用的聊天模型，只接受列表内 ID 或表示自动选择的空串。账号切换清除列表，已选 ID 随账号偏好保存。本地模型页允许访客使用。启用 modelCatalog 时，models 返回原生模型 ID、名称、大小、安装和删除状态。支持视觉的模型还返回 vision 和 visionBytes。download、select、benchmark 和 delete 以 id 指定模型，视觉下载另传 vision=true。refresh 由宿主获取陪玩模型清单。working、workingOn、operation、progress 和 failed 表示进度和结果，cancel 可停止任务并保留下载断点。测速返回 speed 中的 rate、firstMs、count，失败返回 benchmarkFailed。模型文件全设备共享，local 标识当前账号正在使用的本地模型。iOS 通过 localChoices 补充 Apple 系统模型。 |
| profile.api | hostSettings 支持 read、save、clear。保存后启用自定义服务。仅接受 HTTPS，不跟随重定向。地址不变可以留空密钥。Apple 钥匙串和 Windows DPAPI 按账号保存密钥，读取只返回地址、模型与启用状态。清除当前使用的配置后切回本地。searchAvailable 为真时可用 search 单独设置 searchAddress 和 searchEnabled，搜索服务仅支持无凭据的 HTTPS 地址，默认关闭。 |
| profile.videos | 选配 BiliLite 时，三端通过 hostSettings 管理当前授权视频。每个下载以页面内的播放项 ID 单独确认，同一页面最多 8 项，串行下载，暂停或失败让出队列，恢复时排到队尾。离线文件按账号保存。亮度分析使用本地帧。仅当 audioModel 存在时，audioInstall 和 audioCancel 管理本机声音模型。redo 接受已安装的声音模型和内置亮度分析，可停止和单独删除分析结果。extensions 为真时，import 通过原生文件选择器导入本地 JS，uninstall 按摘要移除。redo 的 plugins 仅接受当前账号已安装的摘要。中断时 pendingAnalysis 返回原 sound 和 plugins。redo 携带 continueAnalysis 为真时仅接受与本地进度完全一致的方案，否则从头执行。按视频选择后在本地分析，extensionCurves 只返回摘要、名称和下采样曲线。暂停的下载只在原任务和授权有效期间可继续。下载时可同时保存对应分集的片名、简介、作者、热门评论、近期弹幕和字幕。页面未提供这些资料时仍可下载。prepSupported 表示具备备课依赖。prepare 校验当前视频 id、用户确认的 destination 和当前模型配置。cancelPrep 取消本次任务，deletePrep 清除解说，play 仅离线播放。rigWatch 和 prepSupported 均为真时，playPrepared 需再次确认 destination，由 Rig 根据可用的片名、播放位置、近期对白、画面解说、内置角色设定及近期回应生成陪看内容。进度通过 prep.stage 返回，备课失败保留旧解说。 |
| profile.storage | 已配置角色目录时支持查看与清理当前账号的内存预览图片。只接受 IMAGES，不删除已安装资源。 |
| profile.lexicon | iOS、macOS 和 Windows 的普通文字聊天复用 Android 的 companion.lex。原生选择文件，Flutter 校验 UTF-8 CSV 和 TSV 后调用 install。文件上限 2 MiB，按账号保存，默认关闭。匹配到的示例与原场景合并后最多 2000 个码点，超限只使用原场景。选用云端推理时，匹配的示例随场景提交。独立游戏进程未接入。 |
| accountPages | hostAccount 仅开放已声明的 profile.account、login、profile.profile 和 profile.redeem。配置后支持邮箱密码登录、注册、重置邮件。登录后支持资料、头像和兑换。头像选择只返回预览与临时标识。切号轮换 scope，关闭旧任务，隔离会话和存档。 |
| serviceCatalog | 配置登录和分发域时，Apple 与 Windows 通过 serviceTransfer 获取目录、解析版本并下载。Flutter 校验 v1 清单、API、同源文件路径和摘要。蓝牙服务在确认时展示读写和通知特征，安装时核对 xor8-command-v1 配置、特征和停止策略。设备包可以按受信配置关联设备，不能通过普通服务入口执行。普通服务和设备服务均使用两分钟单次确认，按账号保存或卸载全部版本。每包最多 2 MiB，账号存档含编码和元数据最多 12 MiB。链接[可选运行库](../host-app/native/service-runtime/video/README.md)后，可在管理页重新核验分发授权、版本和摘要，手动启动前台会话并逐次确认调用。选配调试示例后，示例小程序可经用户单独确认使用与依赖声明相符的已安装服务，限本页查询版本、读取状态和停止。未开放通用小程序调用、蓝牙控制或服务脚本持久存储。内置计分板仍走 scoreSession。 |
| scoreSession | macOS、iOS、Windows 通过 hostManagement 的 services 页开放已校验的计分板。Flutter 展示控制栏。open 返回 session、sequence 和可用操作，后续操作附带相同会话和最新序号。scoreChanged 只更新当前账号和会话。收起后仍可撤销，关闭、进入后台或窗口最小化立即结束授权。 |
| bleSession | Apple 和具备 C++/WinRT 支持的 Windows 通过 devices 返回按账号记住的设备。hostManagement 的 list 不触发权限，scan 启动普通扫描。点击已保存但未发现的设备的连接按钮时，connect 在前台定向查找最多 10 秒，仅在本账号的标识匹配且设备可连接时发起连接，disconnect 可提前取消。remember、forget、connect 和 disconnect 只接收临时句柄。stop 停止扫描，close 释放连接。设备书签不会触发系统配对、自动重连或设备写入。 |
| bleProbe | 点击已扫描到的空闲设备进入 Flutter 检测页。probe 创建临时连接，probeStatus 按检测句柄读取 GATT 服务和特征属性。发现标准设备信息服务 180A 且型号特征 2A24 可读时，额外读取该值。只展示最多 128 字节的有效 UTF-8 型号，拒绝控制字符，不读取序列号。cancelProbe 只取消对应检测。35 秒内结束并释放连接，最多返回 64 个服务和 512 个特征。bind 校验设备句柄和两分钟有效的一次性票据。默认只保存名称。选配[受信设备配置](../host-app/flutter/README.md#设备配置和本地安装)后，Flutter 还会比对型号、完整服务 UUID、特征属性和安装包摘要。每个选项仅对当前检测有效，确认前再次核对安装版本。原生书签保存账号内的安装摘要，不向 Flutter 暴露蓝牙地址。关联不授予设备控制权。 |
| bundledMarket | Windows 的本机条目直接调用 open。公开市场返回的 remote 条目通过下载标识调用 download。target 指向实际运行器，运行中禁止替换和删除。 |
| market、downloads | 配置发布源后，macOS、iOS 和 Windows 分页读取公开应用目录。仅与当前审核版本匹配的 Lynx 入口可下载。下载前复核发布 ID、构建 ID、入口地址、大小和 SHA-256。离线副本按账号隔离，移除副本不会卸载内置运行器。 |
| pickChatImage | 选择当前角色和会话的本地图片，返回一次性 token 与 JPEG 预览。send 只接收 attachment 令牌，成功后写入历史。discardChatImage 撤销选择，chatImage 仅按当前会话中的 image 标识取回。云端、自定义 API 与计分请求拒绝图片。 |
| qwenInstall、visionInstall | 复用 Flutter 对话模型弹窗。iOS 可选 Qwen 运行库允许在系统文字模型已就绪时另装 Qwen。macOS、iOS 和 Windows 的 installModel 和 installVision 通过系统文件选择器导入指定 id 的权重或配套视觉投影。详见 [运行库说明](../host-app/native/rig-runtime/README.md)。 |
| apps.scan、scanFrames | 共用 Flutter 扫码页。hostScanner 仅接受 camera、frame、album、stop 和登录后一次性的 resume。预览只传 JPEG，扫码结果只返回状态和已匹配的内置 ID。打开前再次调用 verifyLaunch，由原生任务管理器启动。 |
| storedVisits | macOS、iOS、Windows 在原生任务就绪或重新激活后按账号更新最近使用。visits 提供 list、resolve 和 hide。Flutter 应用页同时保留运行中任务的切换和关闭入口。普通应用保留最近一次访问，移除时核对本次记录的句柄。 |
| publicReplays | macOS、iOS、Windows 启用相应对局运行器后，apps.replays 通过 hostManagement 提供 list、read、delete。只显示《静音七秒》已结束的公开事件、证据与结局。关联经历可选择保留或随回放删除。最近使用还支持单独隐藏对局。恢复进行中的对局走平台运行器 openRecent，按账号和存档版本校验并重新申请授权。 |
| sevenRoles | 角色编辑器通过 sevenSeat 预选 A、B、C 或 D。空值取消绑定，每席至多一个角色。开局或恢复时列出本局使用的角色并请求授权。D 席由玩家操作时不绑定。存档只保留绑定版本，设定变更或取消绑定后不能替换旧存档中的角色。 |
| saveMemory | 从已结束的回放按席位获取公开发言草稿，用户编辑并确认后由原生重新核对回放、账号和席位版本。每条最多 120 个码点。角色编辑器经 memories、approveMemory、revokeMemory、deleteMemory 管理。普通聊天在场景长度允许时按更新时间引用最近三条已确认经历。登录后使用远端模型会把引用发送给所选服务。访客远端聊天、计分与游戏推理不注入经历。 |

## 跨平台扫码

应用页仅在配置 HTTPS 工作台发布源且存在对应运行器时提供扫一扫。Apple 端使用 AVFoundation 和 Core Image，Windows 端的可选依赖见 [Windows 业务模块](../host-app/flutter/windows/helpers/business/README.md)。扫码页打开时不启动相机。用户选择相机后才请求访问，选择图片时由系统提供文件。

三端按 Android 的发布码和开发预览码路径校验来源、端口、应用 ID 和开发构建 ID。开发预览需登录，原生仅在内存中保留两分钟的待登录地址，登录后用当前账号重新请求清单。离开扫码页或切换其他账号时撤销。禁止重定向，清单上限 1 MiB。

Apple 和 Windows 当前只启动已随宿主审核的 Lynx 入口。清单中的 main.lynx.bundle 必须与运行包的文件大小和 SHA-256 一致。其余资源和权限使用本地运行包。未内置的应用、其他构建和需要动态安装的预览会提示不支持。二维码无法指定可执行文件、外部网页或加载目录。

## 设置和历史兼容

四端分别保存对话、语音合成和语音识别的配置。Flutter 将用户填写的合成和识别密钥按账号、用途隔离在系统安全存储中。两项服务分别请求 HTTPS 基址下的 `/audio/speech` 和 `/audio/transcriptions`，不跟随重定向。更换基址需重新输入密钥。启用自定义合成后，`send` 携带 `externalSpeech: true`，原生端跳过该轮自动播放，Flutter 根据朗读开关处理回复。PHub 云端继续使用服务端默认音色。

聊天转写需要选择不超过 25 MB 的文件并确认上传目标。识别文字追加到当前会话草稿。陪看备课仍使用本地 SenseVoice，`profile.asr` 通过 `profile.videos` 的 `speechInstall` 和 `speechCancel` 管理模型下载。

首页加号使用系统文件选择器。聊天导入 JSON 角色资料后打开编辑器，应用接受 Lynx 的 .zip 和 .bundle 文件。设备接受包含 `serviceId`（小写 UUID）及可选 `version`（例如 `1.0.0`）的 JSON 清单，登录后查询已发布服务，核对版本并经用户确认后安装。清单中的代码、路径和权限不会用于安装。

Android 的 `profile.model` 和 `profile.voice` 在 read 中返回该账号缓存的 cloudModels 与 cloudRefresh。需要更新时单独发起 cloudList，只合并列表，刷新期间原有选项可用。cloud 仅接受对应目录中的模型，自动选择仅适用于对话。语音模式 PHUB 对应账号选择的语音模型，CLOUD 对应系统在线语音。

Android 通过 `flutterPages` 声明 [Flutter 路由](../host-app/flutter/lib/host/pages/android_routes.dart)，按账号与构建配置开放 `profile.*`、`role.*`、`apps.home` 和 `apps.scan`。Android 最近使用只列出应用访问记录。小程序通过自己的 Agent 接口列出、恢复、回看或删除本账号的对局。从资料和设置页面返回时重新读取当前账号状态。编辑资料及兑换需要登录和可用配置。扫码仅在配置工作台地址和认证服务后显示，访问相机或相册需用户主动操作。

支持 `threads` 的宿主在独立会话摘要中返回 `thread`，客户端在 `history`、`send`、`clear` 中原样回传。省略字段表示角色的默认会话。显式 null、空字符串、不认识的标识和跨角色访问均应拒绝。Flutter 不自行构造数据库范围或路径。账号变化时清除草稿和控制器，每次从当前宿主重新读取句柄。Android 句柄在当前引擎内有效，仅映射本账号的首页会话。Mac 通过账号和角色目录隔离独立文件，旧版默认文件继续沿用。首次成功提交后，独立会话才会出现在原生历史。未提交草稿在当前 Flutter 实例中可见，临时计分回复不落盘。

## ICE-X 事件陪玩

支持 iceCompanion 的构建通过 Flutter 陪玩词典页选择已安装角色。profile.lexicon 的 selectCompanion 只接收角色 ID。原生端校验并按账号保存，移除所选角色后恢复小皮。选择仅影响下次事件陪玩。模型使用角色名称和设定摘要，不注入对话历史。

三端受信 ICE-X 运行器通过 agentCompanion 的 start 请求本次游戏的事件陪玩权限。再次点击、stop 或 suspend 会停止播报并撤销授权。status 和 restore 只读当前状态。invalidate 取消过期事件，保留陪玩状态。切出窗口或更换账号后需要重新启用。

event 支持 game.feedback.v1，时限 1 至 30 秒。只识别 ICE-X 发出的成功解锁、损失一条生命、闯关成功、本局结束、持续探索五种公开事件标题。启用词典后优先从当前账号的导入词条中选择最长匹配，前三种事件也可用内置短句。其余事件按账号的对话模型选择本地推理、PHub 云端或自定义 API。在线模式会在确认时说明接收方，模型不可用时不会切换服务。回复仅由系统语音朗读，事件回执只包含启用状态。一次性建议、代操作、投票不读取陪玩词典。

## 多角色对局和语音

已校验的《静音七秒》通过 `agentSession` 调用 v1。原生会话负责用户授权、席位、请求次数、时限、修订号、暂停恢复和幂等提交。模型只接收各自的观察和可选动作。Lynx 的 `hostAgentProgress` 事件只带句柄、轮次、完成数与总数。规则和胜负由游戏确定。

Windows 选配的 PHubSeven 通过继承管道接收账号和存档版本。对局确认后，模型只选择候选动作与台词编号。按账号使用 DPAPI 保护存档，按版本校验每次写入。结案后仅保存公开回放。逐席进度事件依赖页面 GlobalEventEmitter，待验证。实时语音需额外授权。原生进程用当前账号的令牌连接固定语音服务，不向模板传递令牌、音频或底层连接。游戏只能更新公开状态，接收字幕及结束事件。

iOS 仅向已校验的《静音七秒》页面绑定语音回调。通过 PHCoachPipe 校验对局和请求序号，复用 Apple 账号、云端连接与音频时限。单独同意语音并允许麦克风后，由 AVAudioEngine 采集和播放，切号、退后台、音频中断或离开页面停止。麦克风和服务器令牌不交给游戏。

Mac 主入口由原生任务管理器直接连接《静音七秒》进程与 MacCoachChannel。仅允许当前账号的受信窗口使用。子进程发起 request，Swift 校验前台进程、包路径、账号与权限后建立语音连接。detach、切号、休眠或失焦关闭连接。原生管道只转发有长度限制的公开状态、字幕和控制消息。登录凭证、PCM、密封选择和角色观察不进入这条通道。Mac 端用单调时钟检查音频帧间隔。首次采集或后续采集超过 8 秒未收到有效数据时关闭连接。静音帧有效，空缓冲区不计入。客户端最多接受 60 次公开状态更新、6 次主动提示与 10 次回复。语音会话不执行工具。

## 原生任务

Android 与 Windows 使用 `phub/host/v1` 和 `phub/host/events/v1`。macOS 由 [RuntimeManager](../host-app/flutter/macos/Runner/RuntimeManager.swift) 管理原生子进程。[MacRuntime](../host-app/flutter/lib/host/services/mac_runtime.dart) 通过 `phub/macos-runtime/v1` 调用 `snapshot`、`open`、`focus` 和 `close`，接收 `state` 更新。iOS 从 `phub/ios-runtime/v1` 恢复 UIKit 任务并映射为相同会话状态。

1. 先订阅事件，再取快照。按 entryId 聚合，generation 区分同一应用的不同启动，seq 拒绝乱序更新。终态不可被同一代的迟到事件复活。
2. 打开只提交原生目录中的不透明 ID。切换与关闭必须附带相同的会话标识和代次。过期引用不得影响新窗口。
3. 窗口创建、首屏和桥接回调分开验收。独立进程用于管理生命周期和崩溃恢复，同一用户下的进程仍需校验每次权限请求。

Mac 每次打开前校验当前账号、内置签名和应用资源。首屏与指定桥接事件均到达后才进入 ready。切号会撤销旧任务，过期命令无法操作新进程。存在运行中任务时，关主页保留宿主与任务，从 Dock 重开后可重新订阅。明确退出 PHub 时关闭管道并等待子进程退出。此流程不提供宿主进程被杀后的恢复。

回归入口包括 [Flutter 测试](../host-app/flutter/test/host/)、[共享向量](../shared/fixtures/host/)和 [Android 真机驱动](../host-app/flutter/android/tools/test_flutter_host.py)。

### 计分板错误处理

- `foreground_required` 表示 PHub 未处于前台或主窗口不可见。恢复窗口后重新选择管理服务。
- `score_local_only` 表示选中的角色或模型不适用。只允许内置角色小皮和本地推理。
- `score_grant_required` 表示尚未授权、票据已过期或已被使用。重新开启计分板的单次读取后再试，不需要登录。
