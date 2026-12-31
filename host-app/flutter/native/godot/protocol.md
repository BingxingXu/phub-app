# 内置 Godot 运行器

Windows 选配版本与 macOS 共用 PhubGame.gd。启动前检查模板、脚本、配置和 PCK 的摘要。只向子进程继承两条管道的指定端点。窗口可见、收到 4.4.1 绘制回调和首个合法公开状态后就绪。失焦时由脚本通知游戏暂停，恢复焦点后重新上报。接受带递增 seq、布尔 paused、候选动作数组 actions 的公开状态。其余字段需满足 AgentContext 的扁平快照限制。暂停时必须重复上一份公开内容和动作列表。只有已提交授权动作后，恢复帧才能直接发布变化后的局面。

iOS 15 及以上的 arm64 设备可以启用 [原生 libgodot](../../ios/README.md)。固定为 SwiftGodotKit 分支的 4.7.3-rc-swiftgodotkit.1。直接调用 C 接口，不引入 SwiftUI 封装。只接受从同一审核项目重打的文本脚本 PCK。原始 4.4.1 二进制脚本与此引擎不兼容。进程内共用一个引擎实例，关闭时重置场景、SDK、授权和队列。Windows 和 iOS 的真机显示、输入仍待验证。

## GDExtension 和进程边界

游戏调用 SDK。受信任的扩展将 `PhubRig.exchange` 注册到 ClassDB，接收单条公开状态、上下文和回执，空字符串取下一条命令。有效帧小于 64 KiB，拒绝换行拼接和非对象 JSON。游戏没有传模型路径、选择推理后端或执行任意宿主方法的入口。这里仅描述陪玩和帮玩，独立授权的 Rig v3 工具服务有自己的接口。

- Android 使用 APK 的 `assets/phub-rig.gdextension` 和 Flutter 打包的 `libphub_rig_runtime.so`。会话创建时通过 Binder 交接一端已连接的 socket。Rust 负责请求分帧、选择授权的后端、取消、回包和断线处理。每条连接同一时间只允许一个回合。Android 由 SDK 在场景暂停期间继续轮询下行队列。
- macOS 和 Windows 的父进程创建管道并传给游戏。Rust 读写命令、拆分消息和缓存半帧。游戏脚本不读写标准输入输出。macOS 共用外层 Frameworks 中签名的 libPHubRig.dylib，Windows 将签名审核范围内的 DLL 与扩展描述放在模板旁。
- iOS 由进程内 libgodot 注册 PHubRig.framework 的扩展入口，Rust 队列按会话清空，无需跨进程复制。

平台层保留窗口、用户确认、当前账号和页面是否仍有效的检查、远程服务适配及 TTS。宿主只对本次授权的角色与局面发起 `phub_game_run`，游戏不能自行授权。收到动作后仍需验证局面、候选和授权状态。

## macOS 独立窗口

Apple Silicon 构建从发行审核表选择一个离线包。独立启动器 `PHubGodot` 在子进程中运行 Godot 4.4.1 官方发布模板，OpenGL 独立窗口，帧率上限 60 FPS。未测实际帧率。

## 桥接边界

四端使用包内自动加载的 `Phub` SDK。SDK 直接通过 `PhubRig.exchange` 发送 `PHUB_PUBLISH` 和 `PHUB_AGENT`，在成功写入公开状态后发出 `published` 信号。macOS 和 Windows 通过 `PhubGame.gd` 加载扩展，iOS 由原生宿主注册扩展。三端的引导脚本依据 `application/run/main_scene` 启动包内场景，负责轮询下行队列、检查窗口与页面状态，并交给 SDK 处理暂停、恢复、动作和回执。启动脚本不注册 Godot 单例。只接受带新版 SDK 的审核包。

引导脚本将公开状态中除 publicStateVersion、seq、paused 和 actions 以外的字段通过包内 SDK 的 `agent_init`、`agent_update_context` 发送给原生启动器。原生端独立校验版本、请求序号、长度、字段和页面状态，按页保存最新完整快照。每条回执经专用管道返回，SDK 发出 `agent_result` 后才对上层确认成功。关闭 Godot 文件日志，原始上下文和回执均不转发给 Flutter。脚本和 PCK 在运行前分别校验 SHA-256，运行参数只接受审核表指定的游戏 ID。

Apple 两端的已审核游戏通过 `PHGameAgent` 调用 Rust 的 `phub_game_run`。在 macOS 使用非激活浮窗，在 iOS 游戏菜单选择“本局助手”。只有玩家确认后才会启用语音陪玩。陪玩按所选引擎使用本机模型、云端或自定义 API。系统模型仍限 iOS。模型路径、密钥和回复文本留在宿主内，游戏只能收到状态。撤权、退到后台、切换模型或离开页面会取消未完成的请求。

- `agent_emit` 只在本局已授权时提交事件，按 Rust 的规则返回 `accepted`、`inactive`、`busy` 或 `rate_limited`。静默事件只更新上下文。旧版游戏尚未显式发送事件时，可以从得分和观测生成反馈。V2 只对明确提交的事件作出回应。
- 公开状态 V2 支持最多 12 个不同动作。每项只有 `id` 和 `label`。ID 限 1 至 40 个英文字母、数字、连字符或下划线，标签最多 50 个字符。有候选时必须提供非空 `observation`。
- “帮玩一步”需要单独确认，只能使用本机模型。宿主先发 `pause`，等待内容和候选完全相同且序号恰好加一的暂停帧。模型返回的 ID 通过二次校验后，宿主发送 `{"type":"act","seq":N,"id":"…"}` 和 `resume`。SDK 仅在恢复时应用一次。等待暂停超时、局面已变或模型失败时不提交动作。

独立运行的无账号测试进程没有授权入口，事件仍返回 `inactive`。协议仅对受信内容开放。

## 宿主协议

按 UTF-8 行通信。输入支持 `focus`、`pause`、`resume`、`close`。窗口失焦和手动暂停分别记录，两个条件都解除才恢复。SDK 真实暂停场景树并在恢复时恢复原暂停状态。重复暂停不会重复通知。EOF 或关闭指令销毁该页和游戏进程。窗口激活受 macOS 前台切换策略限制。

| 启动器输出 | 条件 |
| --- | --- |
| `PHUB bridge orbitStatus` | 收到官方版本标记及首个符合规则的场景状态 |
| `PHUB published` | 通过检查的公开状态，字段值保留在子进程内 |
| `PHUB firstScreen` | 已有初始状态且检测到可见窗口，未校验窗口像素 |
| `PHUB contextReady`、`PHUB contextUpdated` | SDK 回执确认初始化或完整快照写入 |
| `PHUB contextPaused`、`PHUB contextResumed` | 游戏响应暂停或恢复信号并重新发布状态。暂停时清空快照和待确认请求，恢复时重新上报 |
| `PHUB progress FRAME` | 只允许百分比 `p0` 至 `p100`、成对整数如 `r2/12` 或清空 `c`。不改变公开状态、快照或访问时间 |
| `PHUB contextClosed` | 已就绪页面销毁，清空配置和快照 |
| `PHUB error CODE` | 摘要不符、启动失败、窗口或状态超时、引擎异常退出等 |

## 最近使用进度

SDK 在首个有效公开状态后通过同一扩展发送 `setRecentProgress`。消息沿用请求序号、前台状态、并发上限与回执检查。macOS 向主进程传递校验后的数字，Windows 在运行器内部消费最新进度，iOS 通过当前页面回调交给同一套访问记录逻辑。游戏不能指定记录所属账号和应用。

在 Mac 上运行 `python3 progress_test.py /path/to/Godot`，传入 4.4.1 编辑器可执行文件。脚本在临时目录生成独立场景，使用当前 SDK 和引导脚本验证百分比、分数形式、清空和回执。该测试不需要已发布的 PCK。

## 构建与验证

在本目录使用本地缓存 `out/macos.zip`，也可通过 `PHUB_GODOT_MAC_ZIP` 指定相同的官方模板。缺少缓存时，单独执行 `bash prepare.sh` 会下载约 1.2 GB 的完整导出模板，并按[官方 SHA512-SUMS](https://github.com/godotengine/godot-builds/releases/download/4.4.1-stable/SHA512-SUMS.txt)校验。默认读取本工作区 Android 样例包，可用 `PHUB_GODOT_PACK` 指向摘要相同的副本。以下验证只读取本地文件。

```sh
python3 check.py
python3 headless.py
bash embed.sh out/Check.app
helper='out/Check.app/Contents/Helpers/PHub Godot.app'
codesign --force --sign - --entitlements Test.entitlements "$helper"
codesign --verify --deep --strict "$helper"
python3 smoke.py "$helper" --windows
```

- `check.py` 校验原包及三类篡改拒绝。
- 可用 `PHUB_TEST_EDITOR=/path/to/Godot python3 headless.py` 单独验证 4.4.1 编辑器、嵌套扩展路径及原包。默认 `headless.py` 使用共享 `context-v1.json` 夹具和真实发布模板，加载测试专用的引导子类。通过 `InputEventScreenTouch` 验证暂停时点击无效、更新返回 `closed`、恢复后完整一局和重开、SDK 回执、无陪玩时事件返回 `inactive`。测试脚本不随产品打包。
- 最后三行仅用于独立沙盒测试。实际发布由上层签名宿主和嵌套应用。`smoke.py` 验证真实窗口、上下文、暂停、恢复、EOF、重开和显式关闭。`--windows` 额外启动两个独立窗口验证失焦和重新聚焦，执行期间请勿切换前台应用。
