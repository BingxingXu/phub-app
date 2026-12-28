# Android Avatar P0

仅用于 arm64 communityDebug 实验入口 Avatar · P0。正常构建不加 avatarP0 属性，正式页面和服务均不变。

## 复现

1. 在 Linux 构建机准备好 phub 的 communityDebug 构建依赖，包括宿主生成源码、资源、QuickJS、llama.cpp 及许可证、Gradle 缓存和 NDK 27.0.12077973。进入 host-app/flutter/android 后运行 `bash avatar-p0/build.sh`。脚本下载并校验 [Ayatsuri2D 0.6.6](https://github.com/Ayatsuri2D/ayatsuri_2d/releases/tag/v0.6.6) 的 Android arm64 SDK，编译 JNI 和 GLES 渲染器，开启实验源集并生成 app 和 androidTest 两个包。
2. 在 Mac 指定 USB 真机，设置 ANDROID_SERIAL。用 adb install -r -t 依次安装 arm64 communityDebug 和对应 androidTest APK。该调试包和普通社区调试包共用应用 ID。
3. 从 [Rhaps 的原始页面](https://rhapsperhaps.itch.io/free-slime-model) 自行下载 VTube Studio Folder 并解压。美术、绑定均为 Rhaps。仅供本地测试，请勿提交、打包或转发原始或修改版模型。进入 host-app/flutter/android 执行以下命令。

```sh
bash avatar-p0/load.sh /path/to/SlimeModel_vts
adb shell am instrument -w -e class com.mydeepdesign.phub.AvatarLabTest com.mydeepdesign.phub.community.test/androidx.test.runner.AndroidJUnitRunner
adb shell am start -n com.mydeepdesign.phub.community/com.mydeepdesign.phub.AvatarLab
```

## 验证范围

- 使用 GameViewport 容纳星星触控小游戏、带示例消息的 Transcript 和内置 Lynx 示例。独立 TextureView 在页面上方、通知下方。没有连接线上会话、游戏业务、MiniService 或 MCP。
- 单指拖动，双指缩放，各页面独立保存位置和大小。按下时以 96 × 144 的透明度采样决定手势归属。点角色触发自制点头曲线。模型没有附带动作文件。惊讶、嫌弃和奶酪来自模型表达式，字符串数值在内存中转为数字。
- 独立 EGL 线程以约 30 fps 更新，渲染缓冲 480 × 720。解码时将三张 4096 贴图各缩小一半，RGBA8 理论合计 48 MiB。隐藏会暂停更新并保留资源。切换页面重新加载。显示的毫秒数包含更新、提交与交换缓冲等待，不代表独立 GPU 时间。
- 目前只验证这一个模型的参数、纹理和遮罩组合。未覆盖任意用户导入、完整混合模式、长时间温升或多机型兼容性。

## OPD2510 真机结果

首屏占位尺寸导致纹理已有内容但屏幕看不到角色。改为在 onMeasure 内确定子视图尺寸，并增加可见尺寸和像素断言。AvatarLabTest 在真机通过 1 个组合用例，覆盖透明区点击、拖动、双指缩放、页面重新挂载和隐藏恢复。人工截图确认三个页面及三种表情。点头时日志记录 motion=0，物理输出随时间变化。社区包检查通过，33 个原生库满足 16 KiB 检查，未内置模型。

星星游戏单轮短采样，每种状态约 6 秒。CPU 按进程用户态和内核态时间差除以墙钟时间计算，单核满载为 100%。GPU 为 gfxinfo 的 HWUI 直方图，不能独立归因到角色渲染器。

|状态|进程 CPU|窗口帧耗时 P90|GPU P90|进程 PSS|卡顿帧|
|---|---:|---:|---:|---:|---:|
|显示，角色约 30 fps|66.7%|14 ms|10 ms|250 MiB|0/738|
|隐藏，保留纹理|43.9%|11 ms|6 ms|253 MiB|0/744|

两次均保留模型，无法据此估计卸载后的内存收益。不同采样轮次的刷新率及 CPU 有波动，需在实际游戏和多档设备上做长时间复测。
