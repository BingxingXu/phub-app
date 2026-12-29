# PHub Flutter 宿主

[HostShell](lib/host/shell.dart) 提供聊天、应用、设备、我的四栏导航。页面放在 [pages](lib/host/pages/)，通道和状态放在 [services](lib/host/services/)，复用组件放在 [widgets](lib/host/widgets/)。使用 Flutter 3.50.4 和 liquid_glass_widgets 1.35.0。Android、iOS、macOS、Windows 均从 [main.dart](lib/main.dart) 启动。旧 Desktop 只用于 Mac 多窗口诊断。

本目录的 [.fvmrc](.fvmrc) 固定 Flutter 版本。首次使用时在此执行以下命令。后续脚本直接调用 `flutter` 时也应使用同一套 SDK。

```sh
fvm install
export FLUTTER_ROOT="$PWD/.fvm/flutter_sdk"
export PATH="$FLUTTER_ROOT/bin:$PATH"
fvm flutter pub get --enforce-lockfile
fvm flutter analyze --no-pub lib test hook tool
fvm flutter test --no-pub
```

iOS 15 和 macOS 12 起支持本版本。两个 Xcode 工程均通过 Swift Package Manager 加载 Flutter 插件。升级旧工作区时，检查 `android/local.properties` 中的 `flutter.sdk` 是否指向当前 SDK，Gradle 会优先读取该路径。

手机使用 `GlassTabBar.bottom`。平板和桌面在窗口宽度足够时显示侧栏，分屏缩窄后切换为底栏。角色管理统一从「聊天」进入。详情页共用 [HostAppBar](lib/host/widgets/host_glass.dart)，使用 `GlassAppBar` 和玻璃操作区。系统权限、文件选择和独立应用任务使用平台窗口。

平台差异、默认关闭的能力与真机范围见[平台矩阵](../../docs/platform-support.md)。本地聊天需要 [Rig 运行库](../native/rig-runtime/README.md)及可用模型。登录和云端功能需要宿主的公开客户端配置。

## 页面图标

Flutter 页面和共用组件统一使用 [cupertino_icons](https://pub.dev/packages/cupertino_icons) 提供的 `CupertinoIcons`。主导航普通状态用线框图标，选中时用对应的填充图标。下拉框和弹出菜单需显式指定图标，折叠列表使用 `HostExpansionArrow`。应用封面、头像和品牌标志继续使用原图。

## 启动图标

Android、iOS、macOS、Windows 共用 [icons_launcher.yaml](icons_launcher.yaml)。在本目录执行 `flutter pub get` 和 `dart run icons_launcher:create` 即可从 [assets/launcher](assets/launcher/) 重新生成四端图标。源图和生成后的平台资源一并提交，正常构建无需重新生成。

Android 和 Windows 共用圆角图。Android 另有圆形图，透明前景同时用于自适应和主题图标。iOS 使用不透明方图，macOS 使用带留白的圆角图。

## 状态和聊天组件

- [ProviderScope](lib/host/bootstrap.dart) 绑定单个 Flutter 引擎。[Riverpod 3.3.2](lib/host/services/host_state.dart) 管理业务通道的创建与释放、当前主栏、访问过的页面和会话摘要。切号重置导航，摘要按 scope 和版本刷新，输入草稿和流式回调不会重新查询摘要。
- [聊天消息列表](lib/host/widgets/chat/transcript.dart) 使用 flutter_chat_ui 2.12.0 和 flutter_chat_core 2.9.1。每个账号、角色和会话组合拥有独立的消息控制器，PHub 负责气泡、输入栏和原生模型交互。自定义通道及迁移约束见[宿主协议](../../docs/host-business.md)。
- 运行 `flutter test --dart-define=PHUB_SEVEN=true` 及 `flutter analyze`。Mac 完整包构建后可运行 `bash native/tests/check-score-shell.sh`，需要保持桌面解锁。测试应用使用独立标识，不载入登录配置，页面截图输出到 `build/page-qa/`。

## 准备可信游戏

参照[运行库](../native/phaser-runtime/README.md)配置工具链，使用 Flutter 3.50.4。在完整 PHub 工作区安装 Workbench 依赖后，从父仓库根执行一次。已有同一份输出可复用。

```sh
(cd workbench && bun scripts/phaser-native-fixture.ts --out ../artifacts/phaser-native/stars)
```

单独检出 phub-app 时，将 `PHUB_STARS_DIR` 指向上述输出的绝对路径，旁边必须有 `stars.index.json` 与 `stars.sha256`。macOS 另需用 `PHUB_MINIAPPS_DIR` 指向安装过依赖的 miniapps 仓库。构建 iOS、Windows 的可选 Lynx 运行器时再准备各自的 SDK 和模板。Phaser 只读取通过[固定摘要](../../shared/fixtures/minigame/phaser-canvas.sha256)验证的游戏。

## 构建入口

- [Android](android/README.md) 使用 Flutter Gradle 插件，调试版和发布版进入 Flutter。原生运行器独立于宿主页面。
- [iOS](ios/README.md) 使用 UIKit 任务容器和 phub/ios-runtime/v1 通道。
- [Windows](windows/README.md) 使用 Win32 独立运行器与本地 Rig 业务适配。

## 共用检查

在 Flutter 目录执行 `flutter analyze` 和 `flutter test`。Apple Silicon 上完成一次 macOS 游戏构建后，还可以运行 `bash native/shared/check.sh`，用 iOS 和 Windows 共用的内嵌资源路径离屏跑两局并检查 BGRA 像素和音频回调。

## macOS

在 Apple Silicon Mac 上用 Flutter 启动两个独立 AppKit 进程，每个进程用 Lynx 4.3.0 原生 SDK 加载一个本地 `main.lynx.bundle`。小程序源码来自PHub 主仓库的 `miniapps/ice-x` 和 `miniapps/libretv`，不使用 Web 预览、Electron 或 Lynxtron。

### 完整本地验收包

准备 [Rig](../native/rig-runtime/README.md) 静态库、llama.cpp 和 [Godot 4.4.1](native/godot/protocol.md) 的 macos.zip、Orbit Tap PCK。默认包含两个 Lynx 应用、Phaser、WebKit、Godot。可选媒体预览还需先构建 miniapps/bililite，并设置 JAVA_HOME。可用 PHUB_CLIENT_PLIST 指向仅包含两个 HTTPS 站点和公开发布密钥的 plist。禁止放入服务端密钥。

```sh
PHUB_ROUND_PROBE=1 PHUB_APPLE_DIRECT_PREVIEW=1 ./demo.sh build-host
./demo.sh smoke-games
PHUB_VERIFY_ROUNDS=1 ./demo.sh smoke-games
PHUB_PROFILE_GAMES=1 ./demo.sh smoke-games
```

单独构建时可用 PHUB_MEOW_HTML、PHUB_GODOT_PACK、PHUB_GODOT_MAC_ZIP 指定已验证的离线资源。打包后用 codesign 验证嵌套应用。普通 flutter run 不会执行原生打包。

### 验证 Mac 原生任务

四栏主入口由 Swift 管理进程。可用 `bash native/tests/check-mac-runtime.sh` 独立测试启动、进程异常、账号切换和回收。此项使用测试程序模拟子进程协议。

验证真实窗口时，先准备上面的完整包和下文《静音七秒》的依赖。保持 Mac 解锁，然后执行以下命令。

```sh
PHUB_SEVEN=1 PHUB_APPLE_DIRECT_PREVIEW=1 ./demo.sh build-host
bash native/tests/check-mac-runtime.sh --bundled
bash native/tests/check-runtime-shell.sh
```

第一项用纯原生宿主启动真实进程，检查链接依赖和运行时加载的框架。第二项使用独立标识、访客环境和签名包里的七个样例，检查首屏、桥接、关闭和重开主页、替换 Phaser、过期控制与退出回收。测试重建 Flutter 订阅，保留 Flutter 引擎。`smoke-games` 使用旧桌面诊断入口，单独检查渲染与游戏回合。

### 运行基础版

Xcode 27 下，`demo.sh` 默认对 Flutter 和 Pods 同时采用 macOS 12 的最低目标。已设置 `XCODE_XCCONFIG_FILE` 时保留调用方设置。

从仓库根目录执行以下命令。首次构建需要 Xcode、Flutter（本机 3.50.4，Dart 3.14.4）、Bun、可用的 miniapps 子模块及联网下载依赖的权限。

```sh
cd phub-app/host-app/flutter
./demo.sh
```

也可以直接打开已构建的 `phub-app/host-app/flutter/build/PHub Desktop.app`。请从主窗口启动小程序。内嵌的 PHub Lynx.app 依赖父进程传递的管道和沙箱，不能单独双击。普通 `flutter run` 不会执行打包步骤。

- 打开 ICE-X，等介绍结束或跳过，点击「出发」。地图会移动，按钮变为「干扰」。
- 打开 LibreTV，展开自定义点播源，试填 `https://demo.invalid`。演示版只验证界面和本地输入，不需要提供真实服务或凭据。
- 两个窗口可以并存。点击「显示窗口」激活原实例，点旁边的关闭按钮或系统关闭按钮结束该实例。关闭宿主会断开管道，子进程随后退出。关闭后再打开会创建新会话。

### 带《接星星》的本地构建

Flutter 3.50.4 使用 [liquid_glass_widgets 1.35.0](https://pub.dev/packages/liquid_glass_widgets/versions/1.35.0) 绘制玻璃面板、打开与关闭按钮。第三个入口通过独立的 `PHub Phaser.app` 呈现游戏，Flutter 不接收帧像素。默认的 `build` 或不带参数的 `./demo.sh` 会重新打包为两个 Lynx 入口。保留游戏版时，请直接打开下面生成的应用。

先安装 Workbench 和 miniapps 依赖，按[共享运行库](../native/phaser-runtime/README.md)准备编译工具。在仓库根目录运行。已有可信游戏目录时跳过第一行。

```sh
(cd workbench && bun scripts/phaser-native-fixture.ts --out ../artifacts/phaser-native/stars)
cd phub-app/host-app/flutter
PHUB_ROUND_PROBE=1 ./demo.sh build-games
./demo.sh smoke-games
PHUB_VERIFY_ROUNDS=1 ./demo.sh smoke-games
open "build/PHub Desktop.app"
```

点击「接星星」右侧的「打开」。按住鼠标左右拖动飞碟，接到三颗星后点击「重新开始」。右上角可以暂停。宿主里的「显示窗口」聚焦已有实例，关闭按钮只退出对应的游戏。主仓库的 `docs/acceptance/phaser-native.md` 有双端验收记录。

### 验证

```sh
./demo.sh build
flutter analyze --no-pub
flutter test --no-pub
./demo.sh smoke
```

自动验收会短暂打开真实窗口。通过条件包括两个不同的子进程、Lynx 的 OnFirstScreen、ICE-X 的 gameIntro 回调、LibreTV 的 setNavigationBarColor 和 storageGet 回调、观察期内无 Lynx 客户端错误，以及有序关闭。该测试不验证每个像素、游戏通关或媒体播放。

### 实现与边界

- `demo.sh` 校验官方 [Lynx 4.3.0](https://github.com/lynx-family/lynx/releases/tag/4.3.0) 的 macOS arm64 SDK 摘要。现有小程序检查脚本在临时目录中构建两种格式，只有原生包会进入应用。SDK、构建产物和本地临时签名不提交。
- `lib/runner.dart` 用固定应用 ID 和对应的运行器启动子进程，通过 stdin 进行窗口激活、通过 stdout 接收首屏和回调事件。Flutter 不处理逐帧渲染。
- `native/Runner.mm` 用 NSWindow 和 LynxView 直接加载二进制包。游戏介绍使用静音降级，导航栏根据已知配色切换外观。LibreTV、BiliLite 声明存储后可在前台使用[按账号和应用隔离的存档](native/apple/STORAGE.md)。默认禁用网络授权。BiliLite 的可选直连和 AVPlayer 说明见 [Apple 预览](native/apple/README.md)。
- 本地 ad-hoc 签名，仅供这台 Mac 测试。子进程继承同一应用沙箱，进程分离有助于隔离崩溃，不能作为不可信代码的权限边界。不要用来加载外部包。配置公开站点后可查询市场。远端发布包须匹配内置的可信内容，未开放任意包和 Avatar。

## Mac 游戏助手

ICE-X 的 Lynx 桥可调用小皮的本地模型。建议和单步操作需要前台确认。授权代操作最多 5 步，有效期 180 秒。每次返回的动作都必须属于游戏提供的选项。可在窗口撤销，游戏负责裁决。此路径不提供实时语音或多个角色轮流对局。

构建带本地模型的整包后运行 `bash native/tests/check-game-agent.sh` 及 `bash native/tests/check-lynx-game.sh`。后者需要已安装依赖的 miniapps/bililite，在临时签名程序中编译 SDK 测试页面，模拟前台和同意操作，实际加载 Lynx、存储模块与本地模型。

### 《静音七秒》和语音陪玩

macOS、iOS、Windows 在应用任务就绪后按账号保存最近使用记录。长按移除记录会保留存档。运行中的任务可从应用页切换或关闭。

Mac 的《静音七秒》按对局列出进度。恢复另一局前需要关闭当前游戏窗口。原生运行器会再次核对存档版本并请求授权。回放页按步展示公开发言、证据和结局。删除回放不会移除进行中的存档。早期回放没有保存参与模式，列表将其标为已结束。

可选开关 `PHUB_SEVEN=1` 只开启固定摘要的原版样例。先按上文准备游戏构建环境，设置 `PHUB_RIG_GGUF` 指向已校验的 Qwen3.5 0.8B Q4_K_M。没有本地模型时对局推理不可用。

```sh
PHUB_SEVEN=1 bash demo.sh build-host
bash demo.sh smoke-games
bash native/tests/check-game-session.sh
bash native/tests/check-seven.sh
PHUB_SEVEN_MODE=play bash native/tests/check-seven.sh
bash native/tests/check-coach-pipe.sh
bash native/tests/check-live-coach.sh
```

[会话模块](native/lynx/PHGameSession.h)在窗口获得同意后为每个席位分别发起本地推理。参与模式由玩家担任侦探，旁观模式由模型扮演四个角色。密封投票只通报进度。每轮由游戏按规则提交，再保存公开记录。切出应用会停止当前授权，恢复时重新确认。未完成记录按账号摘要、应用和资源摘要隔离，保存在 Application Support 下的 PHub-Game-v1，使用文件权限保护，没有额外加密。结束时仅保留公开事件、结果和校验标识。

`check-seven.sh` 在单独的签名测试应用中使用真实 Lynx、游戏规则与 Rig，替换交互入口并自动确认。参与模式自动选择调档与投票。两种模式都检查第 4 轮后的恢复、9 次提交、投票进度和结算回放。测试不打开麦克风。

参与模式可单独申请云端语音建议，需要包含新版实时语音接口的 Rig 运行库、登录、有效的站点配置、系统麦克风权限和用户同意。语音最多 120 秒，失焦、切号或撤权时停止。请在授权系统权限后重新打开对局再试。设备捕获使用 AVCaptureSession，播放引擎在收到首段回复后启动。收到第一帧有效音频后才显示正在听。启动或运行中连续 8 秒无有效音频帧会停止会话，设备正常送来的静音帧同样有效。账号鉴权和音频均留在原生进程。当前没有语音代操作。

## 蓝牙设备和服务开关

Android、iOS、macOS、Windows 的宿主设备页共用 Flutter 的 `BleManager` 和 `bluetooth_low_energy`。打开设备页仅读取当前账号的本地记录，点击「管理设备 → 扫描附近设备」才申请权限并扫描。扫描持续 15 秒，也可以手动停止。连接已保存的离线设备时会先重新查找。退出账号或应用进入后台会结束扫描并释放手动连接。

Android 和 iOS 通过 `permission_handler` 申请蓝牙相关权限。Windows 通过该库读取蓝牙服务状态，macOS 由 CoreBluetooth 处理首次授权。扫描列表优先显示广播名，Android 还会查询系统缓存名称。标识末六位用于区分同名或匿名设备，设备使用随机地址时可能变化。

macOS 真机验证前，请先正常退出使用相同 Bundle ID 的其他 PHub 实例。多个实例同时运行时，系统可能只向其中一个实例交付扫描结果。

在「设备 → 已安装的服务」中打开经过审核的蓝牙服务，点击「启用服务」，再点「添加设备」扫描并检查型号与特征。启用状态单独保存，设备关机时也能启用。停用保留配对和关联记录，重新启用后可以继续使用。Android 有正在运行的设备服务时先结束控制操作。启用、保存和关联都不会授予小程序控制权限。

Apple 和 Windows 沿用已有的账号设备记录，使用只读 GATT 探测并按审核配置关联，不提供设备控制。Android 的手动连接与原生安全会话互斥。涉及身份鉴别、控制租约和紧急停止的操作仍交由宿主安全会话执行。

## 服务市场与服务详情

在「设备」页点右上角的市场入口，登录后浏览服务目录并确认安装。新安装的 SKG 设备服务从 Workbench 发布，Android 正式包不再附带驱动。内置的角色和视频服务保留。点「已安装的服务」中的条目可查看介绍、版本、工具和事件，外部服务可在详情页卸载。卸载会移除当前账号下该服务的所有已安装版本。

Android 按服务 ID 合并多个安装版本，优先显示活动会话锁定的版本，否则显示最高版本。已有的本地 SKG 驱动仍保留。若恰有一个市场服务的接口和设备配置摘要与本地旧版一致，两者在列表中合并显示，用户可单独卸载旧版。设备绑定和授权不会自动转移到新的服务 ID。

配对候选先校验当前账号的安装记录、文件和设备配置，再按上述唯一匹配规则去重。市场包损坏、不匹配，或仅本地旧版可用时，保留通过校验的本地选项。离线时可以只读识别，确认配对时重新核验安装实例。识别和配对不授予控制权。Android 根据当前账号已安装且通过审核的服务配置核对设备身份。配对探测只读取设备信息，无服务匹配时仍可保存普通蓝牙设备，不能绑定未审核的服务或启动控制。服务脚本负责编码，宿主独立校验命令范围、控制授权和停止回执。社区版不预设设备授权。

Android 官方构建通过 `-PphubDeviceProfiles=/path/to/device-profiles.sha256` 指定独立审核的配置摘要文件，每行一个小写 SHA-256，不允许空行或重复。旧参数 `phubDeviceSources` 只定位该目录下的同名文件，不编译目录中的代码。社区版的摘要清单始终为空。服务配置中的服务 UUID、读写和通知特征、预期型号均参与核对，广播名称不能证明设备身份。

### iOS、macOS 和 Windows 设备配置

默认仅支持只读检测和记住设备。构建参数 `PHUB_BLE_SERVICE_PROFILES` 按 `服务UUID:配置SHA256` 指定审核过的组合，多项用英文逗号分隔，使用小写且不加空格。格式错误或重复组合会禁用设备关联。未配置列表时兼容旧参数 `PHUB_BLE_PROFILE_SHA256`。配置列表后旧参数仅适用于另有 `PHUB_DEVICE_MANIFEST_SHA256` 校验的历史本地安装。构建不附带驱动，不能使用扫描结果或下载包自报的摘要作为信任依据。检测时同时核对服务 UUID、特征属性和标准型号。用户确认后重新校验安装记录再关联，卸载后原记录失效。关联不会启动服务或发送控制指令。

旧设备服务只支持恢复已有安装记录。原 `package-service.ts` 复制入口已移除。对已独立审核的旧版服务包，可运行以下离线检查。工具只从本地包提取摘要，不能证明包的来源，测试用的设备和账号均为模拟数据。

```bash
# 在 host-app/flutter 下执行，LEGACY_PACKAGE 指向已审核的历史服务目录
review=$(mktemp -d)
python3 native/services/device_package.py "$LEGACY_PACKAGE" "$review"
flutter test --no-pub --dart-define="PHUB_TEST_DEVICE_PACKAGE=$LEGACY_PACKAGE" \
  --dart-define-from-file="$review/device-defines.json" tool/verify_legacy_device.dart
```

Mac 通过 `PHUB_DEVICE_PACKAGE_DIR` 指向摘要目录时，构建脚本只接收 `PHUB_BLE_SERVICE_PROFILES`、`PHUB_BLE_PROFILE_SHA256` 和 `PHUB_DEVICE_MANIFEST_SHA256`。含其他字段的旧配置会被拒绝。新的工具生成按服务 ID 限定的摘要，不复制服务脚本或原始包。

链接[可选运行库](../native/service-runtime/video/README.md)后，可从服务详情页验证并启动普通服务。普通服务调用须逐次确认，不访问设备。内置计分板单独管理。

### 计分服务

从设备页打开管理服务可安装内置计分板。Flutter 控制栏可收起，切换标签页时仍可撤权。切换账号或应用、关闭控制栏、最小化主窗口、停用或撤权都会结束服务。安装记录按账号隔离，分数只在当前运行会话内有效。服务只能运行随应用提供且通过内容校验的脚本。

开启计分板后授予单次读取。在 60 秒内切回聊天，选本地模型和内置角色小皮，发送 `/score`。本次只读分数和版本，结果不进入历史。iOS 用独立的 JavaScriptCore 上下文执行 Android 计分板样例，进入后台即撤权。Windows 通过 native/phaser-runtime/tools/windows.py 生成独立的 phub_score.lib，在配置 CMake 前需要先生成该库。缺少库时隐藏计分服务入口。计分板入口只允许加载内置脚本。调试构建可另行选配[本地 MiniService 示例](../native/service-runtime/video/README.md)，由 Flutter 在打开示例页前确认本次权限。

macOS 在独立辅助进程中运行服务。设置 `PHUB_SERVICE_RIG=1` 再执行下方脚本可验证真实模型读数和途中撤权。

构建整包后在本目录执行 `bash native/tests/check-service.sh`。脚本使用独立的测试沙箱和临时数据。打包的 PHubService 继承父应用沙箱，无法通过普通命令行进程直接验证。

可在解锁的 Mac 上运行 `PHUB_SERVICE_PANEL=1 bash native/tests/check-service.sh`。这会在临时签名应用里打开真实的 AppKit 窗口，点击安装、授权、运行、加分和单次读取，切换焦点后验证撤权与卸载。锁屏时测试会报 inactive。面板测试使用独立的本地身份，不连接蓝牙。脚本退出会清理签名测试副本。

完整界面验证使用 `bash native/tests/check-score-shell.sh`。前置条件是已解锁的 Mac、已缓存的 Flutter 依赖和带本地模型的桌面整包。脚本复制临时 Flutter 项目，使用独立包名并移除登录配置。测试驱动只编进临时副本，通过 Flutter 设备页打开计分板控制栏，加 1 分后授权一次，在聊天中提交 `/score`，再验证拒绝重读、撤权、卸载和重新加载历史。窗口需要保持前台。
