# phub 客户端接口约定

## 宿主与云服务

HTTP 路由使用 `/api/host/` 前缀，当前路径没有统一的版本号。下表列出 Android 宿主用到的部分接口。生产连接使用 HTTPS 或 WSS，受保护的请求由宿主携带 `Authorization: Bearer <access-token>`。令牌和第三方密钥不传入小程序。

| 接口 | 用途 | 认证和失败处理 |
| --- | --- | --- |
| `GET /api/host/market?limit=10` | 市场分页，可传 `cursor` | 匿名。合成的空页为 `{"apps":[],"nextCursor":null}`。缺少 apps 属于协议错误 |
| `GET /api/host/characters/catalog` | 公开角色目录 | 匿名。个人角色列表另走带令牌的 `GET /api/host/characters` |
| `POST /api/host/characters/act` | 角色行动 | 登录。401 对应 session_expired，404 或 409 对应 version_mismatch |
| `POST /api/host/services/resolve` | 解析可安装版本 | 登录。解析结果只用于安装 |
| `POST /api/host/service-sessions/authorize` | 获取有时限的调用范围 | 登录。只允许已声明且获准的方法与事件 |
| `/api/host/live` | 实时 WebSocket | 握手带令牌。收到 session.created 后发送 session.update，等待 session.updated 再提交输入。响应以 response.done 结束。断连、错误和超时均不能当作有效选择 |

## MiniGame 与宿主

[MiniGame SDK](../sdk/minigame/README.md) 列出 Phaser 的构建配置、公开计分、存档和陪玩能力。默认 Web 目标与可信原生预览使用不同适配器。原生目标使用 `phaser-native-v1`，仅限专用调试宿主。

## MiniApp 与宿主

从项目内的 `./host` 调用 `getHostCapabilitySDK()`。宿主按能力提供原生桥接，登录、用户授权和系统权限由宿主管理。请在事件处理函数或 effect 中调用。以下示例仅检查 Agent 支持情况。

```ts
import { getHostCapabilitySDK, HostCapabilityError } from './host';

export async function canUseAgent() {
  try {
    return (await getHostCapabilitySDK().agent.getSupport()).protocolVersion === 1;
  } catch (error) {
    if (error instanceof HostCapabilityError && error.code === 'unavailable') return false;
    throw error;
  }
}
```

桥接缺失时保留本地玩法，响应无法解析时处理 `invalid_response`。支持某项能力并不代表已授权。Agent v1 每轮最多 12 个选项，观察与选项合计最多 16 KiB，自由回复最多 200 个 Unicode 码点。只接受当前轮提供的行动和台词 ID。见 [Agent 样例](../shared/fixtures/agent/v1.json)。

## MiniService RPC

[协议实现](../shared/contracts/miniservice.ts)和 [JSON Schema](../shared/contracts/miniservice.schema.json) 定义分发清单、API 及依赖。清单 schemaVersion 和通信 protocolVersion 都为 1，运行时 ABI 为 `phub-service-js-v1`。apiVersion 表示服务自己的业务接口版本。每包最多 16 个文件，合计最多 2 MiB，清单和单条消息各最多 64 KiB。路径必须相对且不可越界。[清单示例](../shared/fixtures/miniservice/v1.json) 中的 URL、大小和哈希仅供校验器测试。

小程序在 `service-dependencies.json` 声明服务、版本范围、方法和事件。经 `getHostCapabilitySDK().services` 查询安装状态、请求安装、打开会话。用句柄调用 `invoke`、订阅事件并在退出时关闭。服务入口导出 `createService(ctx)`，仅通过注入端口访问设备。生成客户端的方法示例见[模板 API](../sdk/miniservice/template/api.json)。

```ts
import { validateServiceApiContract } from './shared/contracts/miniservice';
import { generateServiceTypes } from './sdk/miniservice/service-codegen';
import api from './sdk/miniservice/template/api.json';

const result = validateServiceApiContract(api);
if (!result.ok) throw Error(result.errors.join(', '));
const clientSource = generateServiceTypes(result.value);
```

`service_not_declared` 需要检查依赖声明，`permission_denied` 表示未获准，`method_not_found` 需要核对 API，`host_incompatible` 时停止调用。设备写入失败时读取 `outcome`。值为 `not_sent` 表示未发出，`confirmed` 表示已确认，`unknown` 时核对设备状态，避免重复执行。

## 离线视频分析

[MiniService 视频分析扩展、抽帧示例和真机验证](video-analysis.md)
