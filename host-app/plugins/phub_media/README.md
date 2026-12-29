# phub_media

Flutter 与四端原生播放器共用的控制器。Dart 入口是 [lib/phub_media.dart](lib/phub_media.dart)。原生模块仍由宿主构建和注册。协议和原生边界见[宿主接口](../../../docs/phub-media-wire.md)与[时间轨道协议](../../../docs/video-timeline.md)。

## 生命周期

- 宿主的 `Business.videos` 按账号持有一个 `VideoQueue` 和 `PhubMediaController`。通过 `ProfileMediaPlatform` 调用 `hostSettings`，原生端复核账号、视频和授权。切换账号或引擎结束时调用 `dispose()`。返回视频列表不取消已批准的任务。
- 首次 `read()` 获取能力和扩展目录。旧宿主仍使用原生窗口播放和原有分析动作，`supportsSessions` 为假，不支持远程控制和按时间预览。新宿主返回 `mediaVersion: 2`。
- 自动刷新使用 `poll()`。可见列表或详情约每秒刷新，进入详情时列表暂停，后台语音队列按需每两秒检查。仅当宿主声明 `supportsAnalysisProgress` 且任务唯一时才尝试只读进度。手动刷新用 `read()`，任务或阶段变化时获取完整状态，连续 9 次进度更新后也会完整刷新。进度消息不会续期云端授权。
- `download(candidate, wifi: true)` 使用下载候选句柄，下载完成后用户在详情中选择要分析的项目。离线播放使用 `open(MediaSource.download(id))`。开启陪看前由宿主展示当前模型和已安装角色，单独确认后传入 `WatchGrant`。换角使用 `player.watch(grant)`，关闭陪看传 `null`。
- `player.session` 和 `player.state` 跟随原生窗口。命令和事件请求串行执行，每次事件请求结束至少 250 ms 后再请求。播放器关闭会终止轮询。账号退出时原生宿主负责释放窗口。

## 连接在线播放器

HostVideo 对自有授权单源 MP4 的支持见[原生媒体构建与测试](native/README.md)。受保护来源仅在原播放器内使用，不提供下载、轨道分析和 AI 陪看权限。小程序先检查 `video.getSupport().capabilities.clearKey`。这个能力与普通在线播放的下载候选、普通控制句柄相互独立。

当账号已有加载完成且允许控制的原生播放器时，`read()` 可返回 `authorizedSourceId`。控制器将其表示为 `media.authorizedSource`，类型为 `MediaSource?`。它和 `candidate` 各自独立。请按当前快照判断是否显示入口，不能用下载候选、URL、请求头或媒体信息构造控制请求。

在「下载与分析」点击「连接当前播放器」时调用以下代码。若正在控制离线视频，页面会先确认关闭离线播放器。连接成功后沿用原生播放进度及播放或暂停状态。

```dart
final source = media.authorizedSource;
if (source != null) {
  await media.open(MediaSource.authorized(source.id));
}
```

后续操作使用 `media.player.command(...)` 发送 `MediaCommand.play()`、`pause()`、`seek(positionMs)`、`speed(value)` 或 `volume(value)`。在线会话禁止 `WatchGrant` 和 `watch()`。点击「断开控制」调用 `media.player.close()`，原始窗口保持打开。账号、窗口、来源或授权变化时旧会话失效，刷新后需手动连接新来源。

## 调用示例

在宿主视频详情页已完成首次读取后，单独重算亮度并查看首分钟。分析是异步任务，宿主在任务运行期间每秒刷新一次状态，`progress` 流提供任务阶段和进度。轨道请求只在用户打开预览时执行。

```dart
final plan = media.registry.configure([brightnessId]);
if (plan.runnable) {
  await media.analyze(downloadId, plan);
}
// 完成后按用户选择的轨道打开预览。
final result = await media.listTracks(downloadId);
final track = result.tracks.firstWhere((item) => item.producer == brightnessId);
final page = await media.previewPage(
  track,
  startMs: 0,
  endMs: track.durationMs <= 60000 ? track.durationMs + 1 : 60000,
  limit: 64,
);
```

- `registry.configure` 按稳定生产者 ID 解析依赖。传入 `prepared: true` 可复用现有备课。当前视频行满足 `local == true` 且 `audioReusable == true` 时，传入 `audioReady: true` 可让依赖声音的脚本复用曲线。`plan.reuseAudio` 供确认界面展示。用户明确选中 `audioId` 时仍重算声音。仅刷新进度时计划仍有效，目录、脚本摘要或权限改变后需重新生成计划。内置 AI 备课需要再次确认模型目的地和语音服务，使用宿主的 `VideoQueue.analyze` 启动私有语音交换目录，角色只在播放时传入。
- `AnalysisProgress` 用 `jobId` 区分任务，`running` 为假表示此任务已停止更新。百分比未知时 `percent` 为 -1，按 `stage` 显示阶段或提示用户刷新状态。具体结果以返回的视频行和轨道列表为准。
- `onCancelRequested` 让宿主立即停止当前任务的输入。回调按视频和任务 ID 生效，可能与页面停止操作重合，需允许重复调用。进度读取尚未返回时，页面先关闭匹配的 ASR 传输。原生取消仍需在读取完成后复核任务 ID，防止取消接替它的新任务。
- `cancel` 按视频和当前任务 ID 取消。重试使用新的计划。仅当 `media.canResume(downloadId, plan)` 返回 true 时才可传 `restart: false`。继续分析只恢复本地任务，不使用旧的云端确认。删除单项结果调用 `removeOutput(downloadId, producerId)`，卸载扩展调用 `uninstallExtension`。控制器提交时附带所选第三方脚本摘要。脚本更换、卸载或权限变化后重新读取快照并选择。
- 用 `page.entries` 展示当前页。如果 `page.nextOffset` 有值，用户点击下一页时沿用前一页的窗口和轨道，向 `previewPage` 传入 `offset: page.nextOffset!`。没有游标时停止，避免同一时间戳的条目丢失或重复。旧的 `preview` 仍可读取第一页。
- 窗口按 `availableAtMs` 过滤，左闭右开。最后一段可查询至 `durationMs + 1`，每次最多 64 条。播放器取证和模型历史由原生端管理，Flutter 不读取媒体帧和完整轨道。

## 验证

在 `host-app/flutter` 执行以下命令。测试使用模拟的原生协议响应，覆盖控制器、旧宿主和真实 Flutter 设置页。实机播放及模型服务仍需单独验收。

```sh
flutter test --no-pub test/phub_media_test.dart test/video_queue_test.dart \
  test/download_prep_test.dart test/android_settings_test.dart test/host/android_plugins_test.dart
```

语音回归使用合成 PCM、进程内接收器和本机回环 HTTP，不会访问外部语音服务。以下命令同时输出包含文件轮询时间的传输基准。指定 `--dart-define=TINYASR_FIXTURE=<样本绝对路径>` 可另测中文和英文录音。

```sh
flutter test --no-pub -r expanded --dart-define=TINYASR_SYNTHETIC=true \
  --dart-define=PHUB_TIMELINE_BENCH=true test/host/video_asr_test.dart
PHUB_TIMELINE_BENCH=1 bash ../plugins/phub_media/apple/tests/check.sh
```
