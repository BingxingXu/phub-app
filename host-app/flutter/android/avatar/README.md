# Avatar MiniService

## 接入范围

Avatar 是随宿主编译的原生、无设备 MiniService。由 HostServiceBroker.nativePage 注册，使用 ServiceBridgeHost、SessionHandle、HostServicePageScope 和已有的 v1 参数、结果与版本校验器。渲染需要宿主的 TextureView 和 EGL 线程。仅原生代码能传入页面容器。没有开放外部 JS、MCP 或意图入口，也不创建蓝牙连接、设备租约或隔离 JS worker。

- 服务 ID 为 `74e207ce-cac6-4e55-b582-c8648abc5cc9`，版本 1.0.0，API 版本 1。契约在 `app/src/main/assets/miniservices/avatar/api.json`。
- 仅主线程调用。openSession 创建随机会话，每个页面实例持有一个独立作用域。invoke 支持 getState、show、nod、reset、stop，均接收空对象，返回 visible、ready、scale。show 表示已挂载，第一帧后 ready 才为真。close 结束当前会话，closeScope 永久撤销页面能力。
- 只在前台挂载。退到后台、离开页面、关闭显示时移除视图，渲染线程按顺序释放模型和 EGL。返回页面新建会话。位置按可移动距离的比例保存，键按账号、页面类型和角色或应用 ID 区分。聊天只覆盖消息区，Lynx 层在标题栏下方，WebView 小游戏避开顶部操作区。
- 在对话或小程序的更多菜单、小游戏菜单切换显示或恢复默认位置。按下透明位置的手势归底层页面，点角色触发点头，单指拖动、两指缩放。缩放范围为基准大小的 55% 到 165%。

## 构建与资源

在 Linux 的 host-app/flutter/android 执行 prepare.sh。已准备其他依赖的目录只需补跑 `bash avatar/prepare.sh`。正常 Gradle 构建包含 Avatar，无需 avatarP0 属性。Android arm64 使用固定摘要的 Ayatsuri2D 0.6.6、C++ JNI 和 GLES2。其他 ABI 和无模型环境不创建角色。APK 检查命令见上级 README。

角色编辑页支持本地 ZIP 导入，市场安装支持随角色下载形象。旧版默认形象仍可从应用私有目录 `files/avatar/model.model3.json` 读取。要求标准 Moc、1 到 4 张纹理，支持可选 Physics 和 Expressions。只验证过单个模型，未覆盖所有混合与剪裁模式。正式包不包含模型。

调试时按 [P0 说明](../avatar-p0/README.md) 从 Rhaps 原始页面获取测试模型后单独运行 load.sh，即可在 communityDebug 中使用。只有 Debug 允许回退读取 files/avatar-p0。此模型的美术和绑定由 [Rhaps](https://rhapsperhaps.itch.io/free-slime-model) 创作，禁止将素材提交或随应用分发。

## 真机回归

安装匹配的调试包与测试 APK，设置 ANDROID_SERIAL 后执行下列命令。未装模型时三个渲染用例会跳过，应确认实际执行数量。测试在本地构造示例消息和临时验签结果，分别走 Compose 消息区、HostMiniappActivity 和 MiniGameActivity，不依赖线上账号。

```sh
adb shell am instrument -w -e class com.mydeepdesign.phub.AvatarServiceTest com.mydeepdesign.phub.community.test/androidx.test.runner.AndroidJUnitRunner
```

### 验证记录

OPD2510，Android API 36，communityDebug 1.1.0，arm64-v8a。AvatarServiceTest 的 4 项测试通过，覆盖错误作用域、版本与参数、已关闭会话、Compose 透明区点击、三个页面的拖动和双指缩放、后台回收与恢复。SessionServiceTest、GameViewportTest 和 ChatElementsTest 另有 20 项通过。手工从首页打开引路人新对话，确认角色显示、拖动以及设置菜单。Lynx 和 WebView 使用本机样例。未跑影游实机、其他机型或签名发布包。

## P2 SDK 与 Agent MCP

[游戏开发示例](../../../sdk/README.md) 中的两个入口共享 AvatarMount 当前会话。Lynx 通过已验证的 HostCapabilitySession 调用，MiniGame 使用原有主帧、来源、序号、会话校验和消息回执，页面隐藏或销毁后待处理请求会结束。游戏只能查询能力、播放动作和选择表情。

陪玩事件创建一次性的 AvatarAgentTurn，按模型实际表情和内置动作构造受限工具目录。宿主用 ServiceMcpServer 的 tools/list 生成可选项，模型在现有聊天请求内返回 reply 与可选的 calls。宿主校验当前回合后在本机执行 tools/call，结果不会被当作台词或交给游戏。没有外部监听端口。旧模型仍可返回普通文本。使用已授权的其他服务工具并从专用 tool-turn 接口获得答案时保留原流程，不再额外请求模型。

| MCP 工具 | 参数 | 结果 |
| --- | --- | --- |
| avatar_motion | name 从 nod、shake、tilt 中选择 | accepted 或冲突、参数无效、不可用 |
| avatar_expression | name 从当前模型可用表情及 neutral 中选择 | accepted 或冲突、参数无效、不可用 |

动态角色关闭、页面切换、会话更换、超过事件期限后旧回复不能驱动角色。Agent 不接触模型路径、用户布局或蓝牙授权。Android 端只执行白名单方法。SDK 向游戏提供的优先权与 MCP 的回合身份均由宿主判定。

在安装了对应 APK、测试包和 Rhaps 调试模型的 Mac 上，先在 sdk/miniapp 安装锁定依赖，再指定 ANDROID_SERIAL 并执行 `bash avatar/test-sdk.sh`。脚本临时构建真实 Lynx SDK 测试页，WebView 用例使用内置的 MiniGame SDK。使用固定模型响应验证 MCP 工具选择、过期、重复、隐藏恢复与优先级。这组用例不连接云端模型。

## P3 对话与语音

聊天页在角色可见且首帧就绪时，给本轮模型请求的场景追加动作和表情选项。场景长度不足以容纳指令时保留原始场景。模型可在回复开头输出 `[avatar:tilt,surprised]`，任一项填 `none` 可跳过。普通文本照常显示。ChatAvatarReply 只解析开头的标记，在流式显示、朗读和保存前去掉标记。宿主只允许将两个选项映射为 avatar_motion 和 avatar_expression，使用当前页面的 AvatarAgentTurn 和 MCP 参数校验。过期、取消、页面已切换或已使用的回合不能再次执行。用户消息本身不作为调用解析。

自动朗读和消息重播共用播放进度。离线语音按 AudioTrack 播放头对 25 毫秒的单声道 PCM 求均方根，驱动 ParamMouthOpenY。静音和停止时闭嘴。系统网络语音只提供开始和结束事件，在播放期间模拟开合。模型需要绑定 ParamMouthOpenY。

在装有调试角色、LtVox 和已校验的 Q4_K_M.gguf 的平板上安装 Community Debug 和对应测试包。以下测试显式启用本地推理，测试消息结束后清理。只有额外传入 `-e selectLocal true` 才会切换并保留设备上的离线模型选择。

```sh
adb -s "$ANDROID_SERIAL" shell am instrument -w -e avatarOffline true \
  -e class 'com.mydeepdesign.phub.AvatarServiceTest#offlineChatReactionAndSpeech' \
  com.mydeepdesign.phub.community.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$ANDROID_SERIAL" logcat -d -s PhubP3:I
```

## 本地角色与形象

聊天页的「＋ 添加」打开本地角色编辑器。保存时按账号记录名称、头像、提示词、开场白、朗读音色和可选形象。新建角色使用本地 ID，聊天使用离线模型或用户选择的自定义 API。创建和编辑无需登录，不上传草稿。长按本机角色可再次编辑。移除本地创建的角色时保留聊天记录。

从系统文件选择器导入一个 ZIP。解压只写入新建的私有目录，引用文件从唯一的 model3.json 所在目录解析。最多 256 项，压缩包不超过 64 MiB，提取文件总量不超过 96 MiB。支持一个 MOC3、1 至 4 张 PNG、可选物理文件和最多 32 个表情。未列出 Expressions 时自动查找 exp3.json。替换模型要等首帧渲染成功后保存。模型 ZIP 不会随 APK 分发。

设备页显示内置 Live2D 服务，无需蓝牙或另行安装。聊天按账号和角色选择模型。小程序和小游戏首次挂载时使用最近打开的聊天角色，游戏陪玩激活后使用所选陪玩角色。拖动和缩放保存在当前场景，重置时恢复模型的显示配置。

## 下载模型的表情与原生动作

模型包可声明最多 64 个 Expressions 和 60 个 Motions 条目。每个 motion3 文件不超过 4 MiB。单动作采用组名，多动作按组内顺序追加 _1、_2 等后缀。名称清洗和重名处理后以 getState 返回的 motions 为准。nod、shake、tilt 与 phub/actions.json 的内部动作索引保持独立。原生动作按请求单次播放。

在已登录的调试版上，可运行 AvatarPackageTest.exerciseDownloadedModel。通过 instrumentation 参数 avatarRole、faces 和 motions 提供目标角色 ID、预期表情数和预期原生动作数。测试使用登录态读取目录并下载，校验 SHA-256 后以临时库加载，完成后删除测试副本。workbenchTest=true 仅用于 USB 反向映射的本机测试服务，使用测试身份，不读取登录态。
