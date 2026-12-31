# phub Android

在这里直接打开 Android Studio 工程，无需运行 Sparkling 模板生成器。Gradle 使用 JDK 17、Android SDK 37.2、Build Tools 37.0.0、NDK 27.0.12077973 和 CMake 3.22.1。另需 npm、Python 3、Bun。

初次检出或更新原生依赖、AIDL、共享资源后执行以下命令。

```sh
cd host-app/flutter
flutter pub get
cd android
./prepare.sh
./gradlew :app:testCommunityDebugUnitTest :app:assembleCommunityDebug
python3 tools/verify_apk.py --community app/build/outputs/apk/community/debug/*.apk
```

准备脚本会安装锁定的导航依赖，校验 QuickJS 和内含 ONNX Runtime 的 Sherpa AAR，复制 AIDL 和图标，从 shared/design 生成主题与市场图片。社区版不包含专有设备驱动。默认使用内置的 [LtVox U16](https://github.com/lotsbiss/ltvox-esp32c3)，无需下载。声学模型、声码器和词库编入 libphub_ltvox.so，通过 JNI 按句返回 16 kHz 单声道音频。源码与资源版本见 [ltvox/README.md](app/src/main/cpp/ltvox/README.md)。在「我的 → 语音模型」也可按需下载 [Tiny Mix 中英双语男女声](tinymix/README.md) 或 [NeuTTS Mini 1](https://phub.mydeepdesign.com/#neutts)。NeuTTS 使用 [Neuphonic 官方运行库](https://github.com/neuphonic/neutts) 和 Lin 音色，关闭遥测。首次准备需 NDK 28.2.13676358、CMake、Ninja、JDK 和 zip。模型权重由 PHub 官网按需分发（含音色编码器约 122 MiB），音色样本只在本机处理。运行库及权重适用 NeuTTS Open License 1.1，正式分发前需核对许可兼容性和商用限制。单元测试结果在 app/build/reports/tests/，按 ABI 拆分的 APK 在 app/build/outputs/apk/community/debug/。

通过环境变量或用户级 `~/.gradle/gradle.properties` 设置客户端配置，同名环境变量优先。以下为示例，替换为对应部署的真实值。

```properties
WORKBENCH_RELEASE_ORIGIN=https://studio.example.org
WORKBENCH_AUTH_ORIGIN=https://auth.example.org
WORKBENCH_AUTH_KEY=sb_publishable_example
# GOOGLE_WEB_CLIENT_ID=123-example.apps.googleusercontent.com
```

三个 `WORKBENCH_*` 字段需一起设置或全部留空。留空可编译，登录、发布版访问和代理连接测试不可用。代理测试只向配置的主站 `/workspace` 发送不带凭据的 HEAD 请求。只使用 Supabase publishable 或旧版 anon key。服务端密钥不得进入安装包。`PHUB_MAVEN_REPO` 可选，指向本机已准备的 Maven 镜像目录。

需要单独安装的测试包时，给 Gradle 命令加上 `-PminiGameSandbox :app:assembleCommunityDebugAndroidTest`，调试包名为 `com.mydeepdesign.phub.community.minigametest`。

### Android 视频页面真机验证

给社区调试构建增加 `-PvideoSandbox :app:assembleCommunityDebugAndroidTest`，安装独立的 `community.videotest` 调试包及配套测试包。构建保留正式网络限制，仅调试包声明不可从外部启动的测试 Activity。用同一次构建的可信脚本和清单运行以下命令。

```sh
bash tools/check-video-page.sh "$ANDROID_SERIAL" "$BUNDLE" "$MANIFEST" smoke
bash tools/check-video-page.sh "$ANDROID_SERIAL" "$BUNDLE" "$MANIFEST" full
```

第一条验证首屏和陪看注册，第二条继续验证角色及陪伴操作。脚本比较传输前后的摘要，仅验证指定输入的一致性。它不会授予正式市场权限或登录服务。下载和分析测试另需音频模型，首次运行依赖可用的模型源。

### Android 访客角色与分享验证

在下方 Flutter 社区调试命令中同时启用 `-PminiGameSandbox -PparitySandbox`，构建并安装调试包及配套 AndroidTest 包。专用包名为 `com.mydeepdesign.phub.community.parity.minigametest`。完整游戏回归仍使用默认小游戏调试包。

在已解锁的空闲 Android 真机上使用独立访客数据。此项无需安装模型。先验证账号与设备权限隔离、10 个设置页面及单次返回，然后验证会话隔离与取消系统分享，再创建“小松”、改名为“松果”并进入对话。两个名字带同一随机后缀，以免误改上次的角色。测试角色留在隔离包内。日志目录必须是新目录。离线复查会核对测试名、完成状态、应用截图标记和业务结果。

```sh
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" --parity "$LOG_DIR"
python3 tools/test_flutter_host.py --replay --parity "$LOG_DIR"
```

同一访客包打入 Lynx、WebView、Phaser 和 Godot 示例后，可在无运行中任务的情况下验证桌面入口、授权恢复和卸载、四个运行时的进程存活及三张独立任务卡。使用单独的日志目录。

```sh
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" --parity-runtime "$RUNTIME_LOG_DIR"
python3 tools/test_flutter_host.py --replay --parity-runtime "$RUNTIME_LOG_DIR"
```

hostSources 从 ../../debug-verifier-overlay 生成包名已替换的 Kotlin 源文件。请编辑源文件，避免修改 build 下的生成结果。原生服务运行时直接使用 ../../native/service-runtime/CMakeLists.txt。覆盖安装前核对 APK 与设备现有包的签名，禁止卸载清数据解决签名不匹配。

官方包安装后可在解锁的设备上运行 `ANDROID_SERIAL=<设备序列号> python3 tools/smoke.py`。脚本逐个打开四个主页面，检查选中状态并回到聊天页。此测试不覆盖登录、发送消息、蓝牙硬件或系统音频授权。

可传入 `--history` 打开已有的本机历史对话并验证前后台恢复。需事先有一条可见的已保存会话，测试不发消息、不删除记录。

可用 `-PphubBuildTools=37.0.0` 指定构建工具版本。内存受限时使用 `--max-workers=1 --no-daemon -Pkotlin.compiler.execution.strategy=in-process`。Gradle 依赖从 Google Maven 和 Maven Central 下载，离线前请确保构建与测试依赖均已缓存。


## 本地示例

在 Android 10 或更高版本安装对应 ABI 的社区 Debug APK，包名为 `com.mydeepdesign.phub.community`。打开「应用 → MiniService · Local demo」，点击 Run local service 并同意授权。预期显示 Ready → Stopped。取消授权不启动服务，离开页面即关闭会话。示例只加载 APK 内的固定资源，通过隔离进程调用无设备服务。调试桥仅开放读取和停止，不使用真实蓝牙或账号，也不覆盖生产分发和设备控制。

社区 Debug 只暂存 `shared/fixtures/android.sha256.json` 审核的五份示例文件。服务身份取自清单，必须与页面依赖和调用请求一致。替换示例时同步审核依赖、文件及锁定摘要。APK 校验会拒绝缺失、重名或额外的示例文件。

社区 Release 用 `:app:assembleCommunityRelease`，校验工具加 `--community --release`。该检查复用仓库的 `tools/host_boundary.py` 和共享样例，检查预览资源以及编进库的原始示例页面和服务脚本。各变体均检查本地配置文件、签名材料和构建映射的文件名。此检查不识别任意改名或重新编码的敏感内容。发布签名由维护者单独提供。

发布 arm64 版本前，在 Linux 上安装 Python SCons 4.8.1 和 Android NDK 27.0.12077973，设置 `ANDROID_HOME`，在本目录运行 `bash build-godot-arm64.sh`，再执行 Gradle Release 构建。脚本校验 Godot 4.4.1 源码摘要，以 16 KiB 页对齐重建运行库并配套使用 NDK 的 libc++。构建使用引擎自带的帧调度，未启用可选的 Swappy。其他 ABI 仍使用上游 AAR，需独立验收。用 4.4.1 导出的二进制 GDScript 验证加载和桥接，跨次版本的运行库可能拒绝加载这些脚本。

Android 设备驱动通过 Workbench 服务市场分发。本地媒体会话预览仅在调用 Gradle 时显式指定 `PHUB_MEDIA_PREVIEW_BUNDLE`（兼容 `VF_GAME_BUNDLE`）才进入官方构建。旧版暂存目录中的播放器和 `skg/` 会被忽略。最终 APK 若仍含有 `assets/skg/` 将无法通过校验。

发布前对最终 APK 运行以下检查。工具从 Android SDK 的 Build Tools 37.0.0 查找 dexdump，也可以用 `--dexdump` 指定路径。它会检查 Lynx 反射构造函数和 Fresco 接口调用。覆盖安装签名包后，在真机上分别打开普通图文小程序、视频页和画布游戏，确认首屏有实际内容且可交互。仅检查宿主启动和主导航无法发现小程序空白问题。

```sh
python3 tools/verify_apk.py --release app/build/outputs/apk/official/release/*.apk
```

## 本地对话与视觉输入

在 Linux 构建机上运行 `./prepare.sh` 时会拉取固定提交的 llama.cpp 并编译 JNI。已有依赖的工程也可以在 `host-app/flutter/android` 单独运行 `bash build-llama.sh`。脚本需要 ANDROID_HOME、Git、NDK 27.0.12077973 和 SDK CMake 3.22.1。更新 llm.cpp 后需重新运行脚本，再用 Gradle 打包。可用 PHUB_LLAMA_CACHE 指定独立源码及编译缓存目录，LLAMA_JOBS 设置并发数。

Android 8 以上、ARM64 且具有 ASIMDDP 的设备可在「我的 → 对话模型」选择 OpenBMB MiniCPM5 1B（仅文字）或 Qwen3.5 0.8B 的 Unsloth 或 Huihui 未审查版，均为 Q4_K_M。其他量化和 2B 仅用于仪器测试。只接受清单中的 SHA-256。模型保存在 noBackupFilesDir/llm。下载未完成时退出设置会暂停，下次点下载可续传。选中已安装的模型后，首页角色聊天走本地推理。先停用或切换，再删除模型。启用朗读时，请选择 LtVox 等本地音色以保持离线，在线音色仍使用原语音服务。

两款 Qwen 下载自动包含各自的 F16 视觉投影。手动导入时可在更多菜单补装视觉文件。在聊天页用「添加图片」选一张图并输入问题。图片按长边最多 512 像素缩放，仅参与本轮推理，不写入历史。选择本地模型、进入模型设置、聊天页或会话时后台预热，首次看图时加载视觉投影，空闲三分钟后释放。已选模型可在「对话模型」点「测试生成速度」。固定陪玩问题最多生成 64 个 token，单独显示预热后的首 token 延迟。速度取首末 token 间的生成间隔数除以耗时，不含预热、提示词处理和语音合成，测试不写聊天记录。本地对话采用非思考模板、4096 上下文、256 批大小。生成使用 4 线程，8 核及以上设备处理输入用 6 线程。短中文闲聊和独立游戏状态问答最多生成 96 个 token，其他任务最多 512 个。Qwen 闲聊使用 top-k 20、top-p 0.8、温度 0.7，选择题、状态判断、看图和测速使用确定性解码。MiniCPM5 自由生成使用温度 0.7、top-p 0.95。Unsloth Qwen 原生游戏自由生成使用温度 1、top-k 20、存在惩罚 2。详见[陪玩真机对比](tools/cpm5/README.md)。其他模式沿用原有重复惩罚，Qwen 闲聊另用 DRY 降低重复最近 768 个 token 中长片段的概率。异常历史仅在构造本轮提示时压缩，原始聊天记录不变。MiniApp 游戏授权、实时陪玩和代玩路由保持原样。

### 真机复测

用 `./gradlew -PvoiceSandbox :app:testCommunityDebugUnitTest :app:assembleCommunityDebug :app:assembleCommunityDebugAndroidTest` 构建独立测试包和测试 APK。两者都安装后，在「phub 语音测试」中准备三个模型及视觉投影。以下测试在没有测试沙盒或缺少模型时会跳过，需检查 logcat 确认产生了对应条数的输出。测试会播放 LtVox 声音。

```sh
runner=com.mydeepdesign.phub.community.voicetest.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e rounds 3 -e class com.mydeepdesign.phub.LocalBenchmarkTest "$runner"
adb shell am instrument -w -e class com.mydeepdesign.phub.GameBenchmarkTest "$runner"
```

LocalBenchmarkTest 用访客临时会话覆盖流式生成、历史存取、看图与朗读，每轮 18 条 PhubBench。GameBenchmarkTest 用公开局面离线回放，输出 36 条自由回答和 18 条二选一 GameBench，不会提交动作。游戏更新后，将 phub-miniapps 检出到 phub-app 同级的 miniapps 目录，在 host-app/flutter/android 运行 `bun tools/game-bench.ts` 刷新夹具。较长测试请实时保存 `adb logcat -s PhubBench:I GameBench:I HostVoice:D`。first、audio、gen、end 是从请求开始到首段可显示字符、AudioTrack 开始播放回调、文本生成结束和最后一段播放结束回调的毫秒数，不含物理扬声器延迟。

### 2B 与游戏状态对照测试

仅仪器测试可另选 [Qwen3.5-2B Q4_K_M](https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/tree/f6d5376be1edb4d416d56da11e5397a961aca8ae)，权重约 1.28 GB，专用视觉投影约 668 MB。两个仓库的 mmproj-F16.gguf 同名但不能混用。安装时按模型大小选择导入行，应用会分别校验并保存，切换模型后仅在对应投影已安装时显示图片按钮。

在前述语音测试包内准备 0.8B 与 2B 的 Q4_K_M，按需准备 2B 视觉投影。以同一台设备、同一语音引擎连续测量。每个脚本组只回放公开测试局面，不接管真实游戏。

```sh
runner=com.mydeepdesign.phub.community.voicetest.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e compare paired -e class com.mydeepdesign.phub.GameBenchmarkTest#companion "$runner"
adb shell am instrument -w -e compare control -e class com.mydeepdesign.phub.GameBenchmarkTest#companion "$runner"
adb shell am instrument -w -e compare 2B -e class com.mydeepdesign.phub.GameBenchmarkTest#choices "$runner"
adb shell am instrument -w -e compare 2B -e class com.mydeepdesign.phub.LocalBenchmarkTest "$runner"
```

paired 包含预热、旧版完整提示、规则提取后配短系统提示的 opt_ 用例，以及侦探对照。control 用相同题名和原系统提示，只替换为规则提取的状态，另用 brief_ 试验不加系统提示的短句。请分别保存两次 logcat 以区分同名用例。2B 两个独立测试分别覆盖六个封闭选项和六轮聊天、图片。游戏状态由 Bun 提前生成，计时不含游戏渲染、状态提取和真实网络耗时。

### 0.8B 第三方权重对照

仅在 voiceSandbox 的测试目录放入已校验的 GGUF。复用原有 Q4_K_M.gguf，另放入下列两份测试文件。其中 MR-Q4_K_M 仅供仪器测试。所有权重均不进入安装包。

|测试目录文件名|仓库及固定版本|SHA-256|
|---|---|---|
|Huihui-Q4_K_M.gguf|[Huihui 量化版](https://huggingface.co/mradermacher/Huihui-Qwen3.5-0.8B-abliterated-GGUF/tree/a8afb4737641a05ee0d02b0cef43ac3b6404db28)|411e0f945a5d57c63f33bcb5bfa4d5c2711d1ce28cb7635201ac0c311a7dfdf0|
|MR-Q4_K_M.gguf|[同一制作者的原版](https://huggingface.co/mradermacher/Qwen3.5-0.8B-GGUF/tree/78fc4c891ff7dee2e8286c3f4cdc8a26f7544a07)|2c49cd8cb9c15a451dd6087b8ae9676f1fc2556501bb0717cc1ba3fcae413c27|

执行前用 adb shell run-as com.mydeepdesign.phub.community.voicetest sha256sum 核对 no_backup/llm 下的文件。另一个终端用 `adb logcat -T 1 -s GameBench:I HostVoice:D > bench.log` 连续保存这次测试的日志，避免夹带旧数据。

```sh
runner=com.mydeepdesign.phub.community.voicetest.test/androidx.test.runner.AndroidJUnitRunner
for mode in hui matched; do
  for method in choices companion; do
    adb shell am instrument -w -e compare "$mode" -e class "com.mydeepdesign.phub.GameBenchmarkTest#$method" "$runner"
  done
done
python3 tools/score-game-bench.py bench.log --output results.csv
```

每组先预热。二选一包含七对相反局面，原顺序和交换顺序各问一次。评分包括原文匹配、忽略句末标点、两种顺序都命中和翻转选项后回答变化次数。自由回答通过 CSV 人工核对，不计入选择题准确率。

Android 动态角色的构建、模型配置和测试见 [Avatar MiniService](avatar/README.md)。

### 陪玩词典

在「我的 → 对话模型 → 陪玩词典」启用，默认关闭，按本机账号保存。开启后本地模型、云端模型和自定义 API 的文字聊天都可参考命中的例句，继续使用原模型和流式输出。原生游戏陪玩沿用已有的本地或云端路由，允许直接回复和不合格回复兜底。图片、工具执行、代玩决策不使用词典。在线聊天会将命中的例句随场景发给对应服务，整份词库保存在本机。

支持 UTF-8 CSV 或 TSV，单行一条，文件不超过 2 MiB、最多 10000 条记录。可用两列「关键词,回复」或三列「场景,候选回复,场景检索词」，后一种兼容既有导出表。关键词之间用空格、竖线或顿号分隔，每个关键词 2～40 字符，每行最多 32 个，回复 1～80 字符，英文逗号可通过 CSV 双引号转义。命中多个自定义关键词时优先用最长的词。成功导入替换上一次的自定义词库，移除或关闭都保留内置词库。

```csv
关键词,回复
连败 连跪,先歇会儿吧，我陪你。
反杀,这一下回头我可看清了！
```

Android 主工程将 `app/src/main/assets/companion.lex` 打进 assets。

每行以竖线分隔场景名、空格分隔的提示词、10 个主句和 5 个尾句。每个主句可独立使用或搭配同场景的一个尾句。50 个场景合计 3000 个不同的句子组合。增加场景时检查主句与每个尾句能否搭配，运行 CompanionLexiconTest 检查实际数量、唯一性和长度。

只检索当前事件。结构化游戏事件仅接受玩家操作的事件名，按公开事件的“事件”或“本次事件”字段取标题。对普通文本先识别安静、边界和排除情况，其余要求含完整触发短语，再按场景提示词的字符二元组 BM25 排序。第一名分数不足第二名的 1.2 倍时不选词条。部分明确场景直接选句，其余命中时为陪玩模型提供两句示例。超长、多句或客服式输出可由词典替换。未命中保持原有生成。按当前页面与角色维护最近 30 条已显示文本，优先选未出现的主句。

### PHub 陪玩版
可从 [Hugging Face 公开仓库](https://huggingface.co/BingXingXu/PHub-Qwen3.5-0.8B-Companion-GGUF) 分别下载 Qwen3.5-0.8B 陪玩版 V2 和 V4（Q4_K_M，仅文本）。APK 不含模型权重。每版使用独立文件名和固定仓库修订，下载后校验大小和 SHA-256，保持已有 V2 选择。Lynx、WebView 和 Godot 在启动时读取当前账号的对话模型。选择 PHub 云端或自定义 API 无需安装 GGUF。Godot 的模型请求由主进程执行，游戏不接收密钥。切换到在线服务后，首次使用需在游戏里确认开启陪伴。自由回复关闭思考，温度 0.4、top-k 20、top-p 0.9，不加重复惩罚。决策仍使用确定性解码。

## 统一宿主社区调试包

使用 Flutter 3.50.4 和 JDK 17。在 `host-app/flutter` 执行 `flutter pub get` 后进入 `android`。Flutter Gradle 插件会编译同一工程的 `lib/main.dart`，调试与发布共用入口。离线构建可设置 PHUB_FLUTTER_PLUGIN_REPO 指向同一 SDK 构建的 Gradle 插件缓存。

```sh
bash ../../native/rig-runtime/android.sh
bash build-godot-arm64.sh
# 运行四类样例时需要父仓库的 miniapps 及已安装依赖的 workbench
bun tools/prepare_flutter_samples.ts
./gradlew --max-workers=2 -PminiGameSandbox -Pabi=arm64-v8a -Ptarget-platform=android-arm64 \
  -PphubRigRoot="$PWD/../../native/rig-runtime/out/jniLibs" -PphubAlignedGodot -PphaserNative \
  -PphubGodotAssets="$PHUB_GODOT_ASSETS" :app:assembleCommunityDebug \
  :app:assembleCommunityDebugAndroidTest :app:testCommunityDebugUnitTest
python3 tools/verify_apk.py --community \
  --flutter-kernel app/build/intermediates/flutter/communityDebug/flutter_assets/kernel_blob.bin \
  app/build/outputs/apk/community/debug/app-community-arm64-v8a-debug.apk
```

先按 [Phaser 说明](../../native/phaser-runtime/README.md) 准备受信任的游戏资源，按 [Rig 说明](../../native/rig-runtime/README.md) 准备 Rust 和 NDK。PHUB_GODOT_ASSETS 指向包含 godot/orbit-tap.pck 的验收资源根目录。只测基础宿主时可省略游戏相关选项。phubAlignedGodot 让调试包使用与发布构建相同的 16 KiB 对齐库，缺库时终止构建。

桌面图标进入 Flutter。仅调试版允许显式 ADB 预览。运行时测试使用无首页逻辑的 RuntimeFixtureActivity。请在独立访客包执行测试，禁止卸载清数据或覆盖正式包。

### Flutter 角色聊天真机回归

在上述调试构建中同时加上 `-PminiGameSandbox -PrigChatSandbox`，安装宿主与配套测试包。在独立访客包中安装并选用已校验的 Qwen 0.8B，模型路径为 `no_backup/llm/Q4_K_M.gguf`。使用中文界面并保持前台空闲。第一项会发送两轮消息，检查角色 Skill、时钟工具、设备时间、可见回复和 Rust SQLite 新增历史，并验证旧记录未被修改。第二项检查本地推理输入、图片隔离和旧存储写入边界。

```sh
runner=com.mydeepdesign.phub.community.rigchat.minigametest.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" shell am instrument -w -r -e shell rig -e pages yes -e class com.mydeepdesign.phub.FlutterRuntimeTest#directRigChat "$runner"
adb -s "$SERIAL" shell am instrument -w -r -e class com.mydeepdesign.phub.RigChatProviderTest "$runner"
```

### 游戏 Rig 真机回归

沿用上述隔离包和访客模型。第一条使用真实 GGUF 验证 Lynx 路由、Godot 消息两端、双席位、取消恢复与非法动作。签名服务和在线模型使用测试回执，不发起付费请求。Godot 两个消息端点在同一个测试进程中。后两条单独验证真实引擎的独立进程、Flutter 销毁重建、返回游戏和关闭，需要将指定的受信样例加入调试包。用 `-e lynxTitle` 指定清单中的显示名。

```sh
adb -s "$SERIAL" shell am instrument -w -r -e class com.mydeepdesign.phub.RigGameDeviceTest,com.mydeepdesign.phub.CompanionModelDeviceTest "$runner"
adb -s "$SERIAL" shell am instrument -w -r -e runtime godot -e holdMs 0 -e class com.mydeepdesign.phub.FlutterRuntimeTest#sessionOutlivesFlutter "$runner"
adb -s "$SERIAL" shell am instrument -w -r -e runtime lynx -e lynxTitle 静音七秒 -e holdMs 0 -e class com.mydeepdesign.phub.FlutterRuntimeTest#sessionOutlivesFlutter "$runner"
```

### Android GDExtension 双向验收

游戏须使用当前 SDK 重新导出 PCK。公开状态、Agent 上下文、回执和 v3 任务统一走 Rust 的 PhubRig 扩展。Android 的 PhubGame 单例只提供窗口信息、角色避让区域和图像工作室等平台能力。旧包通过单例发布事件或请求任务的接口已移除。

在本目录运行下列命令，使用 Godot 4.4.1 官方编辑器。将 `PHUB_GODOT_ASSETS` 指向本次独立调试资源目录，可同时包含已审核的游戏。测试包只用于这个沙盒，不能放入发行目录。

```sh
mkdir -p "$PHUB_GODOT_ASSETS/godot"
"$GODOT" --headless --script "$PWD/../native/tests/rig-game/pack.gd" -- "$PHUB_GODOT_ASSETS/godot/rig-test.pck"
```

在上述隔离构建中添加 `-PphubAlignedGodot -PphubGodotAssets="$PHUB_GODOT_ASSETS"`。使用访客及已选的本地模型，在没有其他游戏任务时运行下列测试。测试检查引擎所在进程、Rust 扩展的版本和消息、角色授权、暂停帧及游戏真正消费的动作。调试标记只包含固定事件名，游戏退出时删除。不传 `-e rigPlay 1` 时仍检查扩展加载、公开状态、上下文和未授权任务的拒绝回执。

```sh
adb -s "$SERIAL" shell am instrument -w -r -e class com.mydeepdesign.phub.GodotTaskDeviceTest#pluginOnlyExportsPlatformControls "$runner"
adb -s "$SERIAL" shell am instrument -w -r -e rigPlay 1 -e class com.mydeepdesign.phub.GodotTaskDeviceTest#rigExtensionLoads "$runner"
```

在 rigchat 隔离包里，动作验收从 Flutter 的「应用」页打开 Rig test，收到游戏回执后检查是否回到应用列表。关闭主页面的生命周期测试作为补充运行。角色设置从「我的 → 陪玩词典」进入。开启总开关只允许游戏请求陪玩，不替代游戏内确认。关闭后再打开不能恢复旧授权。测试会关闭再恢复访客开关，使用空闲的测试账号和设备。

```sh
adb -s "$SERIAL" shell am instrument -w -r -e companionSettings yes -e class com.mydeepdesign.phub.FlutterRuntimeTest#companionPermissionsFromProfile "$runner"
adb -s "$SERIAL" shell am instrument -w -r -e roles yes -e class com.mydeepdesign.phub.FlutterRuntimeTest#guestRoleEditors "$runner"
```

真实 PHub 云端验证使用同一个测试包，构建时只需客户端公开配置。先确认独立包未登录、无最近账号且没有游戏任务。此测试会实际调用模型，可能消耗额度。仅显式指定 `-e liveRig 1` 时运行，默认使用服务端推荐列表第一项，可用 `-e liveModel` 指定列表内的模型。选定后不会自动切换到本地。

```sh
adb -s "$SERIAL" shell am instrument -w -r -e liveRig 1 -e class com.mydeepdesign.phub.GodotTaskDeviceTest#liveRigCloudMove "$runner"
```

测试进程只在等待登录时创建私有 FIFO。另一个终端在 90 秒内用 `run-as` 向该管道的标准输入写入两行，依次为邮箱和密码。使用不回显的输入或本机凭据管理器，不要把密码放进命令行、测试参数、文件或构建机。登录后检查模型列表和披露界面，要求实际动作回执。结束时退出本次会话并恢复原有引擎与模型选择。

### Pad 功能回归

在已安装上述宿主、配套 androidTest APK、内置四类样例且没有活跃任务的隔离测试设备上执行。使用空访客环境以及已验证的 Qwen 0.8B Q4_K_M 文件。仅测试包识别 cache/rig-qw08.gguf。测试会在该访客下增加本地对话并切换任务。日志目录须是新目录。已有验收日志可离线重放。

```sh
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" "$LOG_DIR"
python3 tools/test_flutter_host.py --replay "$LOG_DIR"
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" --pages "$LOG_DIR-pages"
python3 tools/test_flutter_host.py --replay --pages "$LOG_DIR-pages"
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" --services "$LOG_DIR-services"
python3 tools/test_flutter_host.py --replay --services "$LOG_DIR-services"
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" --entry "$LOG_DIR-entry"
python3 tools/test_flutter_host.py --replay --entry "$LOG_DIR-entry"
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" --seats "$LOG_DIR-seats"
python3 tools/test_flutter_host.py --replay --seats "$LOG_DIR-seats"
```

单条朗读单独运行以便控制设备出声。请保留系统音量，使用没有其他仪器测试的隔离 Pad。测试在独立会话中回放一条临时练习回复，停止后再次播放，核对设置与历史未变，再验证 Rig 问答、重建与默认会话隔离。不会开麦。

```sh
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" --voice-replay "$LOG_DIR-voice"
python3 tools/test_flutter_host.py --replay --voice-replay "$LOG_DIR-voice"
```

逐页测试在专用访客环境核对 10 个设置入口、返回、默认会话和独立会话。临时预置一条独立记录，使用真实本地 Rig 回复，重建引擎核对记录后仅清理该测试会话。测试还会并把四个 Flutter 页面截图写到隔离包私有目录。截图只来自 Flutter 渲染表面，仍可能包含该测试访客的聊天历史。离线重放验证日志中的截图标记，视觉核对另行进行。

```sh
for page in chat apps devices profile; do
  adb -s "$ANDROID_SERIAL" exec-out run-as com.mydeepdesign.phub.community.minigametest cat "files/flutter-pages/$page.png" > "$LOG_DIR-pages/$page.png"
done
```

对局测试使用本地模型、独立 SQLite 数据和临时授权。四席密封投票用前八轮记录建立起点，从两席已选择的状态恢复其余两席。另测重复提交、迟到结果、终止与双角色推理。该测试没有访问正式角色目录或账号。

从首轮开始的完整对局需在父仓中检出同版 `miniapps/silent-seven`。在本目录执行 `bun tools/rig-session/build.ts`，再把生成的 `app/src/androidTest/assets/rig-session/radio.js` 一并交给构建机并重建测试 APK。该文件只供测试使用，未加入宿主。安装后执行以下命令，回放机器也需有 Bun 和同版游戏源码。

```sh
python3 tools/test_flutter_host.py --serial "$ANDROID_SERIAL" --full-game "$LOG_DIR-game"
python3 tools/test_flutter_host.py --replay --full-game "$LOG_DIR-game"
```

完整对局复用《静音七秒》规则，在 Android 隔离 QuickJS 服务中进行裁决。仪器日志记录阶段耗时、每轮提交的序号与选项 ID。Bun 回放检查每轮参与者、动作、台词、存档恢复与最终投票。当前使用临时授权和本地模型，不涉及正式角色目录、真人操作或云端推理。需保持设备解锁、测试应用在前台。离开应用可能使系统挂起推理。

本地对局先把每个动作和台词配对后编号。候选数由原生代码计算，经 SlotInference 到主进程，在 llama.cpp 采样前限制允许输出的十进制整数。宿主仍须验证模型输出与当前席位和轮次。普通聊天的候选数为零，沿用原采样器。修改此逻辑后重新运行 `bash build-llama.sh` 再构建 APK。可在有对应版本 llama.cpp 动态库的 Mac 上独立复核编号边界。

```sh
clang++ -std=c++17 -I"$LLAMA_SRC/include" -I"$LLAMA_SRC/ggml/include" \
  tools/rig-session/choice_test.cpp -L"$LLAMA_LIB" -Wl,-rpath,"$LLAMA_LIB" \
  -lllama -o /tmp/phub-choice-test
/tmp/phub-choice-test "$PHUB_RIG_GGUF"
```

入口测试要求从未登录的社区隔离包，检查系统启动、调试参数拒绝、私有回退页和本地授权恢复。授权测试使用临时身份和内置服务，在重建安装器后检查跨账号访问与卸载撤销。没有公开 VIEW 路由。

服务测试使用独立身份和内置的计分服务。第一组执行 23 项，含工作线程空闲时的计时和消息唤醒，另有安装完成和安装中断两种情况，各自分两次进程启动准备与验证。重启阶段只针对隔离测试包，不能合并进一次 instrumentation。

回放旧版缺少 split.log 的结果时额外传入 --legacy。脚本检查本地双轨播放和撤权、原生视频和 Godot、聊天恢复、Rig、四类任务和三卡切换。它会拒绝跳过的测试、丢失的任务、进程变化和意外存活的 Flutter 引擎。持续帧率另用 [profile_android.py](../../native/phaser-runtime/tools/profile_android.py) 采集系统上屏时间。

### 外部审核表及测试资源

默认从父仓库的 `workbench/shared` 读取发行输入。独立检出可通过 `-PphubDistributionDir=/path/to/shared` 指向经审核的目录。普通社区构建允许缺少该目录，缺少历史规则时拒绝无作用域的旧票据。兼容文件仅取 `legacy-storage/legacy-storage.json`。启用 `-PphaserReviewedRelease` 时必须提供 `canvas-review-key.txt`。只向官方 release 写入审核公钥。检查器会核对发行公钥并拒绝包含静态游戏名单的 APK。

每个 Phaser 项目可使用单个 SHA-256 字符串，或由互不重复的摘要组成的非空数组。兼容升级时先发布支持数组的读取端，再并列审核旧版和新版，回退窗口结束后移除旧摘要。审核按项目隔离，禁止直接信任构建输出。

`prepare_flutter_samples.ts` 从工作区 `tools/distribution/preview-catalog.json` 中选取有 `androidId` 的记录，按运行时和 UUID 分目录，资源仅供指定的社区调试沙盒使用。旧版按运行时分目录的索引仍可读取。正式版本不运行样例构建步骤。
