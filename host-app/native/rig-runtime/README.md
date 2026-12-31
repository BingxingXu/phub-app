# PHub Rig 原生运行时

[共享库](src/lib.rs)使用 Rig 0.47.2 和同步 C ABI。每次调用对应一轮，原生端负责模型、工具授权、取消和保存。运行 `cargo test --locked -j1` 验证取消、音频代次和传输失败行为。构建依赖见 [Cargo.toml](Cargo.toml)。

## 通用 Skill 回合

[skill.rs](src/skill.rs) 使用 Rig AgentBuilder 和 DynamicTool。C、JNI 等同步宿主向 `phub_rig_run` 传入下列 UTF-8 JSON 即可进入这个模式。其他模式不自动加载 Skill。

```json
{"mode":"skill","skill":"demo","prompt":"检查当前样本"}
```

调用方指定 ID 和任务。运行时按下表向同一会话的可信宿主发起 exchange。文件源可以是本次挂载的资源包、应用存储或宿主维护的目录。目录提供者应将 ID 映射到已授权的根目录，禁止符号链接逃逸。运行时不会自行扫描设备。Skill 不提供密钥、模型地址或可执行代码。

| 请求 | 宿主应答 |
|---|---|
| `{"op":"skill_read","skill":"demo","path":"SKILL.md"}` | `{"text":"---\nname: demo\n---\nRead references/guide.md."}` |
| `{"op":"tools_list","skill":"demo"}` | `{"tools":[{"name":"measure","description":"Measure sample","inputSchema":{"type":"object"}}]}` |
| `{"op":"model","body":{…}}` | 宿主选择实际模型、添加鉴权，返回 Chat Completions 结果，包括模型产生的 tool_calls |
| `{"op":"skill_read","skill":"demo","path":"references/guide.md"}` | 模型调用 skill_reference 时按需提供同一个包的 Markdown |
| `{"op":"tool","skill":"demo","name":"measure","args":{}}` | 宿主复核当前权限和具体参数，执行后返回 `{"result":42}` |

Rig 将工具结果加入下一轮模型输入，结束时返回 `{"text":"…"}`。Skill 与用户问题按 user 消息传入。只识别顶层单个未加引号的 name 字段，须与 ID 相等。ID 和工具名限 1 到 64 个英文字母、数字、短横线或下划线。每个文件最多 64 KiB，引用只支持 references 下按上述字符命名的 Markdown。最多 16 个宿主工具，另保留 skill_reference。每次运行最多向宿主派发 8 次工具调用，Rig 的 max_turns 为 5。单条 exchange 上限 512 KiB。注册方必须校验每个工具的实际输入，工具描述及 schema 不承担授权。

[异步适配器](src/skill_session.rs) 供不能同步返回 I/O 的前端使用。[Dart](../../flutter/lib/host/services/rig_skill.dart) 的 runRigSkill 直接经 dart:ffi 调用 phub_skill_start、phub_skill_step、phub_skill_free。每个句柄独占一个 Rig 回合，首次 step 传空输入，后续传上次事件的应答，收到 done 或中途退出均须释放句柄。网络等待发生在宿主侧，工作线程不保存 Dart 指针。测试覆盖并发文件源、授权工具、拒绝越界和提前释放。

### 小程序和游戏

新接入使用 [Rig Agent v3](AGENT.md)。四端 Lynx、Android Godot 和 Dart 共用独立的 RigService，按账号和应用保存 Skill。调用方可拿到事件、正文和资产 ID，也能注册自己的工具。接入、权限、取消、限制和验收记录见链接。

### 旧版工作室协议

[Lynx SDK](../../../sdk/miniapp/src/rig-skill.ts) 支持进入应用时 authorizeRig()，授权后可用 runRigSkill(skill, prompt) 发起文本任务，或增加第三个参数 imageEdit 开启选图和编辑。skill 的数据形状为 `{id,files:{"SKILL.md":text,"references/guide.md":ref}}`。可选的 rigSkills() 通过既有原生 storage 接口读写、列出、删除或运行按账号和应用保存的包。写入仅由调用方执行，模型没有修改 Skill 的权限。[Android Godot](../../../sdk/godot/phub.gd) 使用 authorize_rig、run_rig_skill、rig_status。

Lynx 和 Godot 的任务帧有 64 KiB 上限，单包最多 32 个文件。进入宿主页后需主动点击运行。选择照片后宿主才注册 inspect_image，模型实际调用才读取该照片，同次请求重复调用复用观察结果。只有文字任务时不开放读图。生图仍为手动操作。Android 和 iOS 返回完成状态，macOS 和 Windows 返回打开状态，模型正文和图片留在宿主。现有页面 MCP 和其他业务 Agent 不会自动获得新权限。

## 图片工作室

此页面只由调用方的有效请求打开。分析与编辑要求由调用方传入，宿主不提供业务预设。

Flutter 的 [构建钩子](../../flutter/hook/build.dart) 通过 Cargo 构建 phub_rig_runtime 动态库。本地和 CI 通过 [rust-toolchain.toml](../../../rust-toolchain.toml) 固定使用 Rust 1.101.0，Cargo.toml 中的最低兼容版本仍为 1.97.1。在仓库中运行 `rustup toolchain install`，再用 `rustup target add <目标三元组>` 安装所需的标准库。

[Dart 接口](../../flutter/lib/host/services/rig_image.dart) 在工作 isolate 中通过 dart:ffi 直接调用 `phub_rig_image`。调用者持有两个互不重叠的缓冲区。输入为 UTF-8 JSON，最大 8 MiB，字段为 version（1）、operation（analyze 或 edit）、model、prompt 和 png（Base64）。成功时返回写入的字节数，输入无效或容量不足时返回 -1。此同步函数只构造请求，不接受凭据、路径或服务器 URL。

- analyze 生成包含图文的消息，发送到 chat/completions。
- edit 使用 Rig 的 ImageGenerationRequestBuilder 保留参考图，Dart 将 image 还原为 PNG 文件字段，和其他字段一起通过 multipart 发送到 images/edits。
- 新版 Rig 调用在进入应用时授权，不带 Skill 的旧版图片接口仍在发送前确认。Android 已登录的小程序通过宿主携带凭据发送，其他情况使用本次输入的 HTTPS 兼容接口。工作室旧协议只回传状态。Agent v3 另提供按资产 ID 读取和预览的接口。

## 宿主集成

- Flutter 角色聊天通过 [Dart FFI](../../flutter/lib/host/services/rig_skill.dart) 调用 `phub_skill_start/step/free`。四端的动态库由 [构建钩子](../../flutter/hook/build.dart) 打包。
- Android 的 [JNI 适配器](jni.cpp) 只负责调用和回调，运行时加载 Flutter 打包的同一份 `libphub_rig_runtime.so`，游戏进程无需创建 Flutter 引擎。Gradle 默认用 CMake 编译适配器。需要显式指定 `phubRigRoot` 的构建在 Linux 配置 NDK 27 的 `ANDROID_NDK_HOME`，运行 `bash android.sh`，传入 `out/jniLibs` 的绝对路径。两种方式都要打包 Flutter 原生资产。
- macOS 的 [PHubRig 子进程](mac-chat.mm) 保留独立网络请求、测速和授权计分。普通角色聊天由 Flutter 调用 Rust，游戏从宿主进程调用 Rig 动态库。模型文件可通过原生下载器或系统文件选择器安装并核验大小和 SHA-256，也可在验收包中预装。
- macOS 轻量包传入 `PHUB_CLIENT_PLIST` 或启用 `PHUB_VIDEO_PREP=YES` 后，打包脚本会在没有完整 `PHubRig` 时编译并签名 `PHubRigCloud`。它只处理云端或自定义 API 对话，拒绝本地文件、测速、游戏动作和计分请求。模型安装与本地推理仍需要完整的 `PHUB_RIG=1` 构建。
- 轻量包优先复用 `PHUB_RIG_LIB` 或 `PHUB_VIDEO_RIG_LIB` 指定的 arm64 静态库。未指定时用本机 Cargo 按锁文件构建，Rust 版本须满足 Cargo.toml。在本目录运行 `bash tests/macos/check.sh --cloud-only` 验证沙盒内的文字和图片流以及本地请求拦截，无需模型权重。
- [独立验收入口](tests/probe/mac.mm)仅用于 `PHUB_RIG_PROBE=1` 构建的 PHubLynxRig。调试计分工具、验收通道与麦克风脚本不参与普通聊天。

## 云端聊天

角色聊天和游戏的 PHub 云端、自定义 API 共享 [phub_provider](src/provider.rs)。Rust 校验模型路由，组装本轮消息，解析 JSON、SSE 和 HTTP 错误。普通聊天由 [Dart](../../flutter/lib/host/services/role_transport.dart) 使用当前账号授权的 HTTPS 地址和模型密钥发起请求。游戏由各平台网络适配器负责凭据、代理及连接取消。账号令牌、密钥和地址均不传入模型协议、游戏脚本或工具。只在云端模型拒绝密钥时允许刷新一次，限流、服务故障和不完整的流均不切换模型。

历史记录只带上用户和角色的文字。远程请求由 Rust 将本轮 JPEG 与文字组装为多模态消息。本地请求由 Dart 将校验后的 JPEG 转为 RGB，Rust 通过 mtmd 处理图片。游戏和普通聊天均由 Rust 直接调用 llama.cpp。

## 可选的 SearXNG 搜索

Android、iOS、macOS 和 Windows 宿主共用 [search 模式](src/search.rs)。宿主按当前账号读取开关和 HTTPS 地址，在生成回复前调用一次。Rig 从用户明确发起的搜索或宿主选择的标题提取短查询，只通过 web_search 回调交给宿主。回调不接收模型密钥、聊天历史、图片、语音或游戏状态。请求遵循宿主网络设置，不跟随重定向，结果限制为 256 KiB。Android 和 Apple 设置 3 秒请求时限，Windows 对 WinHTTP 各阶段设置 3 秒超时。

搜索结果是当前回合的参考资料。聊天可输入「搜索 关键词」或「/search 关键词」，最多使用三条结果。备课与自动陪看复用标题匹配的单条结果。游戏与实时建议读取应用标题的简短背景，继续沿用原有的授权、上下文预算和动作校验。模型没有任意联网权限。关闭开关后不会再创建检索请求，已经发送至模型的历史资料无法撤回。运行 cargo test --locked --test bridge 检查查询边界、备课和陪看输入。

从自定义 API 页按账号设置 HTTPS 地址，默认关闭。更新搜索配置后旧缓存失效。Android 使用 RigTurn。iOS 和 macOS 从应用包内的 Rig 库调用 phub_rig_run，搜索不依赖离线语音识别。Windows 的 [RigSearch](../../flutter/windows/helpers/business/rig_search.inc) 使用原生代理设置，通过独立的无凭据请求访问搜索服务。聊天历史保留用户原始问题。

## 四端 Agent 调用路径

四端普通角色聊天共用 [RoleChatTurn](../../flutter/lib/host/services/role_chat.dart)。

1. Flutter 通过 [ChatStore](../../flutter/lib/host/services/chat_store.dart) 按账号、角色和会话读取 Rust SQLite。新会话由 Dart 生成随机 ID。普通角色聊天不再访问旧版原生记录、图片或录音，旧文件保留。
2. `roleData` 返回角色卡、用户修改、授权经历、搜索配置和当前附件。Dart 优先使用修改过的提示词和场景，内置小皮缺少提示词时读取随包角色卡。开场白只用于首轮。历史最多取 9 个完整问答对，连同本次提问不超过 24000 个 UTF-8 字节。搜索摘要、已确认的经历和词典示例作为参考资料随本轮问题传递。
3. Flutter 用 `dart:ffi` 调用 Rig。宿主注册表提供 `roleSystem`，Rig 加载内置 [role-chat](../../flutter/assets/role-chat/SKILL.md)，将角色上下文和 Skill 正文写入一条系统消息。普通应用 Skill 保持用户消息权限。
4. [RoleTransport](../../flutter/lib/host/services/role_transport.dart) 用 `modelAccess` 取得当前账号和引擎授权的连接信息，在 Dart 发送 HTTPS 请求，处理流式响应和取消。云端 401 仅重试一次。凭据不进入 Rig、聊天记录或工具事件。本地模型通过同一接口取得校验过的 GGUF 路径、模型类型和可选的视觉投影路径。[Dart](../../flutter/lib/host/services/local_model.dart) 只从随应用打包的库取得 `phub_llama_v2`。Rust 工作线程负责模板、分词、预填充、采样、取消和释放，Dart 按 UTF-8 流解码。
5. [ChatTranscript](../../flutter/lib/host/widgets/chat/transcript.dart) 通过 Flyer 的 `TextStreamMessage` 订阅当前回复，正文片段只刷新该气泡。完成后原地替换同一 ID 的消息，带有 Skill 或工具记录的回复使用 `CustomMessage`，结果按需展开。
6. Rig 完成且正文校验通过后，[Rust 存储](src/conversation.rs) 在单个事务里写入原问题、回答、图片、语音及可展示的调用步骤，重启后可以恢复。写入前核对会话的最后一条记录，防止并发更新覆盖新消息。数据库为应用私有目录下的 `role-chat-v1.sqlite3`，Android 使用 `noBackupFilesDir`。旧版应用不能读取新增记录。

询问时间或输入 `/time` 时，Flutter 发现进程内只读 MCP 工具 `local_time`。Rig 按本轮注册表调用工具，Dart 核对结果后直接显示并保存，不请求模型。这条路径尚未开放外部 MCP 地址或模型自主多轮选工具。

本地推理使用 [llama_api.h](llama_api.h) 暴露的版本化 C 函数表，复用平台已有的 llama.cpp、ggml 和可选 mtmd。修改接口时必须同时更新 Rust 声明及符号版本，并重新链接宿主。Android 运行 `bash build-llama.sh` 后再打包，不能复用不含该符号的旧 libphub_llm.so。iOS 启用本地模型时由 PHubRig.framework 导出，macOS 构建 libPHubLlama.dylib，Windows 链接到应用可执行文件。Flutter 的构建钩子独立编译 Rust 动态库。

Android 的独立小程序聊天仍由 RigChatProvider 处理。四端更新宿主时需同时更新 Rust 库与 `phub_llama_v2` 函数表。词典命中后的即时回复不需要模型。

| 场景 | Android | macOS | iOS | Windows |
| --- | --- | --- | --- | --- |
| Flutter 角色聊天的设备模型 | Rust → libphub_llm.so | Rust → libPHubLlama.dylib | Rust → PHubRig.framework | Rust → Runner 导出的 llama.cpp 函数表 |
| Godot 和 Lynx 陪玩、帮玩 | Lynx 调用 RigGame，Godot 经 GDExtension 和 Rust socket 交给主进程的 phub_game_run | PHGameAgent 调用 libPHubRig.dylib | PHGameAgent 调用 PHubRig.framework | GameRig 调用静态链接的 phub_game_run |
| 视频备课 | VideoPrepAgent 使用 video | VideoPreparation 使用 videoPreparation | 同 macOS | Preparation 使用 videoPreparation |
| 下载陪看 | RigWatchTurn | VideoPreparation.watch | 同 macOS | VideoWatch |
| 实时语音建议 | LiveFeed 经 RigTurn 使用 coach | MacLiveCoach 调用 libPHubRig.dylib | MacLiveCoach 调用 PHubRig.framework | CoachProtocol 静态链接 Rig |
| 语音代操作 | 单独授权的 LiveConnection 使用 voice，收到有效完成标识后再校验合法动作 | 未开放 | 未开放 | 未开放 |

逐帧备课共用 [video::run](src/video.rs) 和[选帧及解说规则](src/video_preparation.txt)。Android 由 Gradle 嵌入规则，沿用现有动态库的 `video` 输入格式。其他三端用 Rust 的 `include_str!` 嵌入，更新规则时需重建 Rig 静态库。Android 从 Kotlin 传入提示词和 `timeline: true`，其他三端从 [video_page::prepare](src/video_page.rs) 调用同一 Agent。四端使用 [video::finish](src/video.rs) 校验解说。Android 的 `videoTimeline` 仅在模型返回后读取当前段的帧锚点与切镜时间，不作为模型工具。未传 `timeline` 的调用方仍收到原始 `text`，旧库由 Java 处理原文。`videoPreparation` 入口未编入 Android。两条路径都由 [video_meta](src/video_meta.rs) 限定传给模型的页面背景字段与时间范围。Android 在线播放器只读已保存的备课资料。新分析由下载详情页发起。

Rig 的 local 模式代表宿主代为执行一次推理，也可用于已有授权的远端模型。服务端的角色决策与工具协议仍由服务端解释，Android 负责校验返回的动作、工具参数与授权。实时语音建议使用[共享策略](src/coach.rs)生成无操作工具的会话配置，根据完整的公开游戏状态判断是否提醒，并依据响应标识过滤迟到的音频和字幕。每次连接单独维护状态，打断立即清空播放。只有 Android 单独授权的语音代操作能消费有效完成标识。麦克风、WebSocket、密钥、模型文件及工具执行留在宿主。普通语音转写、语音合成、基准测试和直接的词典匹配没有模型 Agent 回合。

[静态检查](../../flutter/native/tests/check-business-methods.py)核对各入口对适配器的引用，无法验证动态调用顺序、库的链接或设备能力。

### 实时语音接入条件

Android 的 coach 模式和其他平台的 phub_rig_coach 接口调用同一个同步函数。宿主只回传该次连接上一步返回的状态，游戏只可更新经过校验的公开快照。120 秒前台会话内最多 60 次更新、6 次主动提醒、10 个不同响应。主动提醒最短间隔 9 秒。用户正在说话、服务端响应中或正在播放音频时只更新状态。

macOS 通过 macos.sh 从同一份静态库生成并签名 libPHubRig.dylib，iOS 通过 build-rig.sh 导出接口。Windows 的 PHubSeven 使用业务层链接的 Rig 静态库。旧库需要重新打包。麦克风授权和登录检查仍由宿主执行。

## 本地图片聊天

四端使用 [Android 固定版本](../../flutter/android/build-llama.sh)的 llama.cpp 与 `LLAMA_BUILD_MTMD=ON`。[清单生成器](../../flutter/native/voice/weight_manifest.py)从 [LocalFiles.kt](../../debug-verifier-overlay/LocalFiles.kt) 提取 Qwen、Huihui、MiniCPM5 和 PHub 陪玩 V2、V4 的固定版本。Qwen 和 Huihui 的投影文件不可混用。在 Flutter 的“对话模型”可分别下载或导入，原生按文件大小及 SHA-256 校验。[下载清单](../../flutter/native/voice/weights.inc)与 Android 的 URL、版本和摘要由静态检查核对。三端复用原生下载器，无需 Sherpa。启用视觉的构建首次下载时会连同缺少的投影一起下载。选择文件导入时主模型和投影分别导入。暂停后重新点击下载可从断点继续。校验成功前不会发布文件。权重在同一设备的各账号间共享，模型选择仍按账号保存。用户手动检查更新时，原生只获取 PHub 陪玩清单。共享校验逻辑限制来源、版本、摘要、文件大小和已知条目，追加新版本后仍可选用已安装版本。当前未做跨平台编译和设备验证。

- macOS 的 `LLAMA_LIB` 目录提供 `libmtmd.dylib` 时，打包脚本复制、签名并启用视觉支持。没有该库时保留文字路径。
- iOS 普通角色聊天需要已安装的 GGUF 模型。本地构建设置 `LLAMA_SRC` 和 `PHUB_IOS_LLAMA_LIB`，后者应包含 arm64 iPhoneOS 的 CPU 静态库 `libmtmd.a`、`libllama.a`、`libggml.a`、`libggml-base.a`、`libggml-cpu.a` 及所需的 `libvendor-*.a`。本地 GGUF 模型只有在自身投影安装后才能处理图片。
- Windows 的 CMake 目标静态链接 `mtmd`。Windows 和 macOS 可通过 `PHUB_RIG_GGUF` 和 `PHUB_RIG_MMPROJ` 预置文件。

图片仅用于当前轮本地推理。宿主保留方向并按比例缩小到长边最多 512 像素，重新编码的 JPEG 上限为 256 KiB。历史只传回图片标识，后续推理上下文只取文字。切换账号、撤销附件和清除会话均使对应的选择令牌失效。

游戏模型来自宿主的账号设置。宿主校验已安装文件和模型版本，游戏页面不能提供路径、摘要、模型地址或密钥。各端是否允许某种引擎取决于该功能的授权。选定本地模型后，失败不会转发到云端。

## 本地测速

macOS、iOS、Windows 使用同一份[测速代码](benchmark.h)，与 Android 的 LocalEngine.benchmark 共用采样器、固定提示词和 64 token 上限。模型文件校验、加载、预热不计时。首 token 延迟从开始处理提示词计起，生成速度按其余 token 数除以首尾 token 的时间差计算。不发送云端请求或写入对话。

macOS 通过 PHubRig 子进程处理独立的 benchmark 请求。iOS 使用 PHBenchmark。Windows 使用现有的模型校验和文件锁。三端支持停止测速，切换账号后不再显示旧账号的结果。

## Godot 和 Lynx 的陪玩与帮玩

游戏在 Flutter 页面销毁后仍可运行。Godot 的[扩展入口](src/gd_bridge.rs)、[Android 跨进程协议](src/gd_pipe.rs)和[各平台加载方式](../../flutter/native/godot/protocol.md)仅暴露受限的游戏消息。[游戏入口](src/game.rs) 接收受信宿主的同步请求，和 Flutter 角色聊天共用 [Rig 的 Skill 调度](src/skill.rs)和 [llama.cpp 执行器](src/llama.rs)。游戏进程只需要访问宿主的游戏接口。

1. 用户确认角色和授权范围。宿主保存页面、角色、引擎和授权状态，传入单调时钟。[Rust 会话](src/game_session.rs)通过 `phub_game_run` 的 `session` 操作管理在途请求、节流和有效期。宿主在同一串行队列私有保存返回的状态，每次只交回该页面的状态。游戏脚本不能读写状态、时钟和授权。反馈最短间隔 8 秒，单步操作不消费反馈次数。
2. 宿主只提交当次可见的事件、局面和候选。Rust 优先使用用户修改过的角色提示词，按任务载入 [陪玩](src/skills/game-companion.md) 或 [单步决策](src/skills/game-decision.md)。页面数据不能注册工具或指定引擎。账号、动作授权和历史不会从普通聊天自动继承。
3. 本地推理经 `phub_llama_v2` 调用 llama.cpp。Rust 将有效候选变成从 1 开始的编号，只把数量交给[采样器](../../flutter/android/app/src/main/cpp/llm_sampling.h)，再校验编号并映射回原 ID。模型不能提供新 ID。多席位复合候选只在持有该席权限的宿主中展开。
4. 使用在线或系统模型时，Rust 仅请求本轮绑定的宿主适配器。Android 已签名的席位和工具请求走[服务回合](src/skills/game-service.md)，只允许一次已绑定操作，原始参数、凭据和回执归宿主管理。服务回合不能切换为通用模型请求。
5. 每次 `begin` 返回回合编号和截止时间。显示回复前，宿主用当前前台授权和编号调用 `finish`，退出、失焦和撤权时用 `cancel` 使回合失效。Godot 的 `publish`、`consume`、`resume` 使用独立的公开快照，暂停帧只允许一次合法动作。TTS 继续由现有宿主处理。

Android 更改采样表后先执行 `bash build-llama.sh`，再构建宿主和测试包。真机命令见 [Android 说明](../../flutter/android/README.md)。

## macOS 构建

在已装目标标准库的构建机执行 `cargo build --locked -j1 --target aarch64-apple-darwin`。将产出的 `libphub_rig_runtime.a` 放入本目录的 `out/`，或设置 `PHUB_RIG_LIB` 指向该库。设置以下变量后，沿已有 Flutter 入口打包。所有路径均使用绝对路径。

| 变量 | 用途 |
| --- | --- |
| LLAMA_SRC | 与 [Android 构建脚本](../../flutter/android/build-llama.sh)版本一致的 llama.cpp 源码 |
| LLAMA_LIB | Apple Silicon 动态库所在目录，包含 libllama、libggml、libggml-base、libggml-blas、libggml-cpu |
| PHUB_RIG | 设为 1 让 [embed.sh](../../flutter/native/embed.sh) 打包子进程 |
| PHUB_RIG_GGUF | 可选的 Qwen3.5-0.8B Q4_K_M 验收模型，打包时验证摘要 |

## macOS 授权读分

`PHubRig` 每个进程只处理一轮。计分与测速以外的本地文件请求和游戏动作会被拒绝。

用户授权后发送发行审核表指定的命令才能发起单次读取。Swift 和 Apple 原生模型桥使用同一份生成配置。Swift 调用方需提供临时 `scoreRead`，上下文必须为空，并且不得携带令牌或服务器地址。子进程使用 Rust Rig 的 `score` 模式，由本地模型读取工具定义并生成函数选择。语法只限定请求格式，工具名由模型选择。如果选择被拒绝、名称不匹配或参数非空，流程终止。

只有 Rig 实际发出的 `op=tool`、`name=score_get`、`args={}` 才会消费 Swift 授权。原生服务返回 `score` 和 `revision`，范围分别为 0 至 999 和 0 至 2147483647。Rig 将回执交给第二轮本地推理。辅助程序核对工具调用编号和回执，Swift 再核对最终纯数字答案。只发送最终结果，没有中间流式输出、网络后备或历史上下文。撤权和取消会停止本轮。

在真实的 macOS 登录会话中执行 `bash tests/macos/check.sh`。签名沙盒测试应用会从自身包内启动实际的 `PHubRig`，验证流式回归、旧动作入口拒绝、工具帧、回执范围、单次授权、撤权和取消。回执由测试程序提供，推理使用实际的本地模型。此测试需要设置 PHUB_RIG_GGUF。模型不进入版本库。
