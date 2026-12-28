# Android 透明 FlutterView 验证

此目录只在传入 `-PoverlayProbe` 时参加构建。使用独立包名 `com.mydeepdesign.phub.community.overlay.minigametest`、调试签名和 Dart 入口 `lib/overlay_probe.dart`。不要发布验证包。日常宿主使用 RuntimeOverlay 和 runtimeOverlayMain，实验使用的广播、探针和测试场景均不进入日常包。

在 Linux 上按宿主构建流程准备 Flutter 依赖、Android SDK、NDK、QuickJS、Ayatsuri2D 和已校验的示例资源。进入 `host-app/flutter` 后运行以下命令，传入本地可信的《秘境珠链》游戏包。AOT 模式关闭 Android 代码压缩，使用 Flutter release 引擎。

```sh
bash android/app/src/overlayProbe/build.sh /path/to/game.pck aot
```

在已安装测试包且已解锁的真机上执行。每次启动会停止上一次运行的隔离测试包。

```sh
export ANDROID_SERIAL=设备序列号
for runtime in lynx web godot; do
  bash android/app/src/overlayProbe/measure.sh "$runtime" native
  bash android/app/src/overlayProbe/measure.sh "$runtime" avatar
done

# 反向复测，每种模式独立启动进程
for runtime in godot web lynx; do
  bash android/app/src/overlayProbe/measure.sh "$runtime" avatar
  bash android/app/src/overlayProbe/measure.sh "$runtime" native-only
done
```

- `native` 依次测基线、原生 AvatarLayer、原生 AvatarLayer 加静态 Flutter 按钮。`avatar` 在新进程直接载入 Flutter 按钮及 AvatarView，避免原生加载过的资源留在内存。省略第二个参数可复测基线、静态 Flutter 按钮、Flutter 立绘的连续加载过程。设置 `PROBE_RESULTS` 为已创建的目录可保存截图。
- 两种立绘都使用 APK 内置角色。可见区域宽度为屏幕短边的 34%，高度为其 1.5 倍。固定原生纹理 480×720，保留 Flutter 当前绘制分辨率。原生帧数取渲染器计数差，Flutter 帧数取分批送达的光栅帧回调，均用作动态性检查，不能直接当作游戏 FPS。
- 每组先等待 4 秒，再采两次 6 秒窗口统计。测试时不要触屏。脚本只对前台测试窗口发送测量指令。广播及启动入口要求系统 DUMP 权限。
- 宿主窗口用相同的 3×3 像素刷新标记触发绘制。P95 取 Android FrameMetrics 的 TOTAL_DURATION，单位为微秒。CPU 为本进程所有线程累积的毫秒，PSS 为该运行进程的 KiB，不含独立 WebView 渲染进程。Godot 单独统计 SurfaceFlinger 最近一段呈现时间戳。
- Flutter 立绘使用现有 AvatarView，约每 500 毫秒读取一张 64 像素宽的透明度图。原生层只在首指按下时决定归属，同一手势后续事件沿用该归属。边缘可能受缩采样和姿态变化影响。不同手指不能同时分别控制游戏和立绘。
- 触摸探针在测试实例上临时监听运行视图并向 Android 内容根视图注入双指序列。预期日志为 `touch [0, 5, 2, 6, 1]`。另用设备输入验证拖动、菜单拦截、透明部分和游戏响应。测试模式不连接账号、授权及推理功能。

结束后卸载该隔离包，并按项目约定清理本次生成的临时 APK。

## 集成路径复测

在 Linux 上运行 `bash android/app/src/overlayProbe/build.sh /path/to/game.pck integrated`，使用宿主 Dart 入口和真实 Flutter 覆盖层。保持独立包名与调试签名。安装后逐个运行 `bash android/app/src/overlayProbe/measure.sh lynx native-only`，把 lynx 换成 web、godot 复测其他运行时。这一模式下 native-only 将相同内置角色输出到宿主 Flutter Texture，关闭旧探针的第二引擎入口。实验手动挂载角色，不模拟账号、陪玩授权或语音推理。
