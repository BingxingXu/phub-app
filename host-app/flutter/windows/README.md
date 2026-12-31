# Windows x64 宿主和独立运行器

Flutter 使用与 Android 一致的 `phub/host/v1` 和 `phub/host/events/v1`。宿主管理每个内置应用的进程、窗口和会话代次。Windows 业务服务在 [helpers/business](helpers/business/README.md)，支持游客空间及配置服务后的账号登录。各运行器只接收固定资源和必要的原生管道句柄，模板拿不到账号令牌。

公开市场普通 Lynx 包与本地导入包通过 PHubLocal 运行，无需预装清单。宿主校验脚本摘要和声明，按账号与来源隔离存储。Windows 通过本次窗口确认授予声明的 HTTPS 来源，关闭时撤销。网络、图片和视频走公共媒体库。构建需要 OpenJDK（JAVA_HOME）与 Lynx SDK，ClearKey 的依赖见[媒体构建说明](helpers/media/README.md)。

旧版内置内容从父仓库的 `tools/distribution/desktop.json` 读取审核清单，可用同目录的 `windows.json` 追加 Windows 专用条目。独立宿主仓库默认使用空清单。配置阶段由 Python 3 生成构建目录下的 `reviewed/`，拒绝重复标识、未知字段、能力与就绪协议不匹配的条目。更新模板后需单独审核摘要。内置运行器只接受已编译的应用标识，启动时不能指定任意资源路径。

| 能力 | 独立进程 | 构建与就绪条件 |
| --- | --- | --- |
| Phaser | PHubPhaser.exe | 按审核的视口和音效清单编译 DLL。收到首次绘制信号并找到同 PID 窗口后就绪 |
| Web | PHubWeb.exe | 指定 WebView2 SDK。等待已审核页面导航成功及共享 SDK 的 ready 消息 |
| Godot | godot/PHubGodot.exe | 指定 4.4.1 x64 发布模板。窗口可见、收到绘制回调和状态后就绪 |
| Lynx companion | PHubLynx.exe | 启用 Lynx，模板完成 gameIntro 后显示 |
| Lynx table | PHubSession.exe | 需启用 Lynx 和 PHUB_WINDOWS_SESSION，并准备本地模型 |
| Lynx media | PHubMedia.exe | 同时启用 PHUB_WINDOWS_LYNX、PHUB_BUILD_WINDOWS_MEDIA 和 PHUB_WINDOWS_MEDIA_PREVIEW，详见[媒体接入说明](helpers/media/README.md) |
| Lynx standard | PHubStorage.exe | 启用 PHUB_WINDOWS_STORAGE，按账号授权本地设置 |

Web、Phaser、Godot 和各类 Lynx 配置分别可编入最多 64 个应用。计数服务从 `tools/distribution/services.json` 读取各服务的接口约束、文案和摘要，通用 QuickJS 工作库不包含服务脚本。CMake 按审核清单将脚本单独安装在 `data/service-modules`，启动时核验内存中同一份脚本的摘要。`data/services.json` 供 Flutter 展示。调试版 ServiceDemo 还会检查并安装依赖表。

宿主仅从安装目录使用固定文件名创建子进程，校验构建时记录的 SHA-256，在启动到退出之间持有只读文件句柄。每个运行器使用独立 Job Object。Phaser 继承专用于就绪通知的写管道，Godot 使用由 Rust 读写的独立命令与状态管道，聚焦和关闭按持有的进程句柄和顶层窗口 PID 执行。用户关闭主窗口时释放 Flutter 引擎，原生消息循环保留至最后一个运行器退出。强制结束宿主进程会回收运行器。此模型不提供第三方原生代码沙盒，安装目录仍须受保护。

安装的 Runtime 步骤结束时，[安装校验](helpers/install_review.cmake)按当前配置核对服务清单、Godot 游戏包和配置文件的摘要。停用服务后若旧的 `data/services.json` 仍在，或移出审核表的游戏目录仍含 `game.pck`、`override.cfg`，安装会失败。不要发布失败目录。保留旧目录，用新的构建和安装目录重新生成。该校验只覆盖这些资源，无法回滚安装过程中的其他写入。

## 配置

1. 按 [Windows Phaser 构建说明](../../native/phaser-runtime/tools/windows.md) 生成 MSVC DLL 和导入库，按 [业务服务说明](helpers/business/README.md) 准备 Rig 静态库、锁定版本的 llama.cpp 源码和可选模型。先在 flutter 目录执行 `flutter pub get` 与 `flutter build windows --release` 生成 Windows 项目。
2. 需要 WebView2 时解压官方 [Microsoft.Web.WebView2 1.0.2903.40](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.2903.40) 到单独目录。NuGet 包 SHA-256 为 `ef128016dd1e51c59178c827ed5b8aa3322c57afa8675d930f8109505542ad74`。目标机要有 WebView2 Runtime。SDK 头文件和 x64 Loader 由 CMake 再校验。
3. 需要 Godot 时从 [4.4.1 官方模板包](https://github.com/godotengine/godot-builds/releases/tag/4.4.1-stable) 提取 `templates/windows_release_x86_64.exe`。可与 macOS 复用同一份校验过的 TPZ。CMake 检查发布模板和 PCK 的固定摘要，PCK 可用 `PHUB_GODOT_PCK` 指向相同内容的副本。Godot 的独立配置将用户目录设为 `PHub/Godot/<id>`。在 `host-app/native/rig-runtime` 另运行 `cargo rustc --lib --locked --release --target x86_64-pc-windows-msvc --crate-type=cdylib`。将 `target/x86_64-pc-windows-msvc/release/phub_rig_runtime.dll` 放在 Windows Rig 静态库旁，或用 `PHUB_GODOT_DLL` 指定文件绝对路径。使用相同源码编译宿主静态库和扩展 DLL。
4. 需要 Lynx 时参见 [Lynx 说明](helpers/lynx/README.md)。媒体库开关为 `PHUB_BUILD_WINDOWS_MEDIA`，单独开启媒体库不会增加账号授权或视频站点。优先使用新的构建目录，移除选项时清空对应 CMake 缓存值。
5. 可在 flutter 目录为已生成的 x64 项目配置以下选项。只保留已准备依赖的行。

```powershell
cmake -S windows -B build/windows/x64 `
  -DPHUB_WEBVIEW2_SDK=C:/sdk/webview2 `
  -DPHUB_GODOT_TEMPLATE=C:/sdk/templates/windows_release_x86_64.exe `
  -DPHUB_WINDOWS_LYNX=ON -DPHUB_LYNX_SDK=C:/sdk/lynx_sdk_windows_x64.zip `
  -DPHUB_WINDOWS_STORAGE=ON -DPHUB_WINDOWS_SMOKE=ON
cmake --build build/windows/x64 --config Release --target INSTALL
```

构建顺序为先链接独立 EXE，再生成当前构建配置的摘要头文件，最后编译宿主。签名或修改子进程文件后须重新生成摘要并构建宿主。分发前另行核对各 SDK 和样例的许可证。

## 验证边界

在 Windows 源码目录设置 `JSON_INCLUDE` 指向包含 nlohmann/json.hpp 的目录，`PHUB_RIG_LIB` 指向本机编译的 Rig 静态库，运行 `bash tests/check_sessions.sh`。测试使用 C++17、Python 3 和 Bun，覆盖审核表、多包资源选择、服务、对局、角色和公开回放。

在 Mac 设置 `FLUTTER_ROOT`、`ZIG`（0.13）、`CMAKE`，可同时传入上述 WebView2 SDK、Godot 模板与 PCK 的绝对路径。运行 `bash check-runner.sh` 检查 Windows C++ 对象、资源、x64 辅助程序、GUI 子系统和 PE 导入表。交叉测试从 windows.py 的实际导出表生成临时导入库，跳过最终 MSVC DLL、Flutter 链接及真机执行。交叉构建的测试 EXE 使用空摘要，不可直接作为发布程序。业务服务、Lynx 和媒体分别有自己的验证脚本。

Windows 真机需在安装目录执行 `PHubSmoke.exe phaser-stars`，其余入口分别替换最后一个参数。此测试直接使用原生管理器，在未加载 Flutter 的情况下覆盖打开、就绪、复用、重复关闭、旧代次拒绝和启动时关闭。再从宿主验证多窗口、快捷键、焦点、任务栏、宿主关闭后游戏继续运行、异常退出、篡改包拒绝、缺少 WebView2 运行库，以及每台设备的画面、性能和输入。

## WebView2 存档与生命周期

构建时 Bun 将仓库内共享的 `sdk/minigame/src/android-adapter.ts` 编译成浏览器脚本。已校验的 HTML 和此脚本作为两份只读资源嵌入独立 EXE，纳入宿主的运行器摘要。需要支持 `ICoreWebView2_18` 的 WebView2 Runtime。缺少对应接口或无法创建浏览器环境时回报 `webview2_missing`，不会改用系统浏览器。

需要通过公开市场独立更新的 Web 项目，须在审核清单中同时配置 `marketId` 和 `updateKey`。未配置的项目只运行内置页面。线上版本须为竖屏、无引擎的单文件 HTML。宿主只请求固定来源的 `index.html`，按原摘要或 `phub-web-v1` 签名验证。下载、启动和子进程接收只读内存时均检查替换内容。更新不替换 SDK、修改权限或开放外部 URL。签名失效或本地副本损坏时拒绝启动该副本，可通过下载管理移除后回到内置版本。

在 windows 目录运行 `bash tests/check-approval.sh web` 验证签名、应用身份、运行器类型和时效。Windows 上使用 MSVC 开发者终端执行 `python tests/approval_fixture.py`，检查系统验签和跨进程只读映射。

每次启动生成独立的随机 HTTPS 地址和会话标识，仅允许一次本地根文档请求。原生层在文档开始时注入 SDK，禁止外部导航、子框架、弹窗、下载、外部协议、权限请求和宿主对象。只接收顶层 WebView 发出的字符串消息，同时校验当前文档、消息来源、会话、递增序号、消息类型与字段。消息不包含账号、文件路径或登录凭据。

`meow-html` 使用分账号存档和浏览器目录。游客沿用 `%LOCALAPPDATA%\PHub\GameSaves\windows-guest-v1\meow-html.json`，登录后由原生宿主通过继承管道传递账号目录摘要。每次 `tt.setStorageSync` 或 `tt.removeStorageSync` 发送完整镜像，原生层核对连续版本号和 64 KiB 上限，刷新到临时文件并原子替换后才确认。关闭时通知隐藏与刷新，等待最后一批写入和 `flushed`，最多两秒。未确认或存档写入失败时辅助进程返回非零。浏览器数据目录独立于宿主，按应用复用，文档来源随会话变化。

在 windows 目录设置 `LLAMA_SRC` 或 `JSON_INCLUDE`（包含 nlohmann/json.hpp 的目录），运行 `bash tests/check_web.sh`。此测试在 Mac 上执行 C++ 消息校验和 Node 中的真实 SDK，通过双向消息验证初始化、隐藏、恢复、关闭时写入、重开、删除和独立初始数据。它使用内存存档及模拟浏览器事件。另运行带 `PHUB_WEBVIEW2_SDK` 的 `bash check-runner.sh`，检查 Windows PE 中的两份资源、导入表及原生存储代码链接。

启用 WebView2 和 `PHUB_WINDOWS_SMOKE` 后可在 Windows 上执行 `PHubWebStoreTest.exe`，它仅在新建的临时目录测试存档读写、独立目录、超限及替换失败后保留旧存档。

仍需 Windows 真机验证实际浏览器消息时序、弹窗和外联拦截、Win32 文件替换、窗口关闭与内容进程异常恢复。当前只开放内置单文件 HTML 样例，未提供通用下载包、独立 meow-tt 多文件包、跨账号存档或通用 Agent 桥。

## Godot 陪玩和帮玩

Lynx 和 Godot 共用 Rust v3 任务服务。每次启动由原生界面独立授权，账号、应用标识、实例和存储目录由宿主提供。后台仅接受已打开实例的轮询、工具回调和取消。关闭或切换账号会取消该实例的网络请求并释放 Rust 会话。模型凭据保留在 Windows 传输层，图片下载仅允许签名的 Cloudflare R2 HTTPS 地址，禁止重定向，最多 12 MiB。

安装目录的 `godot/` 下包含 `PHubGodot.exe`、`PhubGame.gd`、`PhubRig.gdextension` 和 `phub_rig_runtime.dll`。配置时检查 DLL 的 Windows x64 格式、扩展入口和配置映射。启动前校验四个文件及游戏包的摘要，游戏生命周期内持有只读句柄。扩展和宿主使用独立匿名管道，管道端点通过专用继承句柄传入，控制台输出不参与握手。宿主校验 4.4.1 扩展握手、首帧和公开快照后报告就绪。

只有编入审核表并通过启动校验的 Godot 游戏才显示宿主操作栏。点击“陪玩”并确认后，游戏窗口可展示所选角色对公开事件的回复。支持 PHUB_AGENT emit，静默事件只保留到下一次普通事件或 30 秒。旧版游戏只发布分数和局面时，按相同限流规则触发陪玩。伴随事件的上下文只能引用最新公开字段。切出窗口、停止或退出游戏会撤销授权并取消未完成任务。

提供合法候选动作的游戏还可选择“帮玩一步”。每次确认后宿主请求暂停。独立的 Rust 会话校验发布序号、局面和有序候选集，本地 Rig 只能在该集合内选择。宿主再次检查账号、前台窗口和本次授权，只有 Rust 接受任务结果并一次性消费动作 ID 后才写入 act，由 SDK 在恢复时执行。取消、超时、候选变化或重复快照均不能下发动作。MSVC 构建的 PHubSmoke 链接相同的 Rust 传输层，不创建授权控件，也不调用模型。非 Windows 交叉检查编译完整接入对象，链接的独立探针不含 Godot。

## GitHub Actions 测试包

推送版本标签或手动运行 [Host packages](../../../.github/workflows/host.yml) 后，在对应运行的 Artifacts 下载 PHub-windows-x64 压缩包。解压整个目录，在 Windows x64 上打开 phub_desktop.exe，保留同目录的 DLL 和 data。附件保留 14 天。

这是未签名的独立宿主 Release 构建，默认使用空审核清单和访客模式。未预装模型，也未配置可选应用运行器。CI 校验安装目录中的关键文件，窗口、设备和应用功能需另行回归。
