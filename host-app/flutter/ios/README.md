# PHub iOS 设备版

Flutter 统一显示主页和应用任务列表。UIKit 的 RuntimeHost 持有独立游戏页面并管理生命周期。点击任务会回到 Flutter 应用页，游戏实例保留。接星星沿用 QuickJS 和原生 Canvas 2D。黑猫换牌通过系统 WKWebView 访问随签名 App 分发的单个 HTML 页面。iOS 当前只实现应用内任务切换，未接 iPad 多窗口、系统任务卡或进程恢复。

Flutter 统一通过 `phub/ios-runtime/v1` 打开原生任务。先调用 `catalog` 查询可用 ID，再调用 `open`，例如 `{"id":"phaser-stars"}`。无参数启动、外部路径和目录外的 ID 都会被拒绝。用 `snapshot` 恢复任务状态，调用 focus 或 close 时传入 `id` 和最近一次状态的 `seq`。打开返回状态，真实绘制回调再报告首屏，关闭携带序号以拒绝过期请求。运行器不接收外部包路径、网址或密钥。Web 会话使用非持久网站数据，存档按账号和应用隔离，原访客目录保持不变。业务通道支持访客、角色创建与编辑、删除、历史、偏好设置、朗读和取消。可在本目录运行 `bash check-roles.sh` 验证访客角色存储。系统允许使用 Foundation Models 时开放本地文字对话。可选的 [Qwen 运行库](../../native/rig-runtime/README.md)支持下载或导入文字模型和视觉投影文件。安装完成后可在 Flutter 对话模型页对 Qwen 测速。文字推理默认优先使用可用的系统模型，也可按账号选择 Qwen。图片只发送给本地 Qwen。内置市场可管理已签名的离线样例，通过 `bash check-market.sh` 在 Mac 验证目录、安装和启动校验。宿主签名包限定运行器和权限。已绑定审核公钥的普通 Lynx 应用可以使用单独签名的脚本更新。与 Mac 共用邮箱登录和钥匙串。配置 WORKBENCH_AUTH_ORIGIN、WORKBENCH_AUTH_KEY（公开客户端键）和 WORKBENCH_RELEASE_ORIGIN 后开放邮箱登录、注册、重置邮件、资料与头像编辑和兑换。移除角色后可从全部历史接续或删除对话。暂未接入云端推理和实时语音。

## 构建

锁定的 liquid_glass_widgets 插件要求 iOS 15。安装 Rust 1.101.0 及 aarch64-apple-ios 目标后，在 Flutter 目录依次执行 `flutter pub get`、`bash ../native/phaser-runtime/tools/ios.sh` 和 `python3 native/phaser/fixture.py --embed`。Phaser 的设备库需要重建，确保 QuickJS 内部符号不会与 Lynx 的 PrimJS 冲突。还需要 bun、iPhoneOS SDK 和 Rig 静态库。以下命令在本目录执行。Rust 工具链需满足 rig-runtime/Cargo.toml。

```sh
rustup target add aarch64-apple-ios
(
  cd ../../native/rig-runtime
  cargo build --release --locked --target aarch64-apple-ios
  mkdir -p out/ios
  cp target/aarch64-apple-ios/release/libphub_rig_runtime.a out/ios/
)
bash packages.sh .generated/package
(cd .. && flutter build ios --release --no-codesign)
bash check-link.sh
```

Xcode 的 Native runtimes 构建阶段会将 Rig 静态库链接到单独的 PHubRig.framework，避免两个 Rust 静态库的全局符号冲突。该阶段还会校验并打包游戏资源。手工链接检查允许通过 `PHUB_PHASER_IOS_DIR` 和 `PHUB_RIG_IOS_DIR` 指定已有的设备静态库目录。脚本分别链接 Runner 和无 Flutter 依赖的 NativeSmoke，检查 Mach-O 目标平台，并对 XCTest 做类型检查。它不会安装或运行 iOS 程序。另有 `bash check-rig.sh` 使用 macOS 的 Rig 静态库验证同一适配器的确定性回调和取消路径。

## 对话引擎

默认使用本地引擎。客户端配置完整且已登录时，可以手动选择 PHub 云端。iOS 与 macOS 共用云端请求和事件解析，只有收到完整回复后才写入历史。PHub 云端可自动选择或指定模型，不接收个人本地角色。主动启用自定义 API 后，角色提示词和对话将发送至指定服务。图片和计分板查询仅在本地处理。切换账号或引擎会取消进行中的请求。

## 已审核的媒体网络预览

在已配置 Lynx 的开发构建中设置 `PHUB_IOS_DIRECT_PREVIEW=1` 可嵌入审核表的媒体预览。旧环境变量 `PHUB_IOS_BILILITE` 仍可使用。打包脚本逐个读取 `miniapps/<id>/dist/main.lynx.bundle` 与 `src/app.json`，校验两个文件的 SHA-256。若变更了样例，需要重新审查对应的网络声明及运行包。未配置开关时会清掉旧的预览资源。

授权仅在页面内存中有效。可以在 Flutter 权限页查看和撤销整页网络授权。图片只接收页面内的临时句柄和内置 PNG。网络播放支持主备 MP4 和分轨。此路径尚未编译、签名或实机验收。NSURLSession 最终连接的地址校验限制见 [Apple 直连说明](../native/apple/README.md)。

## 可选 Lynx 4.3.0

`python3 prepare-lynx.py --dir <压缩包目录>` 校验[官方 4.3.0 发布包](https://github.com/lynx-family/lynx/releases/tag/4.3.0)中的 Lynx、LynxBase、LynxServiceAPI、PrimJS 四个 `名称-4.3.0.xcframework.zip` 及 `Lynx-4.3.0.zip` 中的运行时 JS。使用 `--download` 可下载缺失的归档。准备成功后生成本地 xcconfig，缺省构建不会请求外网或展示 Lynx。

从 Flutter 目录准备 ICE-X、本地 PSL，然后回到本目录重跑资源和链接检查。要包含 LibreTV，可在同一输出目录另行准备 libretv。打包会校验模板和清单摘要。扫码与市场按当前账号核验实际脚本，项目绑定和权限来自发行审核表。LibreTV 在用户确认后可以按账号保存设置，撤权时保留已提交的数据。这些离线模板均没有网络和视频权限。上面的 BiliLite 预览使用独立的授权与能力声明。

```sh
export MINIAPP_OUTPUT="$PWD/build/miniapps"
(cd ../../../miniapps && bun tools/check-miniapps.ts ice-x)
# 可选
(cd ../../../miniapps && bun tools/check-miniapps.ts libretv)
mkdir -p build/apple-direct
python3 native/apple/suffixes.py "$JAVA_HOME/lib/security/public_suffix_list.dat" build/apple-direct/public_suffix.txt
cd ios
bash packages.sh .generated/package
(cd .. && flutter build ios --release --no-codesign)
bash check-link.sh
```

### 本地游戏角色与对局回放

ICE-X 事件陪玩使用当前对话模型。选择 PHub 云端或自定义 API 时无需下载本地模型。配置 PHUB_IOS_LLAMA_LIB 和对应的 LLAMA_SRC 后，ICE-X 可以请求小皮使用本机模型给出建议或代操作。离开游戏、退到后台或点撤权即停止。模型未安装时，先在宿主的对话模型页安装 Qwen。

如需《静音七秒》，在 Flutter 目录使用 PHUB_SEVEN=1 bash native/seven.sh build 准备已审核的资源，打包时同样设置 PHUB_SEVEN=1。构建脚本复用 macOS 的脚本和摘要校验。对局可以参与或旁观，最后的玩家投票由本人确认。Flutter 的最近使用支持恢复未完成的对局，已有游戏窗口时需先关闭该窗口。已完成的对局可在对局回放中查看公开步骤、证据和结果，或删除回放。存档按账号隔离，游戏不接收本地模型路径和登录凭据。配置 PHub 服务且已登录时，游戏可以单独申请实时语音陪玩。仅当前台游戏、账号、对局句柄及麦克风权限均有效时连接。麦克风声音与公开案情将发送到 PHub 服务，离开页面、暂停对局、撤权或音频中断时停止。音频路由和首次授权流程待真机验证。

## Godot 离线运行器

iOS 15 及以上可在构建时设置 PHUB_IOS_GODOT_WEB=1。使用 [Godot 4.4.1 官方导出模板](https://github.com/godotengine/godot-builds/releases/tag/4.4.1-stable)的单线程 Web 版本。PHUB_GODOT_TPZ 指向本地完整模板归档，PHUB_GODOT_PACK 指向与 macOS、Windows 相同的原始 Orbit Tap 包。未指定路径时使用 macOS 构建脚本的默认位置。脚本只读本地文件，核对归档 SHA-512 和 PCK 的长度、版本及 SHA-256。未开启时清除该入口的暂存资源。

PHOrbitController 在独立的临时 WKWebView 中启动 WebAssembly 引擎。只允许打开内置页面，按顺序提供固定引擎字节，不开放网络和外部游戏。游戏通过 PhubGame 发布状态，公开分数与暂停状态由宿主校验，Agent 上下文走与 macOS 相同的 AgentPage。必须收到合法初始状态和绘制通知才报告首屏。切后台暂停，关闭或切号销毁任务。Flutter 沿用原有任务列表。

此入口尚未编译或真机验证。需用已校验资源检查 WebKit 的 WebGL 2、脚本加载、触摸、安全区、音频和多次重开。原生 libgodot 仍有下面的版本限制。

## 原生 Godot 兼容性探针

`bash check-godot.sh /path/to/orbit-tap.pck` 用 iPhoneOS 编译独立探针，在 Mac 对已固定摘要的 PCK 运行头部和版本校验。[SwiftGodotKit v4.7.3.1](https://github.com/migueldeicaza/SwiftGodotKit/blob/v4.7.3.1/Package.swift) 采用 Swift tools 5.9、iOS 17 与 libgodot v4.7.3-rc-swiftgodotkit.1。现有包要求精确的 4.4.1。探针只检查兼容性，不加载游戏，不等同于 SwiftGodotKit 样例或真机测试。Runner 未接入该框架，不公布 Godot 能力。后续需独立验证同源重导出、PhubGame、触摸与安全区、声音、前后台和多次创建销毁。

## 工作台公开市场

配置 WORKBENCH_RELEASE_ORIGIN 后，Flutter 市场页合并本地目录与分页公开条目。与 macOS 共用 PublicMarket 校验发布源和清单。默认只安装和已签名内置资源相同的脚本。显式绑定项目与审核公钥的普通 Lynx 应用可按[独立更新协议](../native/distribution/README.md)安装审核通过的替换脚本。账号切换、任务占用和并发写入由 DeviceMarket 校验。凭证损坏或过期时需移除下载或恢复内置版本。未配置发布源时仍可使用内置目录。

可在 Flutter 目录执行 `bash native/tests/check-lynx-approval.sh` 验证安装、跨账号、重启、扫码、篡改拒绝及回退。测试使用临时审核密钥，实际 iPhoneOS 链接需另行执行上述构建步骤。
