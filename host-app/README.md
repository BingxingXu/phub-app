# PHub 宿主

从 [Flutter 宿主入口](flutter/lib/host/bootstrap.dart) 查看聊天、应用、设备和我的四个页面。业务方法见[通道协议](../docs/host-business.md)。平台实现和验收范围见[平台矩阵](../docs/platform-support.md)。

| 目录 | 职责 |
| --- | --- |
| [flutter/lib/host](flutter/lib/host/) | 页面与导航、会话状态、业务协议和权限展示 |
| [flutter/android](flutter/android/README.md) | Android 工程、系统入口、任务、原生服务和构建开关 |
| [flutter/android/app/src/flutterHost](flutter/android/app/src/flutterHost/) | FlutterActivity、业务通道、账号与设置 |
| [plugins](plugins/) | 运行时、Agent、媒体、网络与设备的 Android 插件 |
| [debug-verifier-overlay](debug-verifier-overlay/) | Gradle 为各变体生成的 Android 宿主源码模板，包含账号、存储、网络及运行时实现 |
| [flutter/macos](flutter/macos/) 和 [flutter/native](flutter/native/) | macOS 系统服务、进程管理和独立运行器，含与 iOS 共用的 Apple 代码 |
| [flutter/ios](flutter/ios/README.md) | UIKit 任务、离线资源、设备版构建与验证 |
| [flutter/windows](flutter/windows/README.md) | Windows 宿主、独立窗口和本地业务适配 |
| [native/rig-runtime](native/rig-runtime/README.md) | Rig 共享模型调用、流式事件与取消，探针单独放在 tests/probe |
| [native/phaser-runtime](native/phaser-runtime/README.md) | QuickJS、Phaser 3.90.0 Canvas 2D、NativeScript Canvas 与 Skia |
| [native/service-runtime](native/service-runtime/README.md) | MiniService 原生运行库 |

公共契约和测试向量位于 [shared](../shared/)。构建入口见 [Flutter](flutter/README.md) 与 [Android](flutter/android/README.md)。工具缓存、模型、测试 APK 和签名应用均在忽略目录生成。正式发布包仍需独立验收。

## Android 构建

在 Flutter 3.41.9 环境中，从本目录执行以下命令。Gradle 通过 Flutter 插件编译 [Dart 入口](flutter/lib/main.dart)。若 `android/local.properties` 没有 `flutter.sdk`，请设置 `FLUTTER_ROOT` 指向同一个 SDK。

```sh
cd flutter
flutter pub get --enforce-lockfile
flutter analyze --no-pub lib test
flutter test --no-pub
cd android
./prepare.sh
./gradlew :app:testCommunityDebugUnitTest :app:assembleCommunityDebug :app:assembleCommunityDebugAndroidTest
python3 tools/verify_apk.py --community app/build/outputs/apk/community/debug/*.apk
```

Flutter 承载首页和设置等宿主页面。系统权限、文件选择、JNI 和任务管理由 Android 处理。小程序和小游戏在原生任务中运行，宿主页面退出后仍可继续。
