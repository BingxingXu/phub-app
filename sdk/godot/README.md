# Android Godot Native 小游戏

宿主使用 Godot 4.4.1 stable Android AAR。工作台的「应用」页列出 APK 中 `assets/godot/<id>.pck`，id 由小写字母、数字、短横线或下划线组成，首位为字母或数字，最多 64 位。空目录不会生成入口。发布时只放审核过的包，保留游戏需要的授权文件。

新包携带本目录的 `phub.gd`，由宿主加载签名的 Rust GDExtension。游戏无需携带动态库或扩展描述。通过 `Phub.publish_state`、`Phub.agent_init` 和 `Phub.agent_update_context` 发送公开状态，监听 `Phub.action` 收取已确认的动作。游戏包必须更新 SDK。Android 的 PhubGame 单例只提供窗口、角色避让区域和图像工作室等平台能力。[运行器说明](../../host-app/flutter/native/godot/protocol.md)列出四端的加载和通信方式。

每次打开和重新加载都在同一 APK 的私有 `:godot` 进程启动引擎。主进程管理会话和本地模型，退出时回收游戏进程。用户存档按账号摘要及游戏 id 分目录。两个进程共享 Android UID，目录分开和单步授权都不能隔离恶意脚本。从 Workbench 下载的 PCK 会在启动前校验摘要并提示脚本风险。未限制发布者，校验不保证脚本安全，请仅打开可信来源的游戏。

## 接入现有项目

1. 使用与宿主版本一致的 Godot 编辑器，按 Android 预设导出资源包。未接入 SDK 的游戏可以运行，菜单弹窗内的暂停、事件反馈和代玩需要下面的脚本。
2. 将本目录的 `phub.gd` 注册为名为 `Phub` 的 Autoload，放在游戏适配器之前。游戏适配器在启动、阶段切换、得分和收到 `Phub.paused` 时调用 `Phub.publish(phase, score, observation, actions)`。首次发布在场景就绪后执行。阶段为 menu、playing 或 end，得分传整数。局面只包含可公开的信息。候选为最多 12 个含唯一 id 和 label 的字典，没有可执行操作时传空数组。id 使用 1 至 40 个英文字母、数字、短横线或下划线，标签最多 50 字。完整状态不超过 16 KiB。
3. 监听 `Phub.action`，仅将已知 id 映射到游戏动作。脚本进入菜单时保存原暂停状态，恢复时再执行用户授权的选择。始终运行的节点需自行处理暂停。未连接 Android 宿主时可以留在编辑器运行。
4. 从 Workbench 分发时，将单个未加密的 PCK 和可选的 agent.json 放在 ZIP 根目录，在「新建项目 → 小游戏 → 导入 ZIP」中上传，构建后选择发布范围。单文件上限 8 MiB，解压后合计上限 32 MiB。
5. 如需内置测试游戏，将 PCK 放在构建机指定资源根的 godot 子目录，向 Gradle 传入 `-PphubGodotAssets=/absolute/path/to/assets`。整个资源根会被合入 APK，不要放入源工程、模型、密钥或无关文件。

## 无计分游戏与最近使用

新游戏可以用 `Phub.publish_state({"weather":"rain","lit":false})` 发布公开状态，无需声明阶段或分数。它返回是否已把状态交给扩展。未加载 PhubRig 时返回 false。`Phub.publish` 与 `Phub.publish_state` 共享同一扩展通道。游戏在暂停和恢复时重发当前状态，保持内容一致。桌面和 iOS 的审核包须设置 `application/run/main_scene`，指向包内的 .tscn 或 .scn 场景。

状态是非空扁平字典，沿用上下文的 20 个键、键长 32、字符串值长 128、紧凑 JSON 长 1024 的码点上限。保留 `publicStateVersion`、`seq`、`paused` 和 `actions`。提供动作时传入第二个参数作为候选列表，同时提供非空字符串 `observation`。代选仍需暂停确认。新版状态不会自动生成得分提示或结局评论。

四端最近使用进度与上述公开状态分别上报。桌面和 iOS 在首个有效公开状态之后接收进度。调用 `Phub.set_recent_progress({"current":4,"total":12})`、`Phub.set_recent_progress({"percent":47})` 或 `Phub.set_recent_progress({"clear":true})`。通过 `agent_result` 接收请求结果。扩展不可用时返回 `unsupported`。详见[通用进度约定](../recent-progress.md)。

## 响应式布局与陪玩浮层

用 `Phub.get_system_info()` 获取初始信息，监听 `Phub.window_resized(info)` 获取窗口、安全区和立绘位置变化。返回值含 platform、device_type、pixel_ratio、orientation、input_type、window_width、window_height、safe_area 和 companion_rect。后两个字段是与触摸事件同坐标系的逻辑 Rect2，无需再乘像素比。旧宿主默认使用完整视口和空立绘矩形。调用 `Phub.enable_auto_rotation()` 可选择跟随系统方向设置。

游戏按安全区排版，将可放置立绘的空白区域传给 `Phub.set_companion_areas(areas)`。每次传入最多 8 个 Rect2，SDK 裁剪至安全区并归一化。传空数组解除约束。旧宿主或无效输入返回 false。立绘可拖动，松手后宿主在最近的区域内按比例放置。仅立绘移动时不要重排或取消游戏手势。

```gdscript
func _ready():
    Phub.window_resized.connect(relayout)
    Phub.enable_auto_rotation()
    relayout(Phub.get_system_info())

func relayout(info):
    if layout.area == info.safe_area:
        return
    layout.update(info.safe_area)
    Phub.set_companion_areas(layout.zones)
```

## 应用上下文与事件

Autoload 提供 `Phub.agent_init(config)`、`Phub.agent_update_context(snapshot)` 和 `Phub.agent_emit(event, options)`，三者立即返回本页的整数请求 id。连接 `Phub.agent_result(id, status)` 接收异步回执。`Phub.agent_supports_context()` 可用于能力检测，未加载 PhubRig 的环境返回 false。

```gdscript
func _ready():
    if Phub.agent_supports_context():
        Phub.agent_result.connect(_on_agent_result)
        Phub.agent_init({"version": 1, "description": "迷宫逃脱", "rules": "解开门锁过关"})
        Phub.agent_update_context({"关卡": 1, "剩余生命": 3})

func on_level_ended(level: int, hp: int):
    if Phub.agent_supports_context():
        Phub.agent_emit("本关结束", {"context": {"关卡": level, "剩余生命": hp}})

func _on_agent_result(id: int, status: String):
    print(id, " ", status)
```

- 随 PCK 同级的 `agent.json` 可以提供 version 为 1 的静态配置，支持 description、rules、instructions。APK 内置包的可选配置文件为 `assets/godot/<id>.agent.json`。`agent_init` 以静态配置为底按字段覆盖，不会开启陪玩或发起推理。
- `agent_update_context` 用完整快照替换旧快照，`{}` 清空，换局时调用。快照最多 20 个键，值只允许字符串、布尔值和有限数字；配置及快照均受 Host 的大小限制。
- `agent_emit` 传事件字符串，可用 `{"silent": true}` 静默记录，或附 `context` 一并更新快照。`agent_init` 和 `agent_update_context` 成功回执为 `ok`；事件回执为 `stored`、`accepted`、`inactive`、`busy` 或 `rate_limited`。成功受理不代表模型已完成回复。错误回执为 `unsupported`、`invalid_argument`、`too_large`、`closed` 或 `timeout`。不要自动重试已跳过的事件。
- 首次有效更新快照或发出事件后，普通陪玩使用新事件通道。建议在首次 `Phub.publish` 前同步快照，避免旧事件重复触发。本地分数及暂停确认继续依赖 `Phub.publish`。代玩仅使用当前 seq、observation 和 actions。
- 页面隐藏时新请求返回 `closed`，旧回执失效。监听 `Phub.resumed`，恢复时提交新快照。回执只含请求 id 与状态，游戏脚本不接收角色资料或回复。角色选择、开关及本地模型推理仍由宿主管理。

Android Debug 支持实验能力 `agentContextPullV1`。调用 `var stop = Phub.agent_on_get_context(func(): return {"hp": player.hp})` 注册同步快照函数。离开场景时调用 `stop.call()` 注销。每页只保留最后一次注册，旧注销函数不影响新注册。普通陪玩获准且事件没有快照时，宿主最多等 150 ms，失败就用当前有效缓存。拉取不会改变代玩观察、暂停确认或已缓存的快照。不支持调试拉取的环境跳过注册，请继续主动推送。

SDK 的消息帧、回执及暂停时序可用桌面 Godot 的 headless 模式验证。在 phub-app 根目录执行以下命令。

```sh
project=$(mktemp -d)
cp sdk/godot/{phub.gd,phub_test.gd} "$project/"
printf 'config_version=5\n[application]\nconfig/name="Phub SDK Test"\n' > "$project/project.godot"
"$GODOT_EDITOR" --headless --path "$project" --script res://phub_test.gd
```

## 在已有示例上验收

使用 [abcnull 的 flappy-bird](https://github.com/abcnull/godot-mini-games-demo/tree/main/flappy-bird)，验收脚本只在临时副本增加适配器和竖屏缩放设置。执行前准备好 phub Android 工程的构建依赖。在 phub-app 根目录运行以下命令。

```sh
assets=$(mktemp -d)
bash sdk/godot/export-acceptance.sh "$GODOT_EDITOR" "$DEMO_ROOT/flappy-bird" "$assets"
cd host-app/flutter
flutter pub get
cd android
./gradlew -PminiGameSandbox -PphubGodotAssets="$assets" :app:assembleCommunityDebug :app:testCommunityDebugUnitTest
```

在 arm64 真机安装对应的 Community Debug 分包。测试包有独立的数据目录。先在「我的」准备本地模型，按需添加带立绘的角色和语音包。进入「应用 → Flappy bird」。

- 点左上角星形按钮，选角色并开启陪玩。优先使用选中且已就绪的本地模型，其次使用已下载的第一个模型。没有本地角色时提供小雨。未安装模型仍可手动玩，不会自动转到云端。
- 游戏每次得分时静默记录，结束时请求一次回应。检查结束得分、本地回复与 `Phub acceptance agent request` 回执。语音需另行启用。查看 Logcat 的 PhubLLM、PhubGodot、GameCompanion 和 godot，核对主进程推理和子进程执行。
- 点右上角菜单，验证立绘显示、隐藏、复位和暂停。选「代玩一次」，确认候选后执行一步。飞行中可以选择上飞或滑行。取消、退后台或局面变化后旧动作不得执行。
- 重新加载后检查主进程保留，游戏 PID 改变。退出账号并断网，用已下载的可用本地模型再验证一次陪玩和代玩。关闭游戏应回到应用页，游戏进程退出。默认构建不携带这个示例。

## 与 Lynx、WebView 共用的应用界面

[Flutter 应用页](../../host-app/flutter/lib/host/pages/apps_page.dart) 通过 [Android 原生目录](../../host-app/plugins/phub_runtime/android/src/main/kotlin/com/mydeepdesign/phub/HostCatalog.kt) 读取游戏信息。内置 PCK 和已下载应用共用卡片和玩法介绍。可在 PCK 同目录放置同名 JSON，支持 name、description、version、buildId。验收导出脚本会生成此文件，并使用 PCK 摘要作为构建标识。隐藏内置游戏入口保留资源和存档，可在已下载区恢复。

- `HostGameShell.kt` 统一挂载视口、角色立绘、顶部胶囊和系统栏，`HostGameMenu` 负责版本、技术详情和权限页之间的切换。打开子面板时继续暂停，关闭最后一层才恢复。Lynx 仍由原有权限会话管理授权。
- `HostMiniappActivity.kt` 从已校验的清单传入展示信息。Lynx 包可以自行绘制左侧按钮与实时比分，避免添加第二个同功能控件。WebView 与 Godot 在 `MiniGameActivity.kt` 共用左侧按钮和反馈、暂停与重载逻辑。WebView 继续尊重 game.json 的 showStatusBar，并保留 48 dp 顶部安全区。
- `HostGameCompanion.kt` 中的 GameViewport 统一处理竖屏消息预留区与横屏浮层。Godot 在引擎启动后再次同步沉浸模式，避免引擎初始化时重新显示系统栏。

## 检查旧包和重新导出的 SDK

在 phub-app 根目录执行以下命令。第一条清点已有 PCK，第二条用于检查新导出的开发包。

```sh
python3 tools/audit_godot_sdk.py old.pck
python3 tools/audit_godot_sdk.py --require-direct new.pck
```

工具只读 Godot 4.4 的独立 PCK 目录和根目录中的 `phub.gd` 或 `phub.gdc`。读取压缩脚本需要 libzstd。每行输出一个包的 SDK 摘要、Android 状态和事件通道标记 `direct`、任务通道标记 `task`。严格模式遇到未知 SDK、缺失任一通道或损坏的包会返回非零值。同一编辑器和相同导出选项下，可将可信样例的 `sdk` 值传给 `--sdk-sha256`，逐包匹配编译后的脚本。标记仅供排查，不能证明运行时已加载扩展，也不能用来授权。

重新导出时使用当前的 `sdk/godot/phub.gd`。在 Android 调试包中从 Flutter 首页「应用」打开游戏，先验证手动操作、公开状态和得分，再开启陪伴和「让角色操作」，检查动作确实改变了游戏，关闭后确认停止。退出重进应保留游戏进度，并要求重新授权操作。

新版宿主已删除旧版 Agent 入口。只含旧版 SDK 的已下载包需要更新。打包预览时，可在对应的 `assets/godot/<id>.json` 中填写市场清单相同的 `deviceOrientation`（`landscape` 或 `portrait`），用同样的启动方向检查触控和画面。主动启用自动旋转的游戏仍可在启动后切换方向。

## Rig Agent 真机验收

[接入说明](../../host-app/native/rig-runtime/AGENT.md)介绍了进入时授权、按 ID 存取 Skill 和注册应用工具的流程。使用 `Phub.rig_request` 发送 v3 命令，使用 `Phub.rig_wait` 处理任务进度和回调，工具参数必须在游戏内再次校验。

[独立验收场景](rig_acceptance.gd)只供开发调试。常规测试及打包不会自动访问模型。先在已登录的隔离客户端上确认设备空闲，再执行以下步骤。

1. 运行 `bash export-rig.sh /absolute/path/to/Godot /tmp/rig-assets`，得到 `godot/rig-probe.pck`。只将这个临时资源根传给调试 APK。使用 Godot 4.4.1。
2. Android 工程在已有社区调试配置中增加 `-PphubGodotAssets=/tmp/rig-assets`，构建同一变体的 `:app:assembleCommunityDebug` 和 `:app:assembleCommunityDebugAndroidTest`。在同一台设备安装两个 APK。
3. 将下方的 PACKAGE_NAME 换成已安装的隔离调试包名。测试仅启动已打包的受信任场景，等待退出。JUnit 结果只能证明启动和退出，需要同时检查画面及阶段日志。

```sh
adb shell am instrument -w -e rigProbe 1 \
  -e class com.mydeepdesign.phub.RigGodotDeviceTest \
  PACKAGE_NAME.test/androidx.test.runner.AndroidJUnitRunner
```

4. 同意当次授权后，确认界面显示 `Skill / MCP / cancel passed`。这一步检查上传、中文引用回读以及等待 MCP 初始化回调时的取消，不会请求模型。
5. 点击 Run 才会调用付费模型及生图工具。检查 palette 和 generate_image 的开始、结束事件，确认收到流式文本、图片字节并显示预览。仅检查自己启动的场景日志，例如 `adb logcat -s godot:I | grep RigProbe`。取消操作无法撤回上游已接收的请求。
6. 用宿主关闭按钮退出，检查引擎进程结束和屏幕方向恢复。删除此次不再使用的本地及构建机临时 APK。
