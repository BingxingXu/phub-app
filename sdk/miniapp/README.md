# MiniApp 账号授权、网络会话和原生视频

[Android 最近使用进度](../recent-progress.md) 支持主动上报当前值和总量、百分比或清空进度。

## 使用 PHub 账号

### 托管登录（默认）

在「应用设置 → PHub 登录」填写用途和隐私政策，申请基础登录。通过审核并公开发布后，从支持 `signIn` 的 Android 宿主打开正式版本。无需业务服务器、换码地址或客户端密钥。Android 1.1.28 及更早版本不支持此接口。

```ts
import { getHostCapabilitySDK } from './host';

const { auth } = getHostCapabilitySDK();

async function signIn() {
  const { openId } = await auth.signIn();
  return openId;
}

// 仅在用户主动点击“使用 PHub 头像”后调用
async function shareProfile() {
  const user = await auth.signIn({ scopes: ['auth_user'] });
  if (!user.authSuccessScopes.includes('auth_user')) return;
  return { nickname: user.nickname, avatarUrl: user.avatarUrl };
}
```

- `signIn()` 默认只读当前应用的 `openId`，同一账号在不同应用中的标识不同。它和原来由服务器换码取得的 `open_id` 一致。可用它区分本地存档，不能把客户端提交的 OpenID 当成服务端身份凭证。托管登录不会自动同步业务数据。
- 昵称和头像需要应用申请 `auth_user` 且用户同意。若审核仅批准基础登录，结果的 `authErrorScopes` 包含 `auth_user`，没有资料字段。用户拒绝时捕获 `permission_denied`，保留已建立的基础登录。邮箱、手机号、跨应用标识和网站登录请使用业务后端模式。
- 宿主在请求时自动刷新账号会话，令牌不会交给页面。`checkSession()` 检查当前账号、发布版本和基础授权，不重新申请权限。退出、撤销或切换账号后清理页面缓存。用户主动重新登录时再次调用 `signIn()`。遇到 `account_required` 请引导用户登录 PHub，旧宿主返回 `unsupported` 时保留本地功能。
- `logout()` 撤销本应用全部授权，PHub 账号保持登录。单独调用 `revoke('auth_user')` 可撤销资料分享，保留基础登录。

### 自有业务后端

选择「使用自己的业务后端」以生成客户端密钥。已有应用继续使用原来的配置和 `login()`。改回托管登录会使旧密钥、回调和换码地址失效，切换模式须重新审核。

在 Workbench 申请所需权限并登记用途和隐私政策。审核通过后，从支持 PHub Auth 的 Android 宿主打开正式发布包。宿主用已验证包确定应用和发布版本。开发者密钥只保存在业务服务器。

先用 `login()` 取得基础登录码，再按需申请可选权限。例如，在用户点击“使用 PHub 头像”时请求 `auth_user`。用户拒绝时保留原有基础登录。示例中的业务域名需要替换并加入网络白名单。

```ts
import { getHostCapabilitySDK } from './host';

const { auth, network } = getHostCapabilitySDK();

async function signIn() {
  const { authCode } = await auth.login();
  return network.request('https://api.example.org/phub/sign-in', {
    method: 'POST', json: { authCode },
  });
}

async function readProfile() {
  await auth.getAuthCode({ scopes: ['auth_user'] });
  return auth.getUserInfo();
}
```

- `login()` 默认申请 `auth_base`。除手机号外，`getAuthCode({scopes})` 自动补充 `auth_base`。成功结果含 `authCode`、`expiresIn`（秒）、`authSuccessScopes` 和 `authErrorScopes`。授权码五分钟内可用一次。业务服务器使用应用凭据和 HTTP Basic 向主站 `POST /oauth/token`，表单字段为 `grant_type=authorization_code` 和 `code`，再建立自己的会话。
- 已获得 `auth_user` 后，`getUserInfo()` 返回 `{nickname, avatarUrl}`。`auth_email` 和经批准的 `auth_union` 用于服务端读取邮箱和同组标识。仅在用户单独点击时调用 `getPhoneNumber()`，每次都要确认。由业务服务器将一次性码作为表单字段 `code` 提交到 `POST /openapi/v1/user/phone`。未验证号码会返回 `phone_unavailable`。
- `getSetting()`、`openSetting()` 和 `revoke(scope?)` 都返回 `{granted}`。`openSetting()` 打开原生授权管理。省略范围或撤销 `auth_base` 会撤销当前应用全部权限。`logout()` 同样撤销本应用的全部授权，PHub 宿主账号保持登录。业务会话须由开发者自行清除。
- `checkSession()` 的 `valid` 表示当前账号是否仍授予本应用基础权限。通过 `const off = auth.onAuthStateChange(({type}) => { … })` 监听 `grants_changed`、`account_changed` 和 `logged_out`。组件卸载时调用 `off()`。
- 游客可调用 `getAnonymousId()` 获取仅限当前应用及安装的 `{anonymousId}`。该值不能证明登录身份，也不得自动合并到 PHub 账号。遇到 `unsupported`、`app_unavailable` 或 `account_required` 时保持本地功能可用。遇到 `permission_denied` 时尊重用户选择。请勿将授权码、密钥、令牌或换码响应写入日志。

## 网络会话与原生视频

现有 `network.createSession(url)` 保留精确同源行为。单源 `<HostVideo src={url} type="mp4" />` 和 `type="hls"` 也沿用原接口。下面的扩展需要宿主声明相应的版本和用户授权。参见[共享契约](../../shared/contracts/network-media.schema.json)与[测试用例](../../shared/fixtures/host/network-media.json)。

## 声明与能力协商

在项目的 `app.json` 中声明需要的权限范围，并在既有网络白名单中声明使用的主机。下例使用保留的示例域名。

```json
{
  "networkGroups": [
    {"id":"account","origins":["https://login.example.com","https://api.example.com"]}
  ],
  "mediaDomains":["cdn.example.org","*.media.example.org"],
  "hostCapabilities":{
    "required":["networkGroups"],
    "optional":["securePersistence","mediaHeaders","backupSources","splitTracks"]
  }
}
```

- `networkGroups` 最多 16 个组，每组最多 16 个精确 HTTPS 来源。同组各来源需有相同的可注册域名，仅允许默认端口。禁止通配符、IP、路径、凭据及公共后缀。每个来源同时受宿主网络授权约束。
- `mediaDomains` 可进一步限制媒体地址。精确域名只匹配自身，`*.media.example.org` 只匹配其子域，不包含根域。该配置不能扩大原有网络访问范围，也不会给 CDN 增加登录凭据。
- `required` 缺少能力时应用不可用。`optional` 缺少能力时由应用选择已授权的替代功能。宿主能力以 `capabilities[name] === 1` 为准，字段缺失和未知版本都按不支持处理。授权拒绝、撤销或过期需单独处理。独立音视频轨道要求 `splitTracks` 版本 1。

## 登录与清除

```ts
import { getHostCapabilitySDK } from './host';

const {network} = getHostCapabilitySDK();
const {capabilities} = await network.getSupport();
if (capabilities.networkGroups !== 1) throw new Error('当前设备不支持域组登录');
const session = await network.createSession('https://login.example.com', {
  group: 'account',
  persist: false,
});
const result = await session.request('https://login.example.com/confirm', {
  method: 'POST', responseType: 'status',
});
const {code, data} = JSON.parse(result.body);
if (code === 0 && data?.code === 0) {
  const profile = await session.request('https://api.example.com/profile');
}
// 用户点击退出时调用
await session.clear();
```

- 从原生页面的事件处理函数或后台 effect 发起授权。旧宿主、浏览器预览及不支持所请求能力的设备会返回 `unavailable`。域组登录不能自动回退到普通请求。
- 默认仅短期有效。`persist:true` 还需要 `securePersistence` 版本 1 和用户明确同意。恢复时重新调用 `createSession` 取得本页句柄，不能保存上次句柄，更不能传入应用任务 ID。
- 登录凭据交换必须指定 `responseType:'status'`。响应 `body` 只包含整数 `code` 和可选的整数 `data.code`。业务层负责扫码和轮询。不要自行构造 Cookie，不要在日志中记录二维码、完整播放地址、请求体或登录响应。
- 原生宿主根据 Cookie Domain、Path、Secure、过期规则及账号与应用范围处理凭据。仅限签发主机的 Cookie 无法跨子域共享。`clear()` 使本地句柄失效，已有请求的迟到结果也不可再用。服务端账号退出需按业务协议另行完成。

## 原生 MP4 与备用源

```tsx
import { HostVideo, type HostVideoSource } from './host-video';
import { getHostCapabilitySDK } from './host';

const {capabilities} = await getHostCapabilitySDK().video.getSupport();
if (capabilities?.mediaHeaders !== 1) throw new Error('当前播放器不支持原生请求头');
const sources: HostVideoSource[] = [
  {src:'https://cdn.example.org/video.mp4', headers:{
    Referer:'https://app.example.com/', 'User-Agent':'MiniApp/1'
  }},
];
if (capabilities.backupSources === 1) {
  sources.push({src:'https://a.media.example.org/video.mp4'});
}
const player = <HostVideo id="screen" type="mp4" src={sources[0].src}
  sources={sources} muted onFirstFrame={() => setReady(true)} />;
```

`sources` 仅接受包含完整音视频的单文件 MP4。按播放顺序提供 1 至 4 项，第一项必须与 `src` 一致。各源独立绑定可选请求头和 `sessionId`，后者只接受授权域组会话句柄，且对应目标必须在授权范围内。公共 CDN 源应省略 `sessionId`。媒体链接使用默认端口 HTTPS，禁止嵌入账号密码与片段。只接受 `Referer` 和 `User-Agent` 两个请求头，各最多 1024 个可打印 ASCII 字符。Referer 不能包含查询串。由宿主管理 Range、重定向和主备切换。传入 `sources` 时浏览器预览或旧宿主报告 `unavailable`，不转交浏览器。增强源暂停开放下载、波形和音频分析。

`HostVideo` 可通过可选回调 `onTimeUpdate(current, duration)` 接收原生播放器的进度和总时长，单位均为秒。只转发当前源的有效进度和正时长。拖动后以新进度为准，事件间隔由播放器决定。

### 授权播放与通用请求头

对于自有内容，宿主启用授权播放器后，`(await sdk.video.getSupport()).capabilities?.clearKey === 1` 表示支持单个 CENC MP4。由有权分发该媒体的内容方在本次会话提供 URL、KID 和 key。KID 和 key 分别为 32 个十六进制字符。不要把凭据放入 React 的 key、URL、诊断、缓存、持久化状态或 `playbackId`。

```tsx
<HostVideo id="screen" type="mp4" src={license.url}
  clearKey={{kid: license.kid, key: license.key}} />
```

来源仍须符合声明的 HTTPS 域名范围并获用户授权。只支持单一裸 `src`，可带 `playbackId`。不与 `sources`、双流、音频分析或旧 `cencKey` 混用。旧能力 `mediaDecrypt` 和新版 `clearKey` 分开协商，传入单个 key 无法满足新版要求。浏览器、未启用的宿主和参数不全的请求均返回错误。不会改由普通播放器打开同一地址。撤权、停止或换源后需重新授权。首版需在内存准备完整媒体，输入及输出各限 64 MiB。详见[构建、支持范围与验收](../../host-app/plugins/phub_media/native/README.md)。

`network.request` 的受控请求头最多 24 个，每值最多 4096 个可打印 ASCII 字符，名称和值合计最多 16384 字节。名称大小写不敏感，拒绝重复和名单外字段。常规请求可用 Accept、Accept-Language、User-Agent、X-Requested-With、Referer、Content-Type、Content-Encoding 和宿主审核的应用元数据字段。禁止手写 Cookie、Authorization、Host、Range 等字段。媒体取流继续使用独立的请求头和域名授权，不能借用 API 请求的头。

## 独立音视频轨道与清晰度

原生播放器另支持 `danmaku` 有界时间窗和 `onEnded` 自然结束回调。见[弹幕格式与连续播放约定](../../docs/video-analysis.md#小程序的清晰度弹幕与连续播放)。弹幕数据变化不会重建视频源。

宿主返回 `video.getSupport().capabilities?.splitTracks === 1` 时，可用 `splitTracks` 传一组独立的渐进视频、音频地址。每条地址必须能独立打开。该能力不解析 DASH 的 MPD、HLS 的 M3U8 或分片模板，也不包含自动码率切换。双轨和单文件主备源 `sources` 互斥。

```tsx
import { HostVideo, type HostVideoTracks } from './host-video';
import { getHostCapabilitySDK } from './host';

const {capabilities} = await getHostCapabilitySDK().video.getSupport();
const pair: HostVideoTracks = {
  videoSrc: {src:'https://cdn.example.org/video-720p.mp4'},
  audioSrc: {src:'https://a.media.example.org/audio.m4a'},
};
const player = capabilities?.splitTracks === 1
  ? <HostVideo id="screen" playbackId="clip-23" type="mp4" src={pair.videoSrc.src} splitTracks={pair} />
  : <HostVideo id="screen" playbackId="clip-23" type="mp4" src="https://cdn.example.org/combined.mp4" />;
```

- `src` 必须与 `videoSrc.src` 相同。音频与视频地址不能相同。每轨单独声明和验证 `headers`、`sessionId`，禁止借用另一轨的授权。使用请求头还需 `mediaHeaders`，使用会话还需 `networkGroups`。凭据不得经媒体跳转传递给未授权来源。
- 小程序选择画质后，一次更新同一个 `HostVideo` 的 `src` 和完整 `splitTracks`。保持组件、`key`、`id` 和 `playbackId` 不变。单文件与双轨互切时同步移除旧属性。SDK 等待新能力检查完成，再一起更新原生元素的播放参数。跨页面或卸载后重新创建播放器不保证保留进度。
- `playbackId` 是内容标识，同一视频各画质取相同值，换片或换集时必须改变。最多 128 个 UTF-16 码元，不能全为空白或包含控制字符。禁止使用播放地址、登录凭据或会话句柄。原生播放器只在内容标识相同且非空时尝试保留播放进度和暂停状态。
- 浏览器预览、旧版宿主和未启用分轨的设备拒绝双轨请求。应用可以像上例一样提前选择已有授权的合并文件。任意一轨失败时不自动丢弃失败轨，凭据过期或撤销后应停止播放并提示重新授权。增强轨道不开放下载、波形和音频分析。

## 播放中切换清晰度

Android、iOS、macOS 和 Windows 的原生播放器通过 `video.getSupport().qualityVersion === 1` 声明清晰度选择能力。未声明的宿主沿用默认源，新的查询和选择方法返回 `unavailable`。浏览器预览仍拒绝增强播放源。

四端的多分辨率 HLS 直接传主列表地址和 `type="hls"`。宿主根据 Android 的视频轨道或其他三端主清单中的 `RESOLUTION` 识别高度，提供 `auto` 和诸如 `720` 的选项。同高度只列一项。播放器的自动模式会随网络调整，查询返回的是选择模式。仅有一种分辨率时不显示菜单。

四端默认构建均可播放常规 HLS 点播和直播。Android 沿用 Media3，iOS、macOS 和 Windows 共用清单解析与分片读取逻辑。应用只需传入同一个 HLS 地址，无需提供独立的 `splitTracks`、密钥或业务回调。

- 直播按 `EXT-X-TARGETDURATION` 和媒体序号刷新。播放到窗口末尾时继续等待新分片，收到 `EXT-X-ENDLIST` 且最后一片播完才发送 `ended`。切换清晰度时按距直播边缘的时间对齐各档位。Apple 和 Windows 会在窗口交界或 `EXT-X-DISCONTINUITY` 处重新准备原生播放项，可能短暂缓冲。进度、时长和跳转位置相对于当前播放窗口。
- 外置音频由 `EXT-X-STREAM-INF` 的 `AUDIO` 属性关联到 `EXT-X-MEDIA` 音频组。三端依次优先选取默认轨、自动选择轨、第一条轨道。支持 fMP4、MPEG-TS 中的 AAC 和独立 ADTS 分片。音视频应有对齐的时间轴和分片边界。未提供应用层手动选音轨接口。
- 视频支持带 `EXT-X-MAP` 的 fMP4 和 H.264 MPEG-TS。支持 `EXT-X-BYTERANGE` 及标准 `AES-128` 整片加密，密钥格式为 `identity`。密钥由宿主按清单获取，支持显式 IV、按媒体序号生成的 IV、密钥轮换和切回明文。加密初始化段须显式指定 IV。此路径不支持 SAMPLE-AES 或 DRM。
- Apple 和 Windows 对主清单、子清单、音轨、初始化段、分片和密钥均要求已授权的同源 HTTPS。请求不携带 Cookie，不跟随重定向。范围请求要求服务器返回匹配的 206。清单和初始化段各限 1 MiB，单片限 24 MiB，每份清单最多 10,000 片。关闭默认 FFmpeg 构建时仅支持未加密 fMP4。暂不支持低延迟 HLS 部分分片和 HLS 离线保存。

四端均可使用多个 MP4 或独立音视频源。独立音视频还需检查 `capabilities.splitTracks`。

```tsx
import { HostVideo, type QualitySource } from './host-video';
import { getHostCapabilitySDK } from './host';

const initial = 'https://cdn.example.org/360.mp4';
function Movie({ sign }: { sign: (quality: string) => Promise<QualitySource> }) {
  return <HostVideo id="screen" playbackId="clip-23" type="mp4"
    src={initial} defaultQuality="360"
    qualities={[
      {id:'360', label:'360P', src:initial},
      {id:'720', label:'720P', src:'https://cdn.example.org/720.mp4'},
      {id:'1080', label:'1080P'},
    ]}
    resolveQuality={id => sign(id)}
    onQualityChange={id => console.log('已切换', id)}
    onQualityError={(id, error) => console.log('切换失败', id, error.code)}
  />;
}

// 首帧后即可由小程序操作，与原生按钮共用状态。
async function selectHD() {
  const sdk = getHostCapabilitySDK();
  if ((await sdk.video.getSupport()).qualityVersion !== 1) return;
  const player = sdk.video.createContext('screen');
  const choices = await player.getQualities(); // 仅含 id 和 label
  const current = await player.getCurrentQuality(); // 无清晰度菜单配置时可为 null
  if (current !== '720' && choices.some(q => q.id === '720')) await player.setQuality('720');
}
```

- ClearKey 多档 MP4 需要 `qualityVersion === 1`、`capabilities.clearKey === 1` 和 `capabilities.clearKeyQuality === 1`。提供稳定的 `playbackId` 和 `defaultQuality`，顶层传入初始档的 `src` 和 `clearKey`。菜单项只传 `{id, label}`。每次切档（包括切回初始档）由 `resolveQuality(id)` 返回目标档的 `{src, clearKey}`，禁止混入普通源。旧宿主仅传初始源和授权，省略菜单。
- 普通源的初始项声明与顶层相同的 `src`，`defaultQuality` 表示初始项。保持 `id`、`playbackId` 和组件实例稳定。不要在回调中重写默认源。最多 32 项，ID 为 1 至 64 个英文字符、数字、下划线或短横线，不能重复或使用保留值 `auto`。标签为 1 至 32 个 UTF-16 码元。
- 普通源的每个选项可以提供 `{src}`、`{src, sources}` 或 `{src, splitTracks}`。没有地址的项在每次选中时调用 `resolveQuality(id)`，返回同样的对象或 Promise。小程序只列出当前账号有权播放的档位，负责获取临时地址。沿用上文的授权与主备、分轨规则，按画质分别声明请求头和会话。
- 取址期间旧画质继续播放。新选择使上一次取址失效。取址和新源首帧各有 15 秒超时。新源准备期间再次切换返回 `busy`。显式换源和 Apple、Windows 的 HLS 手动选档在新源首帧确认后通知。Android 的 HLS 在设置选轨策略时通知。播放进度、播放或暂停状态、倍速和全屏保持不变。
- 取址失败保留当前源。新源解码失败时尝试重新授权检查并恢复原源。授权撤销停止播放。切换失败走 `onQualityError`，播放器无法继续时另走 `onError`。不要记录签名地址、请求头、会话句柄或原始异常。

## 受审媒体会话

`src/media-session.ts` 适用于获准运行交互媒体的 Lynx 播放器。普通应用复制模块或自行声明能力不会获得会话权限。宿主核对平台签发的清单、应用、构建、发行和播放器摘要，单实例只提供一套桥。

```ts
import { mediaSession } from './media-session';

type Frame = { line: string; storageUI?: unknown };
const events = lynx.getJSModule('GlobalEventEmitter');
const unsubscribe = mediaSession.subscribe<Frame>(
  events,
  frame => renderLine(frame.line),
  (event, slot) => showControls(event, slot),
);
mediaSession.send('choose', 'next-path');
// 页面卸载时注销监听。
unsubscribe();
```

在页面挂载时订阅一次。SDK 会先注册画面和存储事件，再通知宿主就绪。命令名由 1 至 96 个英文字母、数字、下划线或连字符组成，值最多 4096 个 UTF-16 码元。运行器和会话服务仍会核对具体操作及当前版本。未提供可用桥时抛出 `media_session_unavailable`。

`slotConflict` 携带发生冲突的槽位标识。`syncRequired` 与 `syncConflict` 分别通知需要同步和同步冲突。应用决定呈现什么操作以及哪些槽位可用。资源组事件 `group` 和预下载事件 `preload` 只提供当前画面的摘要及容量。令牌、素材解密材料、下载地址和底层会话标识不进入应用。旧版原生播放器与本地网页预览由 SDK 内的适配逻辑处理。

## 页面工具与媒体备课

同一 Lynx 页面调用 `sdk.mcp.registerTools(tools, {watch: true})` 时传入完整工具列表。等待返回对象的 `ready`，页面卸载时调用 `dispose()`。重新注册会替换旧监听器，旧工具的异步结果会被丢弃。已经发出的应用网络请求仍由应用自行取消。

- `page.metaInfo` 不接收参数。视频就绪时返回 `status.video = "ready"`、与当前媒体一致的 `video.episode` 和可选的 `trackSegments`。例如 `{"subtitles":2}` 表示仅有两段字幕。字幕和弹幕分别用 `subtitles` 和 `danmaku`，段数为 1 至 240 的整数。没有的轨道省略即可。
- `page.prepTracks` 供用户确认备课后使用。参数字段为 `{kind:"string",segment:"integer",cursor:"integer"}`。段号从 1 开始，游标从 0 开始。返回当前 `episode`、`rows` 和 `next`。每行含秒数 `from` 和显示文本 `text`。同段还有数据时 `next` 等于当前游标加本页行数，结束时返回 0。切换分集后丢弃旧请求，可返回 `{error:"inactive"}`。
- 清晰度、选集、内容来源与段数由应用决定。仅返回可展示内容，不要在标题、评论、字幕或弹幕中夹带播放地址、会话令牌或用户标识。

## 公开复盘与角色席位

使用 `AgentGameRules.step` 产生公开事件，调用方通过原有 `session.commit` 提交。桌面复盘兼容格式为每步一条公开事件，`revision` 等于本次提交后的修订号。应用生成 `summary` 和可选的布尔值 `highlight`。结束时，事件中的 `result` 与最终提交的公开结果一致。跨平台建议摘要不超过 8192 个 UTF-8 字节，结果标题不超过 512 字节。

```ts
const publicEvents = [
  {revision: 1, summary: '第一组已完成交接', highlight: true},
];
const result = {label: '完成', summary: '三个小组均已完成交接'};
```

应用负责轮序、行动者、胜负、说明和重点步骤。不要提交私有观察、角色提示词或未公开的选择。重试同一提案时应提交完全相同的事件。旧档若缺少展示字段，应在应用内按旧的公开状态重建，并验证完整记录，不修改未完成回合的观察数据。

角色使用会话描述中的 `seatId`。桌面发行配置的 `seats` 与 `seatLabels` 用于选择可绑定的席位；单席代理使用 `delegateSeat` 和 `delegateLabel`。这些字段不能代替用户确认。角色版本、账号、授权预算或有效期不匹配时，应重新请求授权。

### 旧版公开回放

旧版游戏若没有为已结束的对局保存摘要，可随应用维护一份 `replay-format.json`。发行方逐项核实所有引用字段在旧版本中都已公开，再把审核通过的副本放在父仓库的 `tools/distribution/replays/<id>.json`。macOS 和 Windows 随宿主编译这份格式。下载的脚本和存档不能指定它。新提交继续直接提供 `summary` 和 `highlight`。

```json
{
  "id": "relay",
  "bundle": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "lines": [
    [{"field": "seat"}, " 完成交接"],
    ["已到达 ", {"field": "station.name", "history": true, "join": "、"}]
  ],
  "highlight": "station.name",
  "result": ["label", "recap"]
}
```

- `id` 和 `bundle` 必须与审核表中对应多席应用的标识和内置脚本 SHA-256 一致。上例摘要仅为占位。文件不超过 8192 字节。
- `lines` 最多 16 行，每行最多 12 项。字符串按字面显示。每行至少有一个字段，缺值跳过该行。`field` 从当前公开事件读取一层或两层字段，支持字符串和整数。指定非空 `join` 可连接字符串列表。设置 `history` 后按顺序连接截至当前步骤的公开标量。
- `highlight` 指定有值时标记该步的字段。`result` 从公开结果中选取最多八个字段，以 `label` 开头，各项用空行分隔。旧格式的每步文字上限为 8192 个 UTF-8 字节。
- 格式只作用于已结束的回放。不得包含私有观察、密封选择、角色绑定或授权数据。不要依赖字段名检查来识别隐私。已公开字段的含义发生变化时，先重新审核。
