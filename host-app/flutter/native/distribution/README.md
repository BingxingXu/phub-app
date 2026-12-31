# Apple 随包审核

父仓库的 `tools/distribution/desktop.json` 与 `services.json` 是发行审核输入。单独检出 phub-app 时默认使用空目录。Xcode、原生构建和测试在编译前执行 `python3 native/distribution/review.py generate`。手工编译时在 Flutter 目录先执行同一命令，Swift 同时编译 `ReviewedApp.swift` 与 `generated/Catalog.swift`。签名前再对照审核输入检查生成物和随包 Lynx 数据。切换发行配置需重新生成并编译。iOS 的 `ios/packages.sh` 先在同级临时目录生成应用、引擎资源和服务，再替换 `PHubApps`、`PHubOrbit` 与旧清单登记且摘要相符的服务目录。切到空配置也执行替换。资源重命名失败会尝试恢复旧目录。此保护不涵盖后续框架复制和签名。

旧服务缺文件、摘要不符、发现未登记的服务脚本或受管目录含未知文件时，先保留原目录排查，再用新构建目录重试。其他平台切换发行配置仍应使用干净构建目录。

- 引擎、就绪消息、角色、存储约束、摘要均来自审核表。包声明、预览文案、下载副本、扫码命中和在线展示名称无法增加权限。
- 公开市场和扫码可给 Lynx 条目配一个 `marketId`，值为发布项目的小写 UUID。同一 UUID 仅允许一个条目，绑定后改名不会改变目标，摘要不匹配时禁止切换到其他包。旧条目只有唯一匹配时才会进入复核。私有市场要求显式绑定，保持原来的资源与权限上限。应用的名称、扫码链接、私有目录的返回值均不能替代发行审核。
- 直连预览继续使用专门的编译开关、域名策略、账号隔离、前台确认和撤销。连接记录只允许已批准字段，必填地址不可为空，可选地址允许空字符串，拒绝重复字段、凭据、查询或片段。
- 新角色偏好按账号和应用保存。旧字段仅映射回原应用。角色版本冲突仍会阻止恢复。只有 `compatibleSave` 所指的旧摘要可在重新确认后导入，保留首份 `.active.previous`。该记录不授权执行旧包。
- Web、Godot 和 Phaser 可按审核 ID 打入多个包。媒体预览、陪玩和多席对局可同时运行多个。计数服务按审核 ID 安装，服务目录名和命令必须唯一。同一窗口只允许一个前台授权面板，切换服务前先关闭旧面板。每端可用性仍受 SDK、设备和编译开关限制。本地模型使用审核命令，保留旧版工具名和回执格式。更新审核表后重新编译本地运行器。
- 计数服务的数值为 0 至 999 之间的整数。初始值与重置值均为审核下限，版本从 0 开始。步长为正整数，不得超过上限与下限之差。一次写入将版本加一，读取不改变值或版本。就绪标志必须是布尔值。Windows 的服务审核摘要还绑定 `score_js.c`，修改后要用 `tools/windows.py` 重建静态库。
- 预览文案和图标来自父仓库的 `tools/distribution/preview-catalog.json` 与 `preview-icons/`。在父仓库运行 `bun tools/build-preview-catalog.ts` 更新快照，复核变更后用 `bun tools/build-preview-catalog.ts --check` 核对。快照不决定项目是否入包。仅显示本次审核且实际入包的项目。缺少快照时使用通用展示，未选择项目时不输出预览清单。
- 构建期校验 PNG 摘要。复用构建目录时仅移除上一份清单中带摘要且内容仍匹配的旧图标。旧版清单没有图标摘要，首次切换请使用干净构建目录。Flutter 对缺失、摘要不匹配、未知图标使用回退样式，单图上限 2 MiB，单份清单读取图标内容累计上限 8 MiB。
- `services.json` 将随包公开。Apple 和 Windows 共用字段检查，拒绝额外字段、以符号链接替代清单或服务根目录、大小写冲突的命令。协议字段以 `validate_service_registry` 为准。展示文案仅支持 `title`、`unit`、`description`、`readDescription`、`valueText`、`labels` 和 `notices`，英文覆盖放在 `en` 内。按钮只允许 `increment`、`reset`，通知只允许 `reading`、`granted`。不要把内部配置或凭证写入任何文案或脚本。
- 本地计数命令为斜线后跟 1 到 32 个 ASCII 字母、数字、下划线或短横线。大小写变体不能用于执行，也不作为普通聊天请求发送。Windows 更新生成器后需重建对应静态库。
- `preview-catalog.json`、图标、`services.json` 和调试服务依赖供 Flutter 展示。iOS 写入 `PHubApps`，macOS 写入 Lynx helper 的 Resources。安装和运行前另行验证服务包与 API 摘要。

在 Flutter 目录运行以下测试，完整资源测试需先准备对应引擎与包。

```sh
python3 -B native/distribution/test_review.py
bash native/tests/check-empty-apple.sh
bash native/tests/check-market-routing.sh
bash native/tests/check-owner-market.sh
# 已构建签名应用时传入 Helpers 目录及任一已打包的 Lynx 应用 ID
bash native/tests/check-mac-market-pins.sh "$HELPERS" "$APP_ID"
bash native/tests/check-counter.sh
# 需要 Flutter 与 nlohmann/json.hpp。可设置 QUICKJS_SRC 运行真实 Windows 服务执行器
bash windows/tests/check-counters.sh
bash native/tests/check-media-routes.sh
bash native/tests/check-companions.sh
bash native/tests/check-game-migrations.sh
bash native/tests/check-packages.sh
bash native/apple/tests/check-storage.sh
# 需要同级 miniapps 工程和 nlohmann/json.hpp，默认使用 windows/.cache/include
bash native/tests/check-game-session.sh
bash native/tests/check-mac-runtime.sh
bash ios/check-roles.sh
bash ios/check-market.sh
```

## 多包输入

- `PHUB_WEB_PROJECTS/<id>/index.html` 与共用 SDK 同时打包。旧的 `PHUB_MEOW_HTML` 仅限单包。
- `PHUB_GODOT_PACKS/<id>.pck` 必须符合审核摘要和 Godot 4.4.1 格式。单包可使用 `PHUB_GODOT_PACK`。macOS 在每个游戏的独立子应用中设置用户目录，iOS 原生 libgodot 仅加载经审核的单个同源文本脚本 PCK，摘要与 4.4.1 桌面版分别核验。设置 `PHUB_GODOT_MAC_ZIP` 后上述多包测试额外检查真实模板的路径、可执行文件和包内容。
- `PHUB_PHASER_PACKAGES/<id>/` 的同级必须有 `<id>.index.json` 和 `<id>.sha256`。旧的 `PHUB_STARS_DIR` 仅限单包。macOS 读取签名目录下的 games 子目录。iOS 编译资源表，并按审核摘要选择同名文件。更换审核输入后重新生成资源表并重新编译。只有测试构建设置 `PHUB_ROUND_PROBE=1` 才会编译回合验收逻辑。

- 媒体包各自校验清单、脚本及要求的能力。下载页可汇总任务，优先展示最近选中的页面候选。多个页面同时运行时，宿主先向各页面读取其原生句柄列表，只有唯一匹配的页面才接收修改命令。账号变化、页面关闭或重复句柄会使请求失败。

## 历史角色与存档归属

`tools/distribution/game-migrations.json` 是发行方的本地数据迁移清单。每个旧全局槽位只能绑定一个应用。构建时逐项匹配审核 ID、角色类型、内置脚本和应用清单的摘要。同 ID 的内容发生变化时，需重新核对迁移归属。应用名称、目录顺序、下载包或二维码都不能改变归属。

未包含原应用时，宿主保留旧偏好，其他应用仍使用自身的角色和存档。确认原应用后才迁移绑定。已有新版选择优先。没有绑定的应用使用独立的回放标识和历史存储目录。账号内旧的无应用前缀标识只对原应用生效。

`check-game-migrations.sh` 让同一份合成档案依次经历空目录、仅安装同类其他应用、恢复陪玩、恢复多席、同时移除两个原项目、按逆序重新安装六个阶段。它会核对角色选择、席位版本与旧句柄的归属。Windows 另用测试目录中独立生成的回放格式，验证相同脚本的另一个项目无法展示原项目的旧字段。Windows 逻辑测试使用 C++17 和 nlohmann/json.hpp。仅运行 Mac 部分可设置 `PHUB_SKIP_WINDOWS=1`。

## 陪玩和多席对局

- 每个陪玩项目通过自己的审核 ID 选择角色、发起代操作授权。没有指定应用的旧调用只在当前有一个可选项目时生效。
- `PHUB_TABLES=1 bash native/tables.sh build` 逐个构建审核表中的多席项目，`verify` 核对脚本和空能力清单的摘要。`demo.sh` 也支持该开关。旧的 `PHUB_SEVEN` 和 `native/seven.sh` 保留兼容。内置模板变更需重新编译。独立更新见下节。
- 每个应用使用独立的角色席位、绑定版本和恢复目标。角色设定变化使对应的存档绑定失效。读取回放优先使用应用生成的公开摘要。没有摘要的旧档可使用已审核的[回放格式](../../../../sdk/miniapp/README.md#旧版公开回放)。旧格式和无应用前缀的存档标识仅保留给创建它们的原应用。
- `check-companions.sh` 生成两个陪玩项目和两个对局项目，测试相同文件名、相同内容的记录能否独立恢复、隐藏和删除。该测试无需模型。

## 桌面和 iOS 普通、陪玩及多席 Lynx 脚本的独立审核

仅对已显式绑定 `marketId` 和 `updateKey` 的 standard、companion、table 和 media 窗口启用。陪玩代操作席位、对局席位、授权范围及应用身份沿用原审核行。媒体窗口必须同时配置这两项或都不配置。未绑定的媒体包仅随包运行，不按名称或摘要匹配市场项目。更新只替换脚本，媒体直连仍需启用对应编译选项。网络清单和 Windows 策略摘要参与签名绑定，临时授权由当前会话管理。修改权限需重新审核并更新宿主内的基线。

多席应用以实际脚本的 SHA-256 标识存档版本。自动恢复查找最近一份兼容的存档。显式选择其他版本的记录会返回 `version_mismatch`。独立更新不继承内置版本的 `compatibleSave`，需要旧版进度时切回仍获准的旧脚本。只有指定的内置版本可以在再次确认后导入其兼容旧档。Apple 在活动文件旁保存原件。Windows 按账号、应用和存档版本保存独立加密副本。备份失败则终止迁移。

`updateKey` 是离线审核方 P-256 公钥的未压缩 X9.63 表示，使用小写十六进制。不要把私钥放到仓库、应用包、Workbench 或常规构建任务。旧配置继续逐字节比对内置脚本。启用密钥和变更能力仍需重建宿主。

1. 审核方对照将要运行的宿主版本核实审核表、内置清单和替换脚本。准备独立决策文件，字段为 `appId`、`releaseId`、`buildId`、`policy`、`sha256`、`bytes`、`validFrom`、`expires`。三个 ID 为小写项目、发行和构建 UUID。策略摘要取自该宿主生成的 `updatePolicy`，覆盖完整审核行。脚本摘要和字节数由人工复核的发行记录提供。起止为 Unix 秒，最长 90 天，结束时刻不含在内。脚本上限 4 MiB。替换包目录应含与原记录完全相同的 app.json 和新版 main.lynx.bundle。
2. 运行 `python3 -B native/distribution/approval.py desktop.json decision.json package > message`。审核方用 ECDSA P-256 和 SHA-256 签署 message 的精确字节，输出 DER 签名。不要添加换行。再运行 `python3 -B native/distribution/approval.py desktop.json decision.json package signature.der > receipt`。只在命令成功后使用输出，工具会复核包内容及签名。
3. Workbench 读取 `DATA_DIR/lynx-approvals/<appId>/<releaseId>/<buildId>.txt` 中的公开凭证。公开清单请求携带 `X-Phub-Lynx-Approval: 1` 才会收到匹配的 `lynxApproval`。服务端只传递凭证。客户端预检和下载时验证版本与签名，安装后每次启动重新校验，Mac 进程管道只发送已校验快照，子进程以自己的公钥再次验签。iOS 在 DeviceMarket 校验后把完整凭证和脚本快照交给原生页面，页面独立验签后只执行脚本部分。Windows 把账号下的凭证和脚本保存在受系统保护的安装副本中。运行器通过只读映射接收快照，复核内置资源摘要和更新签名。三端均沿用内置 app.json。扫码按账号比对实际脚本。没有审核凭证的更新不予执行。
4. 服务器撤下凭证阻止后续下载。已安装副本可离线用至到期，不提供实时吊销或同一策略内的版本防回滚。到期或损坏时重新安装内置版本或删除下载。应用已打开时先关闭窗口。密钥轮换和权限变更另行发布宿主。

在 Flutter 目录执行 `bash native/tests/check-lynx-approval.sh`，验证临时密钥签名、错误凭证、安装前撤回、iOS 账号存储、冷启动和原生验签。配有测试公钥的已签名宿主可另执行 `bash native/tests/check-mac-update.sh receipt package/main.lynx.bundle`。测试在独立沙箱运行，使用模拟目录和真实子进程。
