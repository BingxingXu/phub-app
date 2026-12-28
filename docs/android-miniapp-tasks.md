# Android 小程序的两个进程槽位

首页与各任务的入口保留在主进程。普通及内置 Lynx 小程序、Lynx 游戏和 WebView 小游戏共用两个槽位，每个槽位同一时间承载一个任务。Godot 沿用独立的 `:godot`，VF 剧情沿用原宿主，两者都不占槽。

## P0 异常处理

[HostMiniappActivity](../host-app/debug-verifier-overlay/HostMiniappActivity.kt) 按 Lynx 的 fatal 标记处理错误。非致命错误只记录，致命错误或首屏超时显示失败页。主进程的任务入口监听子进程 Binder 和 Activity 返回结果。渲染进程异常退出后，可点击「重新打开」或「关闭」。正常关闭会移除对应卡片。

`mini-runtime-errors` 按进程和阶段覆盖最近一次记录，包含时间、应用标识、错误码和严重程度。调试包还写入首屏应用标识和 PID 供真机测试读取。诊断记录不保存页面内容、令牌或资源地址。

## P1 进程与数据

[Manifest](../host-app/flutter/android/app/src/main/AndroidManifest.xml) 声明非导出的 Activity、采集服务与 Provider。主进程完成原有校验后，由 [MiniTaskActivity](../host-app/debug-verifier-overlay/MiniTasks.kt) 签发一次性启动票据，通过同 UID 的 Messenger 交付资源描述。任务卡片的 Intent 只带任务标识和启动元数据，不带访问令牌。WebView 游戏在同一槽位内转交给游戏 Activity。Android 9 及以上为两个 WebView 进程设置各自的数据目录。

[MiniHostProvider](../host-app/debug-verifier-overlay/MiniHostProvider.kt) 集中读写指定的共享偏好，并在主进程串行刷新登录凭证。较大的消息使用文件描述符传递。[SlotInference](../host-app/debug-verifier-overlay/SlotInference.kt) 将端侧推理交给主进程，避免每个槽位各加载一份模型。两个进程共享应用 UID，不能作为不受信任代码的安全沙箱。主进程内的原生推理等能力发生致命故障仍可能导致首页退出。

## P2 槽位分配

[MiniTasks](../host-app/debug-verifier-overlay/MiniTasks.kt) 从系统任务和待启动请求读取占用情况，按账号、登录状态、应用、预览和内置标记识别任务。重复打开优先切回原卡片，主动更新或重新预览会替换原实例。新应用使用空闲的 `:miniapp0` 或 `:miniapp1`。两个位置都被占用时，用户可选择关闭其中一个或取消。关闭前会提示未保存的进度可能丢失。槽位占用按任务计算，Android 可能缓存已空闲的进程。

## P3 最近任务与恢复

每个任务使用独立的文档任务栈，显示应用名和 PHub 图标。进入后台时，Lynx 页面收到隐藏事件，宿主暂停媒体和陪伴，WebView 游戏也执行暂停。账号变化后旧任务失效。

- 主进程仍持有已验证资源时，重试会检查账号并重新签发票据。
- 任务入口重建后，内置小程序 从安装包重新校验，公开应用尝试重新校验本地缓存。缺少有效缓存、私有资源或失效预览时，需要从 PHub 重新进入。
- 重建会设置 `taskRestore`。小程序依赖自身存档，不保证恢复内存中的页面、对话或游戏进度。

## 验证

在 Android 工程中运行 `./gradlew -PvideoSandbox :app:testCommunityDebugUnitTest :app:assembleCommunityDebug :app:assembleCommunityDebugAndroidTest`。在真机上安装相同签名的测试宿主和测试 APK，确保独立的 videotest 包无遗留小程序任务，并将 测试视频应用的 main.lynx.bundle 放入该包的 cache/video-app.bundle。

[MiniSlotsDeviceTest](../host-app/flutter/android/app/src/androidTest/java/com/mydeepdesign/phub/MiniSlotsDeviceTest.kt) 检查双开、重复启动、终止一个测试渲染进程后另一个槽位及主进程存活、重试出首屏，以及第三个 WebView 游戏替换指定任务。确认测试输出包含 PID 和替换结果，避免把前置条件不满足导致的跳过当作通过。该场景模拟进程退出。发布前还应覆盖真实原生崩溃、低内存回收整个宿主、切换账号、并发刷新、播放续播和 BLE、语音、推理的长时间切换。

## 其他平台公开的做法

- uni 小程序 SDK 的 Android 文档介绍了多进程实现，特别提醒跨进程跳转时使用 singleTask 可能导致返回到错误页面。[uni 小程序 SDK 接入](https://nativesupport.dcloud.net.cn/UniMPDocs/UseSdk/android)
- FinClip Android SDK 可按请求选择单进程或多进程，默认使用多进程。其文档说明了进程间通信和资源管理的考虑。[启动配置](https://www.finclip.com/mop/document/zh/runtime-sdk/android/api/api-applet-manage.html) · [Android 机制](https://www.finclip.com/mop/document/zh/runtime-sdk/android/android-principle.html)

这些资料支持把进程隔离作为独立的工程决策，不能据此推断微信或支付宝当前版本的任务栈实现。
