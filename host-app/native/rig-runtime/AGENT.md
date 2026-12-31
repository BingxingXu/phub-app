# Rig Agent v3 接入与验证

## 从首页验收

1. 在隔离的 Android 调试应用中冷启动，进入最近对话。提问简单算术，检查正在生成、Skill 和最终回答。发送“现在几点？”，核对 MCP 工具结果、时间和重新进入后的记录。
2. 分别从应用列表打开 Lynx 和 Godot。使用 SDK 验收场景时，Lynx 将 [RigTask.tsx](../../flutter/native/tests/RigTask.tsx) 放入临时 miniapp 副本的 src/App.tsx 并编译，Godot 使用 sdk/godot/export-rig.sh。允许本次使用后两端应显示 Skill / MCP / cancel passed。退出、复开并拒绝，验证不能继续。不要点击生成图片按钮。这两份场景只进入调试样例目录。
3. 对已授权的游戏，另行验收开启陪伴、一次有效动作、撤销和复开。开发样例不可冒充正式发布的多席位应用。页面退出后的独立执行和生命周期另做回归。

## 角色和上下文

Flutter 只把当前角色原文、编辑、场景和本线程的对话字段送入 [Rust 组装器](src/role_context.rs)。用户修改优先，开场白只用于首轮。搜索、经历、例句作为用户消息中的参考资料。临时回合不写入长期历史。游戏使用相同的人设优先级，另取本局允许的字段，不能读取聊天场景或历史。普通聊天的工具集由宿主决定，游戏任务不得自行继承。

## 一次调用如何完成

1. 应用进入时请求当次授权。原生宿主根据登录身份、验证过的应用标识和启动实例确定作用域。调用方的 JSON 无法切换这三个值。拒绝后本次启动保持拒绝。授权通过后，应用自行选择何时发起任务。
2. 应用通过 SDK 安装或写入自己的 Skill。宿主支持目录中按 `rig-v1/<SHA256(JSON([owner,app]))>/skill-<SHA256(id)>` 保存原子 JSON 快照，Android 根目录为应用的 filesDir。每份文件最多 64 KiB，每包最多 128 份文件和 2 MiB。私有存储上限为 64 MiB、256 个文件。删除和重新安装由应用决定。
3. `run` 指定 Skill ID、任务、允许的工具名及可选附件。[Rust 任务服务](src/tasks/mod.rs)冻结本轮文件快照，读取 SKILL.md，校验 name，按需经 skill_reference 请求 references 内的 Markdown。平台用 `phub_task_call` 发起请求，凭据和异步网络任务由独立的宿主接口处理。游戏只能提交 SDK 请求，无法提交宿主网络指令。普通角色聊天通过 Flutter FFI 使用同一个 Rig Skill 执行器。
4. Rust 根据可用工具定义调用模型。原生层负责账号鉴权和网络，密钥不传到应用。模型选择工具后，内置工具在服务层执行，应用工具经 call 事件交给 JS 或 GDScript，应用的回执通过 resolve 返回 Rust 继续推理。应用工具必须自行验证参数、权限与副作用。
5. SDK 轮询本机事件队列。事件包括 read、discovery、model、delta、tool、call、artifact、done、error。终态包含文本和资产列表，或错误码。轮询只取本地事件。生成和编辑请求收到 New API 返回的 data[0].url 后立即下载，凭据不带到下载地址。
6. 取消、关闭页面或切换身份后停止本轮，迟到的回执无法写进后续任务。上游已经接受的请求仍可能收费。模型给出工具调用时，宿主可能还在释放上一条流式请求。服务会按任务串行发送网络请求，避免并发占用同一个原生任务。取消会跳过等待队列，同时丢弃尚未发给应用的回调。相同 Skill 和 conversation 同时只允许一轮。仅成功回合写入实例内历史，最多保留 12 轮和 48 KiB，clear 可清空。关闭实例会释放历史，持久 Skill 不受影响。

## Lynx

四端都使用 [rig.ts](../../../sdk/miniapp/src/rig.ts)。同一实例复用一个 createRig 的返回对象。授权失败可重连，拒绝授权后需要重新进入应用。示例将进入、发起任务和取消分开。

```ts
import {createRig} from './rig';
const rig = createRig();
async function enter() {
  if (!await rig.authorize()) return false;
  await rig.skills.install({id: 'demo', files: {
    'SKILL.md': '---\nname: demo\n---\nCall palette and report the chosen colour.',
  }});
  rig.tools.register({
    name: 'palette', description: 'Get the selected colour',
    inputSchema: {type:'object', properties:{}, additionalProperties:false},
  }, () => ({colour:'blue'}));
  return true;
}
function submit(prompt: string) {
  return rig.run({skill:'demo', prompt, tools:['palette'], stream:true,
    conversation:'sample', onEvent:event => console.log(event.type)});
}
// 进入时 await enter() 成功后，按钮调用 const job = submit('配色是什么？')
// 结果由 await job.result 返回，取消按钮调用 await job.cancel()
```

skills 提供 install、list、read、write、remove。assets 提供 upload、read、preview、remove。附件使用私有 ID。上传参数为纯 Base64。原始读写分块为 24576 字节，preview 返回最长边 288 像素的内联 PNG。单帧请求最多 65536 字节。桥接命令为 authorizeAgent 和带 v3: 前缀的 JSON。

## Godot

[phub.gd](../../../sdk/godot/phub.gd) 的 rig_request 通过 GDExtension 的 PhubRig.exchange 发送 PHUB_RIG 帧，回执由 rig_v3 和请求 ID 关联。下例中 sdk 是已挂入场景的 PHub SDK 节点。

```gdscript
func enter(sdk):
    var grant = await sdk.rig_request({"op":"authorize"})
    if not grant.get("granted", false):
        return false
    var files = {"SKILL.md":"---\nname: demo\n---\nCall palette and report the colour."}
    var installed = await sdk.rig_upload(JSON.stringify(files).to_utf8_buffer(), "demo")
    return installed.get("ok", false)

func submit(sdk, prompt):
    var definition = {"name":"palette", "description":"Selected colour", "inputSchema":{"type":"object"}}
    var job = await sdk.rig_request({"op":"run","skill":"demo","prompt":prompt,
        "tools":["palette"],"callbacks":[definition],"stream":true})
    if not job.ok:
        return job
    return await sdk.rig_wait(job.task, {"palette":func(_args): return {"colour":"blue"}})
```

取消用 `await sdk.rig_request({"op":"cancel","task":job.task})`。读取正文用 `await sdk.rig_read("demo","SKILL.md")`。只传资产 ID 则读取原始图片字节。

## Dart

可信调用方先完成本次授权，传入已确定的 root、owner、app、backendFactory。每个任务使用新的后端实例。业务自定义工具通过 hostTools 注册。低层调用示例见 [FFI 测试](../../flutter/test/host/rig_skill_test.dart)，完整事件分发见 [服务测试](../../flutter/test/host/rig_dispatch_test.dart)。

```dart
final service = RigService(RigStore(root, owner, app), backendFactory,
  hostTools: {'palette': RigTool('Selected colour', {'type':'object'},
      (_) => {'colour':'blue'})});
await service.dispatch({'op':'install','id':'demo','files':{
  'SKILL.md':'---\nname: demo\n---\nCall palette and report the colour.'}});
final job = await service.dispatch({'op':'run','skill':'demo',
  'prompt':'配色是什么？','tools':['palette'],'stream':true});
// 收到 task 后通过 poll 取事件，直至 done 或 error。退出时 service.dispose()。
```

## 工具及限制

| 功能 | 调用约束 |
| --- | --- |
| inspect_image、edit_image | run 传入 image 资产 ID，同时允许相应工具 |
| generate_image | 每轮生成与编辑合计至多一次，返回私有资产 ID |
| video_inspect | 应用提供按时间递增的 frames，元素为 {id, ms}，上限 12 帧和 5 MiB，当前没有整段视频自动抽帧 |
| file_list、file_read、file_write | 只能操作当前账号及应用的私有文本，不能指定系统路径或覆盖 Skill |
| web_search | 使用宿主已配置的搜索服务 |
| MCP | JS 传入 mcp 回调，Godot 设置 mcp 为 true 并提供同名 Callable。应用负责连接可信服务。宿主处理 initialize、notifications/initialized、tools/list 分页和 tools/call。仅暴露 tools 中列出的名称，不启动进程或连接模型提供的地址 |

MCP 使用 2025-06-18 协议。应用工具和 MCP 工具不能覆盖保留名称。每轮上限为 16 个工具、8 次派发，应用回调等待 60 秒，任务期限 25 分钟。超过 90 秒没有轮询的任务会在下一次清理时释放。

## 验收范围

| 入口 | 已验证 | 尚需验证 |
| --- | --- | --- |
| Dart | Mac 真实 Rust FFI、模型调用及工具回合，另有离线通道、流式和错误路径测试 | 各平台全部内置工具的真实服务回归 |
| Android Lynx | OPD2510 真机进入授权、Skill 写入及回读、应用工具与内置工具、结果预览 | 最后一次 SDK 重连和长文件改动后重装复验 |
| Android Godot | OPD2510 独立进程启动、当次授权、中文 Skill 回读、MCP 等待取消、真实 palette 回调，横竖屏切换后任务仍在，超时错误回传 | 本次图片工具 15 分钟返回 timeout，尚缺成功图片的预览验证 |
| macOS Lynx | 真实 helper 启动、进入授权、Skill 持久化和回读，前台单次验收包调用 palette 后进入图片工具，失焦后可轮询，错误回传 | 本次约 10 分钟返回 model_failed，未验证成功预览 |
| iOS Lynx | arm64 真机目标无签名构建 | 签名、安装、设备运行 |
| Windows Lynx | 交叉编译业务、账号、窗口、运行时、Lynx 五个 C++ 文件，并用 PHubLocal 的导入、存储、媒体宏复编入口 | MSVC 链接及 Windows 设备运行 |

OPD2510 首次从横屏进入，手动执行付费回合，切换竖屏后再恢复横屏。升级后的调试包从竖屏进入，再转回横屏，核验不收费的授权、回读、MCP 取消和关闭。两次退出后 Godot 进程均结束，临时 PCK 已移除，设备方向恢复自由旋转。横竖屏未见裁切。竖屏未重复启动付费任务。仪器测试通过只代表启动和退出，实际工具结果以上表和画面为准。

macOS 通过真实 PHub Local 测试时，未激活窗口发起 run 会被拒绝并返回 background。手动点击的测试驱动未持有前台焦点，因此额外使用临时单次场景，在启动授权通过时执行同一工具请求。该场景没有改动正式客户端的前台校验或示例项目的按钮逻辑。上一次运行未保留 HTTP 状态，无法从 model_failed 反推具体原因。后续 Apple 传输层会保留 http_ 加状态码、timeout、network_error 和 too_large，不透传响应正文。离线验证使用 `bash tests/macos/check.sh --cloud-only`。

Pad 操作步骤见 [Android Godot 验收](../../../sdk/godot/README.md#rig-agent-真机验收)。独立 Godot 验收场景不加入正式包。Mac 的 [调试入口](../../flutter/tool/rig_device.dart) 通过标准输入接收测试包及测试账户，使用真实 PHub Local 子进程及启动授权，诊断输出仅含阶段、产物大小和错误码。默认小程序仍需手动点击执行。

离线检查在本目录运行 `cargo test --locked`，Flutter 工程运行 `flutter test test/host/rig_{bridge,dispatch,service,skill,image}_test.dart`。在 phub-app 仓库根目录运行 `bun run typecheck && bun run test:sdk && python3 -B tools/host_boundary.py`。在线测试脚本单独放在 Flutter tool 目录，常规回归不会触发付费请求。
