# MiniGame SDK · Phaser 3.90.0

## 双人局域网房间

在 WebView 和原生 Phaser 里先检查 `phub.lan?.available === true`，旧宿主隐藏联机入口。首次调用建房、查找或加入时，系统询问用户是否允许这次联机。拒绝后本次运行不再询问。请在玩家操作时调用，保留单人入口。

- `const off = phub.lan.onEvent(({event,value}) => { ... })` 订阅消息。退出房间时调用 `close()`，卸载页面时调用 `off()`。
- `host()` 报告一个或多个 `address`。另一端用 `browse()` 等待周期性的 `room` 事件，按 IP 去重。点击房间或手动输入后调用 `join(ip)`。iOS 使用单播，查找返回 `error/manual`。异地玩家自行连接 Tailscale，手填对方的 100.64.0.0/10 地址。
- 收到 `connected` 后以 `host` 或 `guest` 身份收发。`send(text)` 仅接受 1–960 字节的 UTF-8 文本，禁止 NUL。消息通过 `data` 按序交付。方法返回 true 只表示已向宿主发出请求，`error/busy` 表示发送窗口已满或操作过快。游戏需自行校验版本、席位、输入边界和进度，收到 `closed` 时暂停，重新连接需恢复或重开。
- 宿主隐藏即关房。只有宿主审核的应用标识相同才可互联，跨端内置包应使用相同的市场 UUID。通信使用固定 UDP 38746，支持私网 IPv4 及 Tailscale 地址，保守排除末段 0 和 255。无应用层公网中继、身份认证或加密，请仅与受信任的玩家联机，勿传凭据。房间协议不开放通用网络接口。

在 `host-app/flutter/native/shared` 以 C++17 编译 `LanRoomTest.cpp`，无参数时在本机私网接口验证两个实例。双机测试分别传 `host` 与 `scan`，也可替换后者为房主 IP。

[Android 最近使用进度](../recent-progress.md) 支持主动上报当前值和总量、百分比或清空进度。

## Android 原生 Phaser 画布

可在包根目录加入 `phub-viewport.json`，例如 `{"width":960,"height":640}`。这两个字段各出现一次，顺序不限，值为 1 至 4096 的整数。文件使用 UTF-8，最多 256 字节。除下述响应式标记外，不接受其他字段。将文件纳入资源索引，新增或改动后需要重新审核。不要把尺寸写进构建时重新生成的 `game.json`。

未声明时沿用 1080×540。声明无效时安装失败，旧包保留。固定画布继续按比例完整显示，输入和渲染共用逻辑坐标。

Android 1.1.33 起可用 `{"width":1080,"height":1080,"responsive":true}` 选择响应式窗口。宿主跟随系统方向，不锁定到默认的 `deviceOrientation`。画布缓冲区的尺寸固定，显示区域填满游戏窗口。通过 `tt.getSystemInfoSync()` 读取可用的 `windowWidth`、`windowHeight`，使用 `tt.onWindowResize(fn)` 和 `tt.offWindowResize(fn)` 监听尺寸变化。回调参数为 `{windowWidth,windowHeight}`。固定画布仍返回逻辑尺寸。

按窗口比例重排游戏，设计坐标尺寸为 W × H 时，映射到缓冲区的缩放系数分别为 width/W 和 height/H。Phaser 指针已经转换至缓冲区坐标，命中测试需要应用同一变换的逆。保留同一场景的游戏状态。

## 选择构建目标

| 需求 | 项目设置 | 运行环境 |
| --- | --- | --- |
| 开发新游戏、浏览器预览或走现有发布流程 | 保留默认 Web 目标，省略 `phub.runtime` | Workbench 浏览器预览及 Android WebView |
| 验证《接星星》脱离 WebView 运行 | 在独立构建中设置 `phub.runtime` 为 `phaser-native-v1` | Android arm64 专用调试宿主、Apple Silicon 本地桌面演示 |
| 验证原生 WebGL | 额外指定 `phub.renderer` 为 `webgl` | Android arm64 专用调试宿主开发预览 |

调试宿主分别固定[接星星 Canvas 摘要](../../shared/fixtures/minigame/phaser-canvas.sha256)与[轨道信标 WebGL 摘要](../../shared/fixtures/minigame/phaser-webgl.sha256)。自行更改脚本、配置或资源后，即使构建成功也可能无法启动。新游戏请先走 Web 目标。原生 Canvas 公开版本需经独立签名审核，WebGL 仅允许指定项目私有发布审核过的包，禁止回滚到原生版本。

[Flutter 参考宿主](../../host-app/flutter/README.md)也提供 iOS arm64 和 Windows x64 工程。这两端只使用编译时嵌入的可信《接星星》样例，支持本地触摸或鼠标、生命周期与音效，未接入 Workbench 分发。iOS 已链接 Runner，Windows 已交叉编译原生对象，均待实机验证。下表中需授权的能力不能假设可用。

## Android WebView 游戏账号授权

正式发布并通过审核的 WebView 游戏可从 `phub.auth` 调用[与小程序共用的账号接口](../miniapp/README.md#使用-phub-账号)。默认托管登录无需业务服务器或密钥。调用 `const { openId } = await phub.auth.signIn()` 获取本应用的用户标识。只有在用户主动点击并同意分享资料后，`phub.auth.signIn({scopes: ['auth_user']})` 才会返回昵称和头像。不要用客户端传来的 OpenID 验证服务端身份。

使用自己的业务后端时，在 Workbench 登记并审核专用 HTTPS 换码地址。登录时调用游戏宿主提供的 `exchangeCode`。用户拒绝资料授权、尚未登录或宿主不支持时，游戏应保留本地玩法。

```js
async function signIn() {
  if (!window.phub?.auth) return;
  const { authCode } = await phub.auth.login();
  return phub.auth.exchangeCode({ authCode });
}
```

宿主仅将当前页面签发、尚未过期的码以 `{"authCode":"…"}` 提交给已审核地址一次。请求使用 HTTPS 默认端口，不接受游戏自定义 URL、请求头、Cookie 或重定向。服务器应在后台完成换码，向游戏返回自己的 JSON 对象，媒体类型为 `application/json`，最大 64 KiB。请勿将 PHub 密钥、访问令牌或刷新令牌返回给游戏。换码失败后应重新申请一次性码。此接口不放开 WebView 的普通网络访问，原生 Phaser 和浏览器预览不提供正式授权。

## 项目配置

下面是原生目标的 `project.config.json`。在工作台的授权开发构建服务上显式开启 `PHUB_DEV_PHASER_NATIVE=1`。只生成本地测试夹具时，可用[运行库文档](../../host-app/native/phaser-runtime/README.md)中的脚本，在临时副本设置目标。

```json
{
  "phub": {
    "mode": "game",
    "engine": "phaser",
    "engineVersion": "3.90.0",
    "renderer": "canvas2d",
    "runtime": "phaser-native-v1"
  }
}
```

- 项目根目录以 `game.js` 为入口，横屏在 `game.json` 里配置 `"deviceOrientation": "landscape"`。业务使用 `import Phaser from 'phaser'`。原生宿主注入固定引擎，`Phaser.AUTO` 跟随包声明的渲染器，缺省为 Canvas 2D。Android 原生 WebGL 包在 `phub` 内设置 `"renderer": "webgl"`，可指定 `Phaser.WEBGL`。显式渲染器必须与清单一致。
- 构建器生成 [协议 1 清单](../../shared/fixtures/minigame/phaser-native.json)。`requires` 包含 `canvas2d`、`image`、`touch`、`audio` 和 `phaser-native-v1`，WebGL 额外要求 `phaser-webgl-v1`，`webOnly` 为 false。不能靠修改 Web 产物的清单转换运行时。
- 浏览器对原生目标只显示设备预览说明。要恢复 Web 预览，删除 `phub.runtime`、`phub.renderer` 及手工声明的原生能力后重新构建。原生启动失败不会自动执行 Web 版本。

## 原生游戏可用的接口

这里列出原生适配层支持的范围。包入口 [browser-adapter.ts](src/browser-adapter.ts) 和 [TTGameAPI](src/tt.ts) 描述 Web 环境，原生运行时由宿主加载 [Canvas 适配器](../../host-app/native/phaser-runtime/js/adapter.js)与[宿主 API](../../host-app/native/phaser-runtime/js/host.js)。游戏不需要导入这些适配器。

| 范围 | 用法与限制 |
| --- | --- |
| WebGL | [Android 原生 WebGL](../../host-app/native/phaser-runtime/README.md#android-webgl-开发预览)支持纹理、着色器、管线、遮罩及部分后处理。每个游戏的逻辑资源上限为 96 MiB、1024 个对象。|
| Canvas 与输入 | 用 Phaser 的 Canvas 渲染器、FIT 和 pointer 事件。支持 TileSprite、图案、渐变、阴影、虚线、图像平滑和文字测量。当前样例使用 1080 × 540，每帧完整清屏重绘。Android 默认提供两个触点，可配置 input.activePointers，支持外接键盘的字母、数字、功能键、方向键及常用控制键。Android 的 Skia GPU 加速对业务透明，初始化不可用时保留 CPU 路径。 |
| 资源 | 通过 Phaser Loader 加载包内相对路径的 PNG、JPEG、静态 WebP、JSON、二进制文件和 WAV。Android 的 Phaser Sound 支持播放、暂停、恢复、停止、音量、速度、定位和循环。保留子目录与文件名大小写。禁止外链、越级路径、HTML 入口及非空 `mediaHosts`。只提供样例所需的布局兼容，不能依赖通用 DOM、浏览器网络或文件系统。 |
| 系统与生命周期 | `GameGlobal`、`tt.getSystemInfoSync()`、`tt.onShow/offShow`、`tt.onHide/offHide`。宿主负责暂停时钟和取消触点。不要在恢复时重复创建 Phaser.Game。 |
| 存档 | 先检查 `tt.canIUse('setStorageSync')`，授权后使用 `getStorageSync`、`setStorageSync`、`removeStorageSync`。整个 JSON 存档上限为 64 KiB UTF-8。桌面演示没有持久存档。 |
| 原生游戏就绪 | 调用 `phub.game.ready?.()` 通知宿主已准备好。仍需实际提交首帧。无计分游戏无需创建局号或分数。 |
| 最近使用 | 前台调用 `await phub.agent.setRecentProgress({current:2,total:9})`，也支持百分比和清空。详见[进度接口](../recent-progress.md)。 |
| 旧版计分状态 | `phub.game.snapshot({ phase, round, score })` 或 `phub.game.emit(name, { round, score })`。事件名为 `score` 或 `settlement`。只公开局号、阶段和得分。 |
| 陪玩 | 用 `phub.agent.supportsContext()` 探测，再调用异步 `init`、`updateContext`、`emit`。能力可用不代表用户已开启陪玩。处理拒绝和页面关闭，游戏应能独立运行。桌面演示不提供陪玩。 |

旧版计分状态的阶段为 `play` 或 `end`。局号为 0 至 10000 的整数，分数为 0 至 1000000 的整数。同局分数不能倒退，终局去重。重开时递增局号再清零。以下片段说明上报顺序，实际调用应放在对应游戏事件里。

```js
phub.game.snapshot({ phase: 'play', round: 1, score: 0 });
phub.game.emit('score', { round: 1, score: 1 });
phub.game.emit('settlement', { round: 1, score: 3 });
phub.game.snapshot({ phase: 'play', round: 2, score: 0 });
```

## 接入与排查

Android 需要 `-PminiGameSandbox -PphaserNative` 构建的专用调试包。APK 只带引擎，不内置 Phaser 游戏。登录项目所有者账号后可以扫码运行私有版本。开发分发需要有项目访问权限和支持原生目标的宿主。宿主在启动前重新校验文件列表、文件摘要及固定索引。

| 现象 | 检查项 |
| --- | --- |
| 开发清单返回 426 | 宿主需要同时声明 `X-Phub-MiniGame: 1` 和 `X-Phub-Phaser-Native: 1`。WebGL 包另需 `X-Phub-Phaser-WebGL: 1`。请求头只协商能力。 |
| 构建器拒绝浏览器 API | 根据文件和行号去掉不支持的依赖，或为浏览器单独构建 Web 目标。 |
| 校验失败 | 用原始样例重新生成夹具，核对客户端版本与可信文件索引。不要用下载包中的摘要覆盖宿主信任值。 |
| 画面性能异常 | 查看 Android 日志 `PhaserRender`、测试报告的 `gpuFrames` 及系统实际呈现间隔。详见[性能采样说明](../../host-app/native/phaser-runtime/README.md#android-gpu-呈现与性能测量)。 |

开发 SDK 时，在本目录运行 `bun run typecheck` 和 `bun test tests`。Web 测试与原生真机验收分别执行。

## 只读陪玩提示

从 `@phub/minigame/advice` 导入 `adviceFields`。应用在生成当前公开状态时调用
`adviceFields("zh", first, second)`，把返回值展开到同一份 AgentContext 快照。
Godot 使用 `Phub.agent_advice_fields(locale, first, second)` 和 `Dictionary.merged`。
按场景选择语言和建议内容，保留原有状态字段，快照总共最多 20 项。

字段 `phubAdviceV1` 为语言标签，`phubTip1` 和 `phubTip2` 为两条不同的纯文本，
每条 1 至 80 个 Unicode 码点，禁止控制字符、格式字符和换行。无效输入返回空字典。
当前 Android 本地陪玩只从本次事件选一条显示。旧版或不支持的宿主可忽略这三个字段。
它们不触发游戏操作，不表示用户确认，也不应含私密状态、密钥或可执行指令。
