# PHub App

PHub 是一个面向 Android、iOS、macOS 和 Windows 的小程序与小游戏宿主。Flutter 提供应用列表、对话和设备管理界面，各平台的原生运行器负责加载应用、管理窗口及连接设备能力。

这个仓库包含宿主源码、客户端 SDK 和开发模板。你可以在没有 Workbench 服务端、生产账号或发行证书的情况下开发和构建社区版。

[开发第一个小程序](#开发第一个小程序) · [构建宿主](#构建宿主) · [客户端配置](#客户端配置) · [接口文档](docs/api.md) · [平台支持](docs/platform-support.md)

## 开发第一个小程序

从仓库根目录开始。下面的命令使用 Bun，CI 使用的版本是 1.4.4。

```sh
git clone https://github.com/BingxingXu/phub-app.git
cd phub-app
bun install --frozen-lockfile --ignore-scripts
cd sdk/miniapp
bun install --frozen-lockfile
bun run typecheck
bun run build
```

编辑 [src/index.tsx](sdk/miniapp/src/index.tsx) 后重新构建。在装有 Lynx 运行器的 PHub 中打开 **应用 → 已下载 → ＋**，选择构建生成的 `main.lynx.bundle`，也可以选择 Workbench 导出的原生 ZIP。安装后点击应用打开，长按可移除。顶部的**应用市场**用于浏览线上项目。

公开市场的独立 Lynx 小程序和本地 ZIP 可以在 iOS、macOS、Windows 共用原生网络、存储、图片及视频接口。包内 app.json 声明 networkHosts、mediaDomains 和 storage，宿主按来源和账号隔离授权。旧导入记录未固定声明摘要，需重新导入带声明的 ZIP 才能使用这些权限。

本地导入读取编译产物，源码 ZIP、游戏资源包和 MiniService 包不能用这个入口打开。导入记录按账号隔离，本地模板不会继承同名市场项目的网络或设备授权。需要宿主接口的应用请先查阅[各端支持范围](docs/platform-support.md)。

## 构建宿主

[Host packages](.github/workflows/host.yml) 在推送 `v主版本.次版本.补丁号` 标签时自动运行。标签必须指向已合入 `main` 的提交，并与该提交的 Flutter 版本名一致。普通 `main` 推送不会打包。也可从 **Actions → Host packages → Run workflow** 选择 `main` 或对应版本标签手动运行，取消 `sign_android` 可只验证构建。PR 使用独立的 [Verify](.github/workflows/verify.yml)。

Android、macOS 和 Windows 构建全部通过后，维护者可审批 Android 正式签名。标签构建签名成功后，发布工作流校验三端安装包并创建 [GitHub Release](https://github.com/BingxingXu/phub-app/releases)。手动构建只提供 **Artifacts**，请忽略 `unsigned-for-signing` 和 `interpreter` 中间产物。

[iOS 工程](host-app/flutter/ios/README.md)保留，暂不通过 GitHub Actions 构建和分发未签名的 IPA。

| 平台 | 工作流目标 | 使用说明 |
| --- | --- | --- |
| [Android](host-app/flutter/android/README.md) | arm64 正式版 APK | 从 `PHub-android-arm64-…` 中获取 `phub-latest.apk`，签名证书与官网一致。自行构建社区版请参考 Android 文档。 |
| [macOS](host-app/flutter/README.md) | Apple Silicon 应用 ZIP | 保留完整的 .app 目录。CI 测试包未经公证。 |
| [Windows](host-app/flutter/windows/README.md) | x64 便携版 | 解压完整目录，保留 DLL 和 data，再启动 phub_desktop.exe。 |

这些是构建目标。引擎、离线模型、蓝牙和媒体能力受平台与构建选项影响。工作流里的 `interpreter` 是 MiniService 中间产物，不能单独运行。

### 本地开发

宿主使用 Flutter 3.50.4。先在仓库根目录准备依赖和默认的空目录配置。

```sh
cd host-app/flutter
flutter pub get --enforce-lockfile
python3 -B native/distribution/review.py generate
```

再按上表的平台文档和工作流准备原生依赖。Android 建议使用 Linux、JDK 17 和 Android NDK 27.0.12077973。Apple 平台需要 macOS 和 Xcode。Windows 需要 Visual Studio 的 C++ 桌面开发工具。涉及本地推理时参阅 [Rig 运行时](host-app/native/rig-runtime/README.md)。

## 客户端配置

**默认构建可以跳过本节。** 仓库不自动加载 `.env`。要连接自有账号服务和市场，可复制 [.env.example](.env.example) 为本机的 `.env`，填写公开客户端配置。真实的 `.env` 已被 Git 忽略。

| 变量 | 用途 |
| --- | --- |
| `WORKBENCH_RELEASE_ORIGIN` | 应用发布服务的 HTTPS 源地址 |
| `WORKBENCH_AUTH_ORIGIN` | 认证服务的 HTTPS 源地址 |
| `WORKBENCH_AUTH_KEY` | Supabase 客户端 publishable key |
| `GOOGLE_WEB_CLIENT_ID` | Android 可选的 Google OAuth Web 客户端 ID |

两个源地址都不含路径、末尾斜杠、查询参数或片段。Android 的三个 `WORKBENCH_*` 字段必须一起设置或全部留空。也可以在用户级 Gradle 属性里设置，环境变量优先。

以下 Android 示例在仓库根目录执行。先按 Android 文档准备依赖，并检查自己创建的 `.env`，因为 Shell 会执行其中的内容。

```sh
(
  set -a
  . ./.env
  set +a
  cd host-app/flutter/android
  ./gradlew :app:assembleCommunityDebug
)
```

iOS 和 macOS 通过 Xcode 构建设置写入 Info.plist，也支持开发时的进程环境。Windows 通过 CMake 的同名 `-D` 参数配置，可仅设置发布源。Flutter 的 `--dart-define` 与 Shell 环境变量是不同的配置入口。

**写入客户端的值可从安装包中读取。** 请勿放入服务端密钥、访问令牌、私钥或签名口令。默认构建不读取父仓库的逐应用清单。仅在需要旧版预装内容时显式设置 `PHUB_DISTRIBUTION_DIR`。

## 仓库导航

| 目录 | 内容 |
| --- | --- |
| [host-app/flutter](host-app/flutter/) | Flutter 界面、四端工程及平台桥接 |
| [host-app/native](host-app/native/) | Rust Rig、MiniService 与 Phaser 等运行时 |
| [sdk/miniapp](sdk/miniapp/) | ReactLynx 模板及宿主接口 |
| [sdk/minigame](sdk/minigame/) 和 [sdk/godot](sdk/godot/) | 小游戏接入、公开状态和进度上报 |
| [sdk/miniservice](sdk/miniservice/) | MiniService 接口和模板 |
| [docs](docs/) | [接口约定](docs/api.md)、[网络会话](docs/miniapp-network-sessions.md)和[视频分析](docs/video-analysis.md) |

## 检查与贡献

在仓库根目录安装 Bun 依赖后运行以下检查。各平台的其他检查见 [Verify](.github/workflows/verify.yml)。

```sh
bun run typecheck
bun run test:sdk
python3 -B tools/host_boundary.py
```

提交前请阅读[贡献指南](CONTRIBUTING.md)。安全问题请按[安全报告说明](SECURITY.md)私下反馈。

Copyright © 2026 BingxingXu。自本版本起，原创代码采用 [GNU GPL 第 3 版或任何后续版本](LICENSE)（GPL-3.0-or-later），按原样提供，不附带任何担保。第三方引擎、模型和资源的来源及许可见[第三方声明](THIRD_PARTY_NOTICES.md)。
