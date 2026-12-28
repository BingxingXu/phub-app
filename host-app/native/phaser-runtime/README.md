# PHub Phaser 原生运行库

这套调试运行库为一个已验证的游戏包创建独立 QuickJS 会话，默认用 Phaser 3.90.0 的 Canvas 渲染器驱动 NativeScript Canvas。Android 主画布优先用 Skia Ganesh 和 GLES 3，macOS、离屏测试与不支持 EGL 初始化的设备保留 CPU 光栅。Android 调试运行库还提供原生 WebGL 子集，见下文。它只支持随开发构建固定的可信样例。运行库内不提供网络、系统文件、动态模块或浏览器页面，资源限额也不能替代不可信脚本的进程隔离。

iOS 设备库由 [tools/ios.sh](tools/ios.sh) 构建，Windows x64 见 [Windows 构建说明](tools/windows.md)。两端使用 CPU 绘制和编译时固定的游戏资源，完整步骤及验证范围见 [Flutter 宿主](../../flutter/README.md)。

## 独立构建

以下命令在 `phub-app` 仓库的 `host-app/native/phaser-runtime` 目录执行，无需检出父仓库。需要 Python 3、Git、Bash、Rust 和 Cargo、Clang、Node.js 和 npm。macOS 使用 Apple Silicon 和 Xcode 命令行工具。Android 使用 NDK 27.0.12077973 和 CMake 3.22.1。Linux 构建机请将 `ANDROID_HOME` 指向安装的 Android SDK。

```bash
bash tools/build.sh macos-arm64

rustup target add aarch64-linux-android
bash tools/build.sh android-arm64
```

输出为 `out/<平台>/libphub_phaser.a` 和 `out/engine/`。引擎文件与许可证须随宿主打包，游戏目录不提供引擎脚本。Android 用 `bash tools/android.sh` 生成 `out/android/`，其中只有 JNI 库、引擎与许可证。游戏在安装宿主后独立下载。两端构建均对照仓库里的 [可信样例摘要](../../../shared/fixtures/minigame/phaser-canvas.sha256)，修改脚本或素材后必须人工复核变动，不要用下载包提供的摘要覆盖。

首次构建会下载依赖和 Skia 预编译库。`tools/prepare.py` 固定 NativeScript Canvas 提交，并检查四个 crate 适配后的摘要。QuickJS 2026-06-04 复用同仓库的 `../service-runtime/fetch-quickjs.sh` 校验下载。Phaser 校验 UMD 文件与 LICENSE 摘要。可设置 `CANVAS_SOURCE` 指向对应 Git 检出，`PHASER_SOURCE` 指向已安装的 Phaser 3.90.0 包。Cargo 根据 `Cargo.lock` 解析依赖。保留 `deps/`、`target/` 和本机 Cargo 缓存后可重跑构建。

## 离屏回归

在包含 Workbench 的父仓库根目录生成原生夹具，这一步需要已安装 Workbench 依赖。也可从可信开发机直接复制产出的目录供独立仓库测试。

```bash
(cd workbench && bun scripts/phaser-native-fixture.ts --out ../artifacts/phaser-native/stars)
bash phub-app/host-app/native/phaser-runtime/tools/build.sh test artifacts/phaser-native/stars
```

在独立仓库的本目录运行 `bash tools/build.sh test /绝对路径/stars`。该命令在 macOS 执行 JS 宿主测试和有进程超时的 C 测试。后者按真实时钟间隔注入两局输入，覆盖暂停、恢复、重开、两次结算、六次 WAV 回调，并验证同名路径、不同尺寸、像素、限额、跨线程中断和连续关闭。原始预乘 RGBA 帧保存到 `out/*.rgba`，样例每帧拷贝 2,332,800 字节。离屏测试不验证扬声器、宿主签名或系统窗口。

## 无计分场景和最近使用

首次场景准备好时调用 `phub.game.ready?.()`。进度由应用选择上报时机，见[进度约定](../../../sdk/recent-progress.md)。Android 复用上下文桥。Apple 和 Windows 通过 `recentProgressV1` 只开放数字进度，`emit` 回调收集请求，帧结束后再通过 `ph_post` 返回结果。iOS 和 Windows 的包加载入口保留旧签名，Windows 新版宿主与带 `ph_package_open_events` 导出的 DLL 一起构建。

在 Mac 构建 `bash tools/build.sh macos-arm64` 后，执行 `bash ../../flutter/native/tests/check-phaser-progress.sh` 验证真实引擎的首帧像素、连续上报、回执和清空。解锁桌面后执行 `bash ../../flutter/native/tests/check-phaser-window.sh` 验证临时签名窗口。已锁屏时使用 `--expect-background`，该模式只有收到 `closed` 拒绝回执才绘制首帧。

## 会话约定

- 以 [C 头文件](include/phub_phaser.h) 为准。先清零 `PhConfig`，填写 ABI 与可信逻辑尺寸。每个会话仅在一个串行线程上创建、驱动和释放，回调内不重入 JS。跨线程只能发出 `ph_interrupt`，须等所有调用结束再执行一次 `ph_close`。
- `PhHost.read` 将 malloc 分配的字节交给运行库。宿主必须区分引擎与包内路径，限定读取已核验的内容，不得跟随符号链接或允许验后替换。脚本依次为环境、Phaser、适配器、宿主 API 和游戏入口。公开事件通过 `emit` 传递，WAV 由 `audio` 通知宿主播放。
- `ph_step` 接收单调微秒时间、逻辑坐标和宿主拥有的预乘 RGBA 或 BGRA 输出。仅 `PH_OK` 更新帧序号。`PH_PENDING` 表示还不能呈现。`ph_visible(false)` 取消当前触点，恢复首帧重新确定时钟基准。Android 和 macOS 分别确认首次实际呈现与游戏就绪。原生游戏可调用 `phub.game.ready()`，旧包仍可通过首个有效计分快照就绪。iOS 与 Windows 继续按原生首帧判断。
- 宿主先扣除安全区，再对游戏层做 FIT。收到 `backdrop` 后按 cover 铺满背景。宿主独立合成透明游戏层时，在 `host_json` 中设置 `nativeBackdrop` 为 true。Android 可用 `ph_post` 发送 `viewport`，JSON 的 `width` 与 `height` 为可用区域物理尺寸，以便画布背景和外部留白对齐。
- 默认 JS 堆为 128 MiB、栈为 768 KiB，画布和图片各有 64 MiB 预算，单轴最大 4096。脚本或单次调用默认时限为 2 秒，最多处理 1024 个待执行任务。宿主读取与本地绘制是同步调用，QuickJS 中断无法抢占阻塞的宿主回调。

## Android Canvas GPU 呈现与性能测量

Android 的 QuickJS、EGLContext 和 Skia DirectContext 都由同一个游戏线程串行操作。JNI 绑定逻辑尺寸的 RGBA8888、8 位模板、无多重采样窗口。适配器从 Phaser POST_RENDER 确认主画布身份，首次绑定返回 PH_PENDING，等下一次整张画布清除并重画后才 flush、提交和交换窗口缓冲。暂停、失焦、Surface 重建及退出时，先在当前 EGL 上下文中解绑 Skia，再销毁 EGL 资源。保留游戏会话，恢复后重新识别和绑定主画布。

此实现只用于每帧清屏的已核验游戏。主画布直接绘制到默认帧缓冲 FBO 0，常规帧不执行 ANativeWindow_lock 或整帧 readPixels。小画布、资源上传、显式像素 API 和系统合成仍可能搬运像素。无需启用 Phaser WebGL。EGL 初始化失败时，日志 PhaserRender 报告失败阶段，本次会话走原生 CPU 后端。交换失败交给当前窗口的错误处理，过期窗口的结果被丢弃。

使用调试包和对应测试 APK，给 PhaserNativeTest 增加 `-e requireGpu true` 可断言每个成功提交的帧都走 GPU。再加 `-e profile true` 做 20 次开关和 5 分钟持续触摸。profile 的 gpuFrames 和 framesPresented 只统计最后一轮预热后的测量窗口，前 19 次开关的 GPU 断言单独执行。游戏进程日志通过 `adb logcat -s PhaserRender` 查看。

在单个可见的原生游戏窗口保持运行时采集系统实际上屏时间。需要 Python 3.9+ 和 adb。样本数为轮询次数，每次间隔约一秒。首批数据可能包含少量采样前的历史帧。若切换窗口或不同批次没有重叠的呈现记录，重新采集。

```bash
python3 tools/profile_android.py --serial "$PAD" --capture 12 /tmp/phub-gpu.timestamps.gz
python3 tools/profile_android.py /tmp/phub-gpu.timestamps.gz
```

## Android WebGL 开发预览

Android 构建启用 `PH_WEBGL`，在引擎探测前加载 `js/webgl.js`。测试 APK 的[独立场景](../../flutter/android/app/src/androidTest/assets/phaser/webgl.js)显式指定 `Phaser.WEBGL`。协议 1 的 WebGL 开发包指定 `renderer=webgl` 和能力 `phaser-webgl-v1`。Android 在验包后向适配器传入渲染器。未指定类型或使用 `Phaser.AUTO` 时跟随包声明。默认原生目标仍为 Canvas。

`communityDebug` 的 `-PminiGameSandbox -PphaserNative` 构建会固定独立的 [WebGL 摘要](../../../shared/fixtures/minigame/phaser-webgl.sha256)。宿主也固定 Canvas 摘要，两种游戏均通过 Workbench 验包后运行。逻辑尺寸为 1080 × 540。

一个游戏使用一个 EGL 上下文。启动时先绑定离屏缓冲区，绑定 Android Surface 后直接绘制到窗口。解绑时切回离屏缓冲区，保留纹理和程序。显式 WebGL 模式在 EGL 不可用时报告失败。适配器在创建 PostFX 管线时分配渲染目标，确保首帧生效。

当前只覆盖 Phaser 场景所用的 GLES 接口，包括 RGBA8 二维纹理、着色器、缓冲区、帧缓冲和绘制调用。未提供浏览器 WebGL 的完整参数校验、扩展或真正的 EGL 上下文丢失恢复。不得用于不可信脚本。`nativeWebGL` 在首帧和重新绑定 Surface 后分别检查纹理、Shader、自定义 SinglePipeline、反色 PostFX 与 Light2D 的像素和 GL 错误。

### WebGL 资源限制

[src/webgl_budget.h](src/webgl_budget.h) 按每个会话独立记账。缓冲区、RGBA8 纹理各级 mipmap、渲染缓冲区和着色器源码合计上限为 96 MiB，单个缓冲区 64 MiB，单个着色器源码 256 KiB。纹理和渲染缓冲区单轴上限 4096。纹理、缓冲区、渲染缓冲区、帧缓冲区、程序和着色器共用 1024 个对象名。

分配前按新旧差额检查预算。超限抛出 `RangeError`，保留旧分配。成功重分配后更新账目，删除对象归还额度，切换窗口保留账目，关闭游戏释放整个上下文。这里统计逻辑资源用量。默认窗口及离屏表面、临时上传内存、驱动缓存、尚被其他对象引用的已删除资源和着色器编译产物均可能产生额外开销。此限额不能当作进程内存上限。

## 兼容性回归

在本目录运行以下命令。先按上面的步骤生成已核验的引擎和 Android 资源。

```bash
node tests/host.js
node tests/input.mjs out/engine/phaser.min.js
node tests/audio.mjs out/engine/phaser.min.js
bash tools/android-smoke.sh /绝对路径/stars
adb -s "$PAD" push out/android-smoke.tar.gz /data/local/tmp/phaser-smoke.tar.gz
adb -s "$PAD" shell 'mkdir -p /data/local/tmp/phaser-smoke && cd /data/local/tmp/phaser-smoke && tar -xzf ../phaser-smoke.tar.gz && ./smoke stars fixture'
```

最后一项在 Android arm64 API 29 及以上设备运行离屏 C 回归，覆盖两局《接星星》、像素读写、资源路径和预算、中断和关闭。测试音频回调次数不代表扬声器效果。

在 `../../flutter/android` 目录构建调试应用与测试 APK，安装到同一台设备。

```bash
./gradlew -PminiGameSandbox -PphaserNative :app:assembleCommunityDebug :app:assembleCommunityDebugAndroidTest
adb -s "$PAD" shell am instrument -w \
  -e class com.mydeepdesign.phub.PhaserCompatibilityTest \
  com.mydeepdesign.phub.community.minigametest.test/androidx.test.runner.AndroidJUnitRunner
```

[兼容性测试](../../flutter/android/app/src/androidTest/java/com/mydeepdesign/phub/PhaserCompatibilityTest.kt)通过测试 APK 将[同一场景](../../flutter/android/app/src/androidTest/assets/phaser/compatibility.js)交给 WebView 与原生引擎。原生路径要求成功绑定 GPU 并提交画面。WebView 使用相同的 Phaser 发行文件。测试场景不会进入应用包，也不会修改受信任样例。另有 Android 输入、JPEG/WebP/二进制加载及静音 WAV 控制用例。

场景将 [Phaser Examples 固定版本](https://github.com/phaserjs/examples/tree/2053b039d78d13e71168b3be589287e5631adfe7/public/src) 的下列用法改写为可重复检查。使用程序生成的色块替代外部资源。测试覆盖具体行为，不代表整个模块的兼容率。

| 用例 | Examples 中的路径 | 检查内容 |
| --- | --- | --- |
| 动画 | animation/animation repeat event.js | 两帧切换与重复 |
| Arcade | physics/arcade/add body to shape.js | 给矩形添加刚体并推进世界 |
| Matter | physics/matterjs/add body to world.js | 场景插件与运动 |
| 地图 | tilemap/create from array.js | 创建图层、读取瓦片、检查颜色 |
| 粒子 | game objects/particle emitter/click explode burst.js | 爆发数量 |
| Tween | tweens/callbacks.js | 中间时刻的插值 |
| 相机 | camera/background color.js | 第二个视区的颜色 |
| 遮罩 | display/masks/geometry mask from shape.js | Canvas 使用 Graphics 路径，检查边界内外像素 |
| 容器 | game objects/container/add tilesprite to container.js | 容器内 TileSprite 滚动后的相邻像素 |

[WebGL 示例测试](../../flutter/android/app/src/androidTest/assets/phaser/webgl-examples.js)基于同一固定版本的八个示例，使用 Phaser 3.90 的 `setTintFill` 和 `createBitmapMask` 适配新版示例的着色与滤镜 API。检查 13 个像素位置及文字区域。`webGLResourceBudget` 另做 18 项分配、拒绝和释放检查。

| 官方示例相对路径 | 覆盖行为 |
| --- | --- |
| display/tint/single color tint.js | 单色着色 |
| display/tint/tint fill.js | 黑色纹理填色 |
| display/tint/tint and alpha.js | 半透明着色 |
| display/tint/corner tint.js | 四角插值 |
| game objects/sprites/sprite blend modes.js | ADD 混色 |
| game objects/render texture/shape to render texture.js | 绘制形状与透明边界 |
| display/masks/graphics bitmap mask.js | Graphics 位图遮罩 |
| display/masks/dynamic texture as bitmap mask.js | 动态纹理遮罩 |

Android 音频通过 Phaser 的 HTML5AudioSoundManager 维护播放状态，由 MediaPlayer 播放已校验的包内 WAV。每个游戏最多保留 16 个音频资源、32 MiB 和 8 个播放实例。其他平台仍使用既有的音频回调。图案会保留源图像快照并计入图片预算。静态 WebP 解码使用锁文件中固定的 image-webp。Android GPU 的 Canvas 路径与 Phaser WebGL 使用不同的接口。
