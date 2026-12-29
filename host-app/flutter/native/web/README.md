# Apple 内置 Web 小游戏

本目录支持多个独立的单文件 HTML 游戏。[资源脚本](fixture.py)核对仓库中 index.html 的固定 SHA-256，并从共享 MiniGame SDK 构建文档启动脚本。通过 PHUB_WEB_PROJECTS 指向包含各项目目录的根目录，每个应用按审核 ID 读取 index.html。仅单包时兼容 PHUB_MEOW_HTML。iOS 在签名前执行 `python3 native/web/fixture.py "$APP/PHubApps"`。

macOS 在 host-app/flutter 运行 `bash native/web/embed.sh "$APP"`。将独立的 PHub Web.app 放进已暂存的客户端，然后由宿主完成外层签名。辅助进程只接受已审核的 Web 应用 ID 和可选的 64 位小写十六进制本地账号键。宿主向标准输入写入 focus 换行可激活窗口，关闭管道会先通知小游戏隐藏和刷新存档，等待完成或最多两秒后退出。业务层只输出固定状态标识。

[PHWebSession](PHWebSession.mm) 是 iOS 和 macOS 共用的 WebKit 适配器。每次挂载使用新的非持久化数据存储、随机 URL 与会话标识，桥接层校验 WebView、主框架 URL、版本、会话、序号及消息结构。存档按原生指定的账号与应用隔离，每次最多写入 64 KiB。只提供经核对的 HTML，其他导航、窗口及远程资源均未开放。内容安全策略阻止外部联网和子框架。本例未实现通用网页下载包、媒体 Range、tt 资源读取或依赖不透明来源的远程桥接。

宿主在挂载时通过 `recentProgressV1` 声明独立数字上报能力。校验页面、主框架、会话及递增序号后，前台页面可发送 `recentProgress`，载荷只含请求 ID 和数字进度帧。结果通过 `agentResult` 返回。运行 `bash native/tests/check-web-update.sh` 可验证临时签名网页的进度、回执、存档和回退。

## 局域网联机

已审核的 Web 与 Phaser 游戏共用[授权和会话管理](../phaser/AppleLan.h)。宿主通过 `lanV1` 声明支持，只有创建、查找或加入房间可以触发原生授权。拒绝后本次打开期间不会再次询问。房间由宿主绑定到已审核的应用标识，页面隐藏或关闭时停止网络活动。网页继续使用 `connect-src 'none'`，不开放通用地址、端口或网络请求。

iOS 只启用单播。无法自动发现时，可输入对方的局域网或 Tailscale IPv4 地址。需要验证授权、隔离和消息回传时，在 Flutter 目录运行 `bash native/phaser/check-apple-lan.sh --ios`。该测试不打开网络或界面。实际权限提示、发现与双端对局仍需在设备上验证。

## Web 窗口与存档验证

在有图形会话的 Mac 上运行 `bash native/web/smoke.sh` 可测试实际独立窗口。脚本另行编译带测试代码的临时版本，依次测试单人开局、暂停恢复、导航拦截、存档刷新、同一账号重开和另一账号隔离。正式嵌入脚本不启用测试代码。

当多个窗口同时打开时，游戏可能在 load 之前失去焦点，SDK 会停止所有游戏计时器。宿主在收到 ready 之后要求 WebKit 输出低分辨率截图。只有截图中包含有色差的实际内容才报告 firstScreen，截图不落盘。独立测试在挂载前主动发送 hide，验证失焦时的首屏，同时不恢复游戏计时器。

已配置 marketId 和 updateKey 的审核项目可用 phub-web-v1 签名替换内存中的 index.html。更新沿用原有权限和内置 SDK。运行 bash native/tests/check-web-update.sh 可验证更新和回退，运行 bash native/tests/check-web-scenes.sh 可检查不同页面的首屏判断。

独立验证消息与资源边界可执行以下命令。

```sh
cd native/web
python3 ../distribution/review.py generate
python3 fixture.py ../../build/web-fixture
xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -framework Cocoa -framework WebKit -framework Security PolicyTests.mm -o ../../build/web-policy
../../build/web-policy ../../build/web-fixture/meow-html/index.html
```
