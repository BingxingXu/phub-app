# 内置 Godot 运行器

Windows 选配版本与 macOS 共用 PhubGame.gd。启动前检查模板、脚本、配置和 PCK 的摘要。只向子进程继承两条管道的指定端点。窗口可见、收到 4.4.1 绘制回调和首个合法公开状态后就绪。失焦时由脚本通知游戏暂停，恢复焦点后重新上报。接受带递增 seq、布尔 paused、空 actions 的公开状态。其余字段需满足 AgentContext 的扁平快照限制。暂停和恢复时只能重复上一份公开内容。

iOS 15 及以上可选单线程 WebAssembly 模板。WKWebView 从应用包离线读取引擎、引导脚本和原始 PCK。Orbit.gd 通过 JavaScriptBridge 上报绘制、公开状态和上下文，原生控制器负责校验和任务生命周期。Windows 和 iOS 已检查相关目标代码编译，仍待设备验证，绘制回调不保证屏幕上可见的像素内容。

## macOS 独立窗口

Apple Silicon 构建从发行审核表选择一个离线包。独立启动器 `PHubGodot` 在子进程中运行 Godot 4.4.1 官方发布模板，OpenGL 独立窗口，帧率上限 60 FPS。未测实际帧率。

## 桥接边界

Android 的原始 PCK 已包含 `Phub` 自动加载脚本和游戏场景。场景调用 `Phub.publish`，订阅暂停和恢复，未自行调用 `agent_init`。macOS 保持原 PCK 和引擎源码不变，随嵌套应用另签一个固定引导脚本 `PhubGame.gd`。它在自动加载前用 `Engine.register_singleton` 注册同名对象，再依据 `application/run/main_scene` 启动包内场景。实现沿用现有 SDK 的 `publish`、`host_event`、`agent_context_v1` 和 `agent_context` 接口，无需 Android JNI 或外置 GDExtension。

引导脚本将公开状态中除 publicStateVersion、seq、paused 和 actions 以外的字段通过包内 SDK 的 `agent_init`、`agent_update_context` 发送给原生启动器。原生端独立校验版本、请求序号、长度、字段和页面状态，按页保存最新完整快照。每条回执经专用管道返回，SDK 发出 `agent_result` 后才对上层确认成功。关闭 Godot 文件日志，原始上下文和回执均不转发给 Flutter。脚本和 PCK 在运行前分别校验 SHA-256，运行参数只接受审核表指定的游戏 ID。

此样例没有可授权动作，也没有连接角色、Rig 或云服务。合法 `agent_emit` 返回 `inactive`。未实现主动拉取上下文、动作授权、跨账号存档、外部游戏和任意脚本隔离。协议仅对本受信内容开放。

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

`recent_progress_v1` 允许 SDK 在首个有效公开状态后发送 `setRecentProgress`。消息沿用请求序号、前台状态、并发上限与回执检查。macOS 向主进程传递校验后的数字，Windows 在运行器内部消费最新进度，iOS 通过当前页面回调交给同一套访问记录逻辑。游戏不能指定记录所属账号和应用。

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
- `headless.py` 使用共享 `context-v1.json` 夹具和真实发布模板，加载测试专用的引导子类。通过 `InputEventScreenTouch` 验证暂停时点击无效、更新返回 `closed`、恢复后完整一局和重开、SDK 回执、无陪玩时事件返回 `inactive`。测试脚本不随产品打包。
- 最后三行仅用于独立沙盒测试。实际发布由上层签名宿主和嵌套应用。`smoke.py` 验证真实窗口、上下文、暂停、恢复、EOF、重开和显式关闭。`--windows` 额外启动两个独立窗口验证失焦和重新聚焦，执行期间请勿切换前台应用。
