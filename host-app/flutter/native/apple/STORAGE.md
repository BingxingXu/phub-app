# iOS 和 macOS Lynx 本地存储

## 接入条件

宿主核验内置包及其清单，只在 `storage: true` 且当前账号已授权时创建 `PHLynxStorage`。原生参数为 Application Support 根目录、可信应用 ID 和宿主生成的稳定账号摘要。摘要限 64 位小写十六进制，游客也必须由宿主传入隔离摘要。禁止用 JS 参数指定路径或身份。模块还会核对允许名单。当前 `miniapps/libretv/src/app.json` 和 `miniapps/bililite/src/app.json` 已声明存储，`ice-x` 未声明。

在工作线程同步调用 `invoke:arguments:`，将返回字典 JSON 序列化后回调当前页面。默认前台，隐藏时调用 `setForeground:NO`，恢复时重新核对会话及权限再设为 YES。账号变更、撤权和销毁时调用 `close`，丢弃旧页面未送达的回调。关闭永久生效，保留已提交的数据。首次打开、拒绝授权及恢复由宿主管理。

## API 与持久化

对齐 Android `HostCapabilityModule.kt` 的成功结果，包含 `ok: true` 和下表字段。失败返回 `ok: false` 与 `error.code`、`error.message`。未声明或身份无效返回 `not_declared`，后台返回 `consent_required`，已关闭返回 `closed`。

| 方法 | 参数 | 返回字段 |
| --- | --- | --- |
| storageGet | key | key、value，缺失为 null |
| storageSet | key、value，均为字符串 | key |
| storageRemove | key | key、removed |
| storageInfo | 无 | keys 按 UTF-16 码元排序，currentSize、limitSize 单位 KiB，向上取整 |
| storageClear | 无 | 仅 ok |

每个账号每个应用最多 256 项，键长 1 至 128 个 UTF-16 码元，禁用 U+0000 到 U+001F 及 U+007F。单值上限 64 KiB，总计 256 KiB。每项计入 `kv:` 前缀及键的 UTF-16 码元数，加上值的 UTF-8 字节数。覆盖时扣除旧项。

存储路径为 `PHub-Lynx-v1/<owner>/<appID>/entries.plist`。子目录权限 0700、文件权限 0600，按应用目录加排他锁。写入临时文件后 fsync，再在同一目录原子替换。下次访问丢弃未提交快照。损坏的存档返回 `storage_error`，仅显式清空可以移除。拒绝跟随子目录及存档符号链接。该目录是普通用户数据，未额外加密。日志及错误消息均不包含键值。

## LibreTV 数据边界

检查 `miniapps/libretv/src/client.ts` 后确认密码只交给认证请求。连接记录仅保存服务地址和可选点播源地址。macOS 在读写该记录时校验字段和 HTTP(S) 地址，拒绝重复或额外字段、URL 用户信息、查询及片段。因此带查询的自定义源会返回 `invalid_value`。路径本身仍可能携带敏感信息，部署方需提供无凭据地址。

`src/App.tsx` 还会保存观看记录、续播位置和弹幕。这些数据与一般字符串按相同规则隔离。存储不检查任意内容的业务含义。密码、令牌、Cookie 和签名播放链接均不应写入通用存储。

## 复测

在 `host-app/flutter` 运行 `bash native/apple/tests/check-storage.sh`。脚本单独编译 Foundation 测试程序，仅用临时目录和合成数据，覆盖跨实例持久化、账号及应用隔离、并发写入、配额、生命周期、连接配置、损坏存档、未提交快照和符号链接。测试程序不编入生产包。此检查不覆盖宿主授权 UI 和真实站点登录。
