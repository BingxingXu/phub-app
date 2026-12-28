# phub 客户端 SDK

仓库根目录用 Bun 安装工具，模板保留独立依赖锁。以下命令在没有 Workbench、账号和签名文件的目录里也能运行。

```sh
bun install --frozen-lockfile
bun run typecheck
bun run test:sdk
cd sdk/miniapp
bun install --frozen-lockfile
bun run typecheck
bun run build
```

- [miniapp](miniapp/) 是完整的 ReactLynx 起始项目。复制模板后从 `src/index.tsx` 开始，业务代码用 `./host` 访问宿主。构建入口会先加载默认 CSS。Web 和 Lynx 产物位于 `dist/`。
- [MiniGame SDK](minigame/README.md) 说明 Phaser 3.90.0 的默认 Web 目标、原生开发预览、支持的 API 与存档授权。原生目标目前仅限固定的《接星星》样例。
- [miniservice/template](miniservice/template/) 包含无界面的服务、API 描述和 TypeScript 配置。[类型生成器](miniservice/service-codegen.ts) 接受校验后的 API，生成客户端源码。服务打包和上架不在本工具内。
- [共享协议](../shared/contracts/) 维护 MiniService 校验器和 JSON Schema。Agent v1 在 [host-agent.ts](miniapp/src/host-agent.ts) 定义。[测试向量](../shared/fixtures/) 使用合成数据。[宿主设计资源](../shared/design/) 供原生宿主生成主题和市场图片。

## 更新副本

在 `sdk/`、`shared/` 和 `tools/css/` 修改公共实现。在根目录执行 `bun run sdk:check` 查看差异，确认后用 `bun run sdk:sync` 覆盖受管副本，再运行 `bun run test:sdk`。同步时会从共享协议生成只包含类型的 `src/miniservice-contract.ts`，禁止手动修改生成文件。检查模式只读，发现差异返回非零。同步不会删除旧文件。移除或改名时请检查各项目的导入和旧副本。

参阅[接口约定](../docs/api.md)和[平台支持](../docs/platform-support.md)。

## 应用上下文 agentContextV1

共享协议见 [agent-context.ts](../shared/contracts/agent-context.ts)。应用可以随构建产物提供可选的 `agent.json`（Godot 放在 game.pck 同级）。只有 `version: 1` 必填。description 介绍应用，rules 描述业务规则，instructions 说明互动偏好。

Android 上，游客可以在已打开的 Lynx 小程序、WebView JS 小游戏和 Godot 小游戏中开启本地陪玩。宿主会查找并校验已下载的受支持语言模型。游戏不要用登录状态隐藏陪玩入口，也不要把 `inactive` 当成登录要求。没有可用模型时宿主提示下载或重装，游客推理失败不会切换到云端。应用本身的下载或访问条件保持不变。

角色由用户在宿主选择，提示词只在角色页面编辑。游客沿用本机游客角色，缺省使用小雨。SDK 不返回角色提示词，也不接受覆盖人格、账号或授权的字段。应用自行决定公开哪些游戏事实和同步频率。更新快照不会自动开启陪玩或触发生成。

启用该能力的宿主提供三个异步方法。Lynx 通过 `getHostCapabilitySDK().agent` 获取，WebView 通过 `phub.agent` 获取。

```ts
await agent.init({ version: 1, description: '迷宫逃生游戏' });
await agent.updateContext({ 关卡: 3, 生命: 2 });
await agent.emit('使用最后一瓶药', { silent: true });
const receipt = await agent.emit('本关通过', { context: { 关卡: 3, 生命: 1 } });
```

- init 每次以静态配置为底进行字段合并，传空字符串清除相应配置文本。
- updateContext 用完整快照替换旧值，传 `{}` 清空。调用本身不请求模型。
- emit 静默时记录近期事实，默认请求一次主动回应。附带 context 时整包校验并原子替换，即使本次主动回应被忙碌或限流跳过也保留有效快照。

init 与 updateContext 成功时 Promise 返回 void，emit 返回 `{ status }`。

| status | 含义 |
| --- | --- |
| stored | 静默事件已记录 |
| accepted | 已受理主动回应请求 |
| inactive | 陪玩未开启、页面不活跃或其他不可用状态 |
| busy | 当前页正在处理请求 |
| rate_limited | 当前页未达到受理间隔 |
| preview | 开发预览模拟回执 |

accepted 表示宿主受理本轮请求。模型、语音的最终结果仍取决于当前会话。旧宿主的错误码为 unsupported，应用应继续正常运行。

参数类型错误、未知字段、保留键、空键、空事件、纯空白事件及非有限数返回 invalid_argument。超限返回 too_large。整包拒绝时保留之前的有效配置和快照。禁止嵌套快照、数组以及 __proto__、constructor、prototype 字段。配置文本可省略或传入空字符串。

所有额度按 Unicode 码点计。三个配置文本合计最多 1000，快照最多 20 个键，键长最多 32，字符串值最多 128，紧凑 JSON（含转义字符）最多 1024，事件最多 256。共享校验器和[跨端样例](../shared/fixtures/agent/context-v1.json)包含边界值。

桥接请求格式为 `{ v: 1, id, op, data }`，id 为本页请求序号，op 为 init、updateContext 或 emit。init 的 data 为配置，updateContext 的 data 为快照，emit 的 data 为 `{ event, silent?, context? }`。账号、应用、版本和页面实例均由宿主绑定。

### 按需拉取 agentContextPullV1（实验）

仅在 Android Debug 与工作台预览启用。Lynx 使用 `getHostCapabilitySDK().agent`，WebView 使用 `phub.agent`。已有的主动推送仍应保留，以兼容旧版和正式宿主。

```ts
const stop = agent.onGetContext?.(() => ({ hp: player.hp, level: player.level }));
// 页面组件卸载时
stop?.();
```

只注册一个同步读取当前局面的函数，返回值遵循完整快照的限制。新注册会替换旧注册，旧注销函数不会影响新注册。不要执行网络请求或耗时计算。宿主仅在应用内对话获确认或普通陪玩获准时请求一次。事件已附快照、未注册、静默和代玩均跳过拉取。等待上限 150 ms，失败或超时使用当前有效缓存。拉取结果仅供当次使用，不写回缓存。预览只模拟普通事件，不发起模型调用。

### 用 GameCommentary 迁移一局 Lynx 游戏

在前台按业务变化调用 [GameCommentary.publish](miniapp/src/game-feedback.ts)。已有 observe 和 flush 的游戏可以继续沿用原流程。选择 publish 后，无需再为同一事件调用旧接口。先随包提供 agent.json 或调用 init。以下例子只向宿主公开生命值。

```ts
const commentary = new GameCommentary<{ hp: number }>({
  name: '迷宫', rules: '打开全部门锁即可过关。', fields: { hp: '生命' },
  moment: (before, state) => {
    if (!before || state.hp >= before.hp) return;
    return { event: '损失生命', actor: '玩家', goal: '鼓励', silent: state.hp > 1 };
  },
});
await commentary.publish({ hp: 3 }); // 仅同步
await commentary.publish({ hp: 2 }); // 静默
const receipt = await commentary.publish({ hp: 1 }); // 请求一次回应
```

游戏自行定义事件名。词库匹配只使用当前玩家的事件名，不查询规则、互动目标、事实、上次事件或公开状态。请用 moment.actor 标明动作来源。非玩家动作仍可交给模型按游戏记录回应，不会套用玩家的词库示例。旧版 game.feedback.v1 的多行提示应保留 SDK 输出的最后一行 JSON，其中包含字符串字段「操作方」和「本次事件」。新接口使用「操作方」和「事件」。

publish 只读取 fields 指定的字段。快照按共享协议校验。moment 未返回事件时仅更新快照，空快照会清空状态和近期事件。返回事件时将事件、操作方、互动目标及可选事实合成一条 JSON 文本，合计上限 256 个码点，超限会拒绝提交。静默标记独立传递。仅当 fields 未声明任何字段时，事件不附快照并保留已有状态。若已声明的可选字段全部消失，事件会附上空快照，清除旧状态和近期事件。旧宿主沿用 game.feedback.v1，忽略静默事件，返回值为 undefined。处理失败时让游戏继续运行，避免重复提交已过期的事件。

普通陪玩同一页面最多同时处理一个请求，受理间隔至少 8 秒。先用 `agent.supportsContext?.()` 检测能力。首次有效 updateContext 或 emit 之后，旧事件不再触发本页普通陪玩。隐藏页面时停止采样，恢复后重新同步。换局用 `await commentary.clear()` 同时清空本地记录和新宿主缓存。原有 reset() 仅重置本地记录。调试可在本机 Workbench 预览地址加 `?agentDebug=1` 查看应用数据，不会请求模型。

## 前台小程序离线朗读

```ts
const {tts} = getHostCapabilitySDK()
const result = await tts.speak('请向左转', {fast: true, interrupt: true})
// 从暂停或静音事件中调用
await tts.stop()
```

默认使用已选的离线音色，选中在线引擎时返回 `offline_required`。短提示可指定 `fast: true` 使用内置 LtVox。文字最多 200 个 UTF-16 代码单元，队列最多等待 8 条。默认按序播放，`interrupt: true` 会打断本页正在播放和等待的朗读。可选的 `onProgress` 回调提供播放头千分比，首次正值表示已经开始播放。Promise 返回 `finished`、`interrupted` 或 `stopped`。进入后台或页面关闭会取消朗读。旧宿主返回 `unsupported`，游戏应保留文字提示。

## 动态角色 Avatar SDK

Lynx 小程序和小游戏可以指定必须发生的动作。开启云端陪玩后，Agent 根据已有的游戏事件选择补充动作和表情。仅调用 Avatar SDK 不会发起模型请求。普通网页预览或旧版宿主可能没有此能力，游戏规则应独立运行。

在 Lynx 项目的事件函数或 useEffect 中获取接口。

```ts
import { getHostCapabilitySDK } from './host';

async function onRoundStart() {
  'background only';
  const avatar = getHostCapabilitySDK().avatar;
  await avatar.playMotion('nod');
}
```

WebView 小游戏在业务脚本中使用同名方法。以下示例在获奖时指定动作，剩余表情交给陪玩角色决定。

```js
async function onPrize() {
  const avatar = globalThis.phub?.avatar;
  if (!avatar) return;
  const state = await avatar.getState();
  if (state.status === 'ok' && state.motions.includes('tilt')) {
    await avatar.playMotion('tilt');
  }
}
```

| 方法 | 行为 |
| --- | --- |
| getState() | 返回 status、motions 和 expressions，只列出本页当前模型可用的选项 |
| playMotion(name) | 播放一次 nod 点头、shake 摇头或 tilt 歪头 |
| setExpression(name) | 按 expressions 列表中的名称指定表情，约 2.5 秒后恢复。传 neutral 可立即恢复 |

所有方法均返回 Promise。ok 表示查询成功或命令已接收，loading 表示角色正在加载，busy 表示同类操作过于频繁，unsupported 表示不支持该名称，invalid 表示参数不合法，unavailable 表示宿主不可用、页面不在前台或用户隐藏了角色。不要在每帧调用。连续游戏指令的同类最短间隔是 100 毫秒。

游戏动作保留 1.6 秒，表情保留 2.5 秒。两者独立，游戏可以在指定点头的同时让 Agent 自选表情。已开始推理后又发生的同类游戏指令会使旧决策失效。Agent 每轮最多选择一个动作和一个表情，也可以不调用。仅宿主用户可以隐藏、显示、拖动和缩放角色。

Lynx 使用已有的 agent.companion 游戏事件，WebView 使用 phub.game 的公开局面和事件。陪玩设置可关闭「自主动作和表情」。[原生服务和真机验证](../host-app/flutter/android/avatar/README.md)。
