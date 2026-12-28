# 最近使用进度

四端 Lynx 小程序可使用同一个 SDK 接口。Android 普通页面通过上下文桥接收，iOS、macOS、Windows 使用独立的数字进度接口。独立接口不会启用陪玩。四端 Godot 运行器通过现有的 SDK 请求通道接收进度。Android Web 游戏沿用上下文桥。iOS、macOS 和 Windows 的单文件 Web 运行器通过独立的数字进度接口接收报告。

Android 已发布的 `media-session-v1` 播放器也可调用下表的 Lynx 接口。宿主校验播放器摘要后，限当前登录会话的前台播放器写入。独立通道只提供数字进度，无需传入账号或凭据。旧版 `journal-v1` 播放器与本地预览不提供该通道。Workbench 预览对有效请求返回 `unsupported`，不会保存进度。调用失败时应继续播放。

应用只在有可公开的进度时上报。适合关卡、阅读、课程或播放进度。宿主在「应用 → 最近使用」显示本地化数字，打开、移除、排序和对局回放保持原行为。

| SDK | 示例 |
| --- | --- |
| Lynx 小程序 | `await getHostCapabilitySDK().agent.setRecentProgress({current: 4, total: 12})` |
| Web 小游戏 | `await phub.agent.setRecentProgress({percent: 47})` |
| Phaser Native | `await phub.agent.setRecentProgress({current: 2, total: 9})` |
| Godot | `Phub.set_recent_progress({"current":4,"total":12})` |

Web 游戏可在 `tt.onShow` 或用户操作后调用。宿主可能在首屏之前先挂起页面，调用方应处理失败并在下次进入前台时按需重试。`phub.agent.supportsContext()` 仅表示陪玩上下文可用，不能用它判断进度接口。独立通道只传请求序号和校验过的进度，不接收标题、链接或游戏快照。

Phaser Native 可在首个场景准备好后调用 `phub.game.ready?.()`，无需伪造计分状态。Android 和 macOS 同时检查就绪信号与实际首帧，继续接受旧版计分快照。iOS 和 Windows 沿用首帧判定。进度接口独立于就绪信号。iOS、macOS 和 Windows 每帧最多同时等待 32 个请求，保存最后一个值并分别回执。切出前台时尚未提交的请求可能收到 `closed`。回到前台后应按当前状态重新上报，避免重放旧请求。旧版运行器可能没有这两个方法。

Godot 游戏需要在 PCK 内包含带有 `set_recent_progress` 的 SDK。桌面和 iOS 使用支持 `recent_progress_v1` 的引导脚本，游戏先用 `publish_state` 或原有 `publish` 发布有效的初始状态，再上报进度。通过 `agent_result` 按请求 ID 读取结果。旧宿主可能返回 `unsupported`，页面暂停或关闭时可能返回 `closed`。游戏可继续运行。

一次调用只接受一种形式。当前值和总量均为整数，满足 0 ≤ current ≤ total ≤ 2147483647 且 total ≥ 1。percent 是 0 到 100 的整数。传 `{clear: true}` 清空进度，保留访问记录。达到 100% 不代表胜利或生成回放。禁止附带自定义文案、网址、身份标识或任意其他字段。

无需开启陪玩或选择角色。仅向支持此功能的前台页面开放，按本机账号、应用和启动实例隔离。成功表示宿主已接收，连续写入可能合并为最新值。建议只在进度变化时上报，重新打开应用后从应用存档恢复并上报。该接口不负责保存游戏存档。未接入的宿主、预览或无记录页面可能拒绝调用，调用方应允许主流程继续。

Android 本次启动首次显式上报后，以应用给出的进度为准，包括清空。旧版自动提取的关卡、回合和分数只在未显式上报时生效。传入最近使用的数字不会更新陪玩上下文，也不会触发模型请求。请勿把私密信息编码成数字。
