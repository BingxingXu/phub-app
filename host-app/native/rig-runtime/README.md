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

- Android 使用 [JNI](jni.cpp)。在已配置 NDK 27、Android Rust 目标和依赖缓存的 Linux 机器上设置 `ANDROID_NDK_HOME`，运行 `bash android.sh`。Android Gradle 的 `phubRigRoot` 指向输出的 `out/jniLibs` 绝对路径。
- macOS 的 [MacRig.swift](../../flutter/macos/Runner/MacRig.swift) 对每次发送启动一个 [PHubRig 子进程](mac-chat.mm)，取消时终止进程并撤销网络请求。本地使用 llama.cpp。模型文件可通过原生下载器或系统文件选择器安装并核验大小和 SHA-256，也可在验收包中预装。
- macOS 轻量包传入 `PHUB_CLIENT_PLIST` 或启用 `PHUB_VIDEO_PREP=YES` 后，打包脚本会在没有完整 `PHubRig` 时编译并签名 `PHubRigCloud`。它只处理云端或自定义 API 对话，拒绝本地文件、测速、游戏动作和计分请求。模型安装与本地推理仍需要完整的 `PHUB_RIG=1` 构建。
- 轻量包优先复用 `PHUB_RIG_LIB` 或 `PHUB_VIDEO_RIG_LIB` 指定的 arm64 静态库。未指定时用本机 Cargo 按锁文件构建，Rust 版本须满足 Cargo.toml。在本目录运行 `bash tests/macos/check.sh --cloud-only` 验证沙盒内的文字和图片流以及本地请求拦截，无需模型权重。
- [独立验收入口](tests/probe/mac.mm)仅用于 `PHUB_RIG_PROBE=1` 构建的 PHubLynxRig。调试计分工具、验收通道与麦克风脚本不参与普通聊天。

## 云端聊天

Android、iOS、macOS 和 Windows 在登录后按需调用 Supabase 的 `newapi-credentials`，读取用户的模型地址与密钥。宿主直接调用 `/v1/chat/completions`。会话令牌与模型密钥都留在原生宿主，Rig 和 Flutter 不接收凭据。

当前轮可在 `stream` 或 `local` 模式附带 `imageBase64`。宿主先将图片压缩为 256 KiB 以内的 JPEG，Rig 组装 `text` 和 `image_url`。宿主核对回调里的文字和图片，再带上角色提示词与文字历史请求模型。设备本地视觉推理沿用原生图像输入。

## 可选的 SearXNG 搜索

Android、iOS、macOS 和 Windows 宿主共用 [search 模式](src/search.rs)。宿主按当前账号读取开关和 HTTPS 地址，在生成回复前调用一次。Rig 从用户明确发起的搜索或宿主选择的标题提取短查询，只通过 web_search 回调交给宿主。回调不接收模型密钥、聊天历史、图片、语音或游戏状态。请求遵循宿主网络设置，不跟随重定向，结果限制为 256 KiB。Android 和 Apple 设置 3 秒请求时限，Windows 对 WinHTTP 各阶段设置 3 秒超时。

搜索结果是当前回合的参考资料。聊天可输入「搜索 关键词」或「/search 关键词」，最多使用三条结果。备课与自动陪看复用标题匹配的单条结果。游戏与实时建议读取应用标题的简短背景，继续沿用原有的授权、上下文预算和动作校验。模型没有任意联网权限。关闭开关后不会再创建检索请求，已经发送至模型的历史资料无法撤回。运行 cargo test --locked --test bridge 检查查询边界、备课和陪看输入。

从自定义 API 页按账号设置 HTTPS 地址，默认关闭。更新搜索配置后旧缓存失效。Android 使用 RigTurn。iOS 和 macOS 从应用包内的 Rig 库调用 phub_rig_run，搜索不依赖离线语音识别。Windows 的 [RigSearch](../../flutter/windows/helpers/business/rig_search.inc) 使用原生代理设置，通过独立的无凭据请求访问搜索服务。聊天历史保留用户原始问题。

## 四端 Agent 调用路径

以下按生产源码记录。平台打包时需要同时更新宿主和 Rust 库。Android 未启用 PHUB_RIG 时，角色推理、游戏模型决策、语音连接和逐帧备课不可用。显式启用的词典即时回复无需模型。

| 场景 | Android | macOS | iOS | Windows |
| --- | --- | --- | --- | --- |
| 角色聊天 | BusinessChat 和小程序 HostChatService 经 RigChatProvider | MacRig 启动 PHubRig | PHRunLocal 调用模型适配器 | 本地 Generate，远程 RunHosted |
| 游戏 | RigGameExchange、RigSeatChoices 和 rigStructuredTurn | PHGameAgent 启动 PHubRig | PHGameAgent 调用 PHRunGame | RunGame 经 GameInference 调用 RunHosted |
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

三端使用 [Android 固定版本](../../flutter/android/build-llama.sh)的 llama.cpp 与 `LLAMA_BUILD_MTMD=ON`。[清单生成器](../../flutter/native/voice/weight_manifest.py)从 [LocalFiles.kt](../../debug-verifier-overlay/LocalFiles.kt) 提取 Qwen、Huihui、MiniCPM5 和 PHub 陪玩 V2、V4 的固定版本。Qwen 和 Huihui 的投影文件不可混用。在 Flutter 的“对话模型”可分别下载或导入，原生按文件大小及 SHA-256 校验。[下载清单](../../flutter/native/voice/weights.inc)与 Android 的 URL、版本和摘要由静态检查核对。三端复用原生下载器，无需 Sherpa。启用视觉的构建首次下载时会连同缺少的投影一起下载。选择文件导入时主模型和投影分别导入。暂停后重新点击下载可从断点继续。校验成功前不会发布文件。权重在同一设备的各账号间共享，模型选择仍按账号保存。用户手动检查更新时，原生只获取 PHub 陪玩清单。共享校验逻辑限制来源、版本、摘要、文件大小和已知条目，追加新版本后仍可选用已安装版本。当前未做跨平台编译和设备验证。

- macOS 的 `LLAMA_LIB` 目录提供 `libmtmd.dylib` 时，打包脚本复制、签名并启用视觉支持。没有该库时保留文字路径。
- iOS 默认沿用系统文字模型，安装 GGUF 后可从“对话模型”手动切换。可设置 `LLAMA_SRC` 和 `PHUB_IOS_LLAMA_LIB`，后者应包含 arm64 iPhoneOS 的 CPU 静态库 `libmtmd.a`、`libllama.a`、`libggml.a`、`libggml-base.a`、`libggml-cpu.a` 及所需的 `libvendor-*.a`。若选择系统模型，图片将使用标准 Qwen 及配套投影。本地 GGUF 模型只有在自身投影安装后才能处理图片。
- Windows 的 CMake 目标静态链接 `mtmd`。Windows 和 macOS 可通过 `PHUB_RIG_GGUF` 和 `PHUB_RIG_MMPROJ` 预置文件。

图片仅用于当前轮本地推理。宿主保留方向并按比例缩小到长边最多 512 像素，重新编码的 JPEG 上限为 256 KiB。历史只传回图片标识，后续推理上下文只取文字。切换账号、撤销附件和清除会话均使对应的选择令牌失效。

游戏决策沿用账号选择的本地 GGUF。系统模型或已移除的模型不可用于本地游戏，宿主会按目录顺序选择已安装的 GGUF。Apple 游戏窗口只接收原生模型 ID，在运行器内按固定目录解析，Windows 读取账号偏好。校验模型后才进入 Rig，页面不能提供路径、摘要或模型地址。动作候选和计分授权保持原有限制。

## 本地测速

macOS、iOS、Windows 使用同一份[测速代码](benchmark.h)，与 Android 的 LocalEngine.benchmark 共用采样器、固定提示词和 64 token 上限。模型文件校验、加载、预热不计时。首 token 延迟从开始处理提示词计起，生成速度按其余 token 数除以首尾 token 的时间差计算。不发送云端请求或写入对话。

macOS 通过 PHubRig 子进程处理独立的 benchmark 请求。iOS 使用 PHBenchmark，与聊天共用推理锁。Windows 使用现有的模型校验和文件锁。三端支持停止测速，切换账号后不再显示旧账号的结果。

## Android 本地决策

[席位适配器](../../debug-verifier-overlay/RigGameTurn.kt)把本席的合法动作和可选台词展开成从 1 开始的编号。Rig 的本地回调每次只允许原始提示词进入已授权的模型。经过游戏槽位时，SlotInference 传递候选数，原生 [llama.cpp 采样器](../../flutter/android/app/src/main/cpp/llm_sampling.h)据此生成只含编号的语法。候选内容无法注入语法。解析时仍会拒绝超界编号、多余字段和失效席位。普通聊天沿用原采样路径。

Android 需要用同一版本的 Kotlin 与 JNI 构建。更新后在 [Android 工程](../../flutter/android/README.md)执行 `bash build-llama.sh`，再执行 Gradle 构建。测试命令与整局回放见该工程的真机说明。

## macOS 构建

在已装目标标准库的构建机执行 `cargo build --locked -j1 --target aarch64-apple-darwin`。将产出的 `libphub_rig_runtime.a` 放入本目录的 `out/`，或设置 `PHUB_RIG_LIB` 指向该库。设置以下变量后，沿已有 Flutter 入口打包。所有路径均使用绝对路径。

| 变量 | 用途 |
| --- | --- |
| LLAMA_SRC | 与 [Android 构建脚本](../../flutter/android/build-llama.sh)版本一致的 llama.cpp 源码 |
| LLAMA_LIB | Apple Silicon 动态库所在目录，包含 libllama、libggml、libggml-base、libggml-blas、libggml-cpu |
| PHUB_RIG | 设为 1 让 [embed.sh](../../flutter/native/embed.sh) 打包子进程 |
| PHUB_RIG_GGUF | 可选的 Qwen3.5-0.8B Q4_K_M 验收模型，打包时验证摘要 |

## macOS 本地动作与授权读分

`PHubRig` 每个进程只处理一轮。原有聊天默认使用 `stream`，逐段返回 `delta`，随后返回 `done`。游戏可在含本地模型文件的请求里提供可选的 `actions` 数组，含 1 到 12 个唯一 ID，每个 ID 由 1 到 40 个英文字母、数字、下划线或连字符组成。llama.cpp 在采样时限制候选，最终文本必须精确匹配其中一个 ID。动作约束不开放给云端请求。

用户授权后发送发行审核表指定的命令才能发起单次读取。Swift 和 Apple 原生模型桥使用同一份生成配置。Swift 调用方需提供临时 `scoreRead`，上下文必须为空，并且不得携带令牌或服务器地址。子进程使用 Rust Rig 的 `score` 模式，由本地模型读取工具定义并生成函数选择。语法只限定请求格式，工具名由模型选择。如果选择被拒绝、名称不匹配或参数非空，流程终止。

只有 Rig 实际发出的 `op=tool`、`name=score_get`、`args={}` 才会消费 Swift 授权。原生服务返回 `score` 和 `revision`，范围分别为 0 至 999 和 0 至 2147483647。Rig 将回执交给第二轮本地推理。辅助程序核对工具调用编号和回执，Swift 再核对最终纯数字答案。只发送最终结果，没有中间流式输出、网络后备或历史上下文。撤权和取消会停止本轮。

在真实的 macOS 登录会话中执行 `bash tests/macos/check.sh`。签名沙盒测试应用会从自身包内启动实际的 `PHubRig`，验证流式回归、候选限制、工具帧、回执范围、单次授权、撤权和取消。回执由测试程序提供，推理使用实际的本地模型。此测试需要设置 PHUB_RIG_GGUF。模型不进入版本库。
