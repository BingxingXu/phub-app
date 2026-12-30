# Windows 原生网络和媒体组件

在 GitHub Actions 的 Host packages 手动运行时，可选 `windows_only` 单独检查 Windows 桌面宿主、离线媒体构建和九项测试。该模式不运行 Android 签名。推送版本标签时构建 Android、macOS 和 Windows。

### 可选的窗口实播验证

在有桌面和音频输出的 Windows 测试会话中，在现有独立构建目录运行
`cmake --build <build> --config Release --target media_window_test`。
从 windows 目录运行 `<build>\Release\media_window_test.exe tests\fixtures\media_clock.mp4`。
单配置生成器的程序直接位于构建目录。样本会播放短测试音，可使用独立的虚拟音频输出。
该用例通过 Player 的 Range 读取接口加载本地样本，要求原生渲染器报告首帧、播放时间前进并自然结束。
窗口用例独立于九项无界面测试。Wine 和虚拟音频输出可检查消息和时钟，不能验证实体声卡或原生 Windows 显卡驱动。

默认构建通过 PHubLocal 链接原生媒体库。安装包的 networkHosts 经过用户同意后可发送匿名 GET 和 POST，支持受控请求头与原始文本响应。登录组、投影与资源引用沿用独立策略。普通包无需提供 resources/windows.json。

### 旧版预装媒体模板

[Windows Lynx 窗口](../lynx/README.md) 默认没有网络权限。集成工程同时开启 PHUB_WINDOWS_LYNX、PHUB_BUILD_WINDOWS_MEDIA 和 PHUB_WINDOWS_MEDIA_PREVIEW 后，可选配独立的 PHubMedia.exe。构建时核对模板和清单摘要，宿主启动时核对程序和依赖。原生媒体组件可以在 Mac 交叉编译，尚需 Windows 真机验收。

使用 `PHUB_MEDIA_PACKAGES_DIR/<id>/` 提供各应用的 `dist/main.lynx.bundle`、`src/app.json` 和 `resources/windows.json`。三者分别核对审核摘要，网络策略中的 app 必须与目录 ID 一致。仅有一个媒体应用时可通过 `PHUB_MEDIA_PACKAGE_DIR` 指定单包路径。由旧工程切换多包时清空该缓存变量。

Flutter 确认后，宿主按审核 ID 启动独立进程，通过继承管道传入账号和一次性授权标识。每个进程只使用所选包的清单和策略。存储按账号与应用分区，登录会话不落盘。撤权时结束对应窗口的进程树。下载列表汇总当前账号各窗口的任务，优先展示最近由宿主打开或聚焦的可用候选。操作句柄必须唯一，窗口退出后不能继续操作旧任务。离线文件仍归账号所有。

在 windows 目录运行 `python3 -B tests/media_packages_test.py` 验证双包绑定与摘要拒绝。独立 CMake 测试中的 `media_routes` 覆盖跨窗口操作。以上均不启动 Windows 原生窗口。

## 接入其他应用的约束

1. 每个原生窗口创建一个 [Registry](registration.h)。在 Windows 原生端验证应用包和用户授权，将已核准的账号、应用、预览身份、授权代次、精确来源和授权域组写入 `Approved`。不要从页面、Flutter 或 URL 参数创建权限。由宿主提供完整、经过校验的 ASCII 公共后缀表，含私有后缀。调用 `PublicSuffixList` 得到查询函数，未知后缀会被拒绝。传给 `Register` 的 `app.json` 只能来自经过验证的包。它与授权列表再次求交，仅声明媒体通配符不会获得授权，还需宿主明确批准该后缀。
2. 仅在真机验收后启用 `validated`。将 `Registry::method` 绑定到 MiniAppHost，如已有同源网络能力，应只将 `ng:` 句柄的请求和清除路由到这里。请求在工作队列运行。回调按原窗口、账号授权代次和页面生命周期投递，取消命令要能并行执行。不得记录调用参数和返回体。登录响应只支持 `responseType=status` 的数字状态。组内 JSON 只能通过构建时固定摘要的 `resources/windows.json` 做白名单投影。`responseFields` 只能缩小范围。`resourceField` 指定的签名链接替换成来源和一次性 `resourceRef`，仅原窗口可在 60 秒内匿名读取，清除会话即失效。
3. 启动工作线程前初始化 COM 和 Media Foundation。将 `Registry::video` 工厂挂到原生视频元素，提交完整的 `src` 和互斥的 `media-sources` 或 `media-tracks` 后再创建播放器。UI 线程维护每个元素各自的 Player 并调用播放、暂停、跳转、全屏和尺寸接口。收到 `loaded` 后可以开始播放。收到 EVR 的有效帧图像后才发出 `firstframe`，图像随即释放。同一挂载元素用相同 playback-id 切换清晰度时尝试恢复播放进度和暂停状态。点击画面或空格切换播放，M 切换静音，方向键跳转，F 切换全屏，Esc 退出全屏。销毁组件时先释放 Player，再关闭窗口和 Media Foundation。
4. 将 `current` 绑定到可跨窗口读取的真实账号和授权代次。关闭单个窗口时调用 `Close`。退出、切号或撤权应提前作废旧代次、关闭关联播放器并调用 `Revoke`，待删除完成后报告结果。仅显式同意持久化的域组保存带有效期的 Cookie。DPAPI 保护的本地数据按账号、应用、预览身份、域组、来源和代次隔离。清除会话后，其他窗口持有的旧代次无法写回。

网络仅接受 HTTPS 默认端口和已批准来源。WinHTTP 关闭自动 Cookie、自动身份验证、自动跳转和代理。每一跳解析 IPv4 并检查地址，使用 [WinHTTP 的解析主机选项](https://learn.microsoft.com/en-us/windows/win32/winhttp/option-flags#winhttp_option_resolution_hostname) 固定解析结果。不支持该选项或只有 IPv6 时拒绝请求。组内请求只支持 GET 和 POST。跨来源媒体需绑定独立来源，播放器禁止跨域跳转。媒体授权与登录授权分开。仅给显式许可的媒体来源和指定会话添加 Cookie。原生 MP4 通过自定义可寻址 IStream 读取 Range，要求服务器返回匹配的 206 和长度。备用源应为同一文件的镜像。渐进式分轨只接受显式 videoSrc 和 audioSrc，两路独立校验，禁止将音频当作视频备用源。异步解析后分别检查单一视频流和单一音频流，通过 MFCreateAggregateSource 共用一个 MFPlay 播放器。HLS 直播和点播通过同源授权读取和共享分片索引接入 IStream。后台线程准备清单、AES-128 密钥和首片，按音频组绑定独立音轨。当前直播窗口结束后在窗口线程上衔接下一批分片。支持范围见 [HostVideo SDK](../../../../../sdk/miniapp/README.md#播放中切换清晰度)。不解析 DASH 清单。

通用 `requestWithOptions` 与 Android 共用同一组 24 种允许的头名，按 ASCII 小写去重。每项值最多 4096 个可打印 ASCII 字符，头名和值合计最多 16384 字节。`Referer` 必须符合已授权的 HTTPS 来源且无查询串。跨源重定向清空调用方请求头，再按目标重新核验会话。媒体取流只接受 `Referer` 和 `User-Agent`，每项最多 1024 字节。

## 已授权的单源 CENC 播放

`PHUB_MEDIA_CLEARKEY` 默认开启。MSVC 构建需要 MSYS2、make、tar、xz、curl 和 diffutils，PHUB_MSYS_ROOT 默认为 C:\\msys64。首次构建自动准备固定摘要的 FFmpeg 8.1.1。也可以将 `PHUB_FFMPEG_ROOT` 指向本机已审核的 FFmpeg 8 或更新版开发包。Windows 应使用 x64 静态库，附加链接依赖可通过 `PHUB_FFMPEG_LIBS` 指定。仅已授权窗口返回 `capabilities.clearKey=1`。播放自有授权内容需同时传入 `src` 和各 32 位十六进制的 `cenc-kid`、`cenc-key`。可指定 `playback-id`，禁止提供备用源、分离轨道或画质菜单。

后台线程通过原有授权 Range 读取不超过 64 MiB 的单个 MP4，在内存中用共享适配器准备完毕后交给 Media Foundation。此播放器不生成下载、分析或外部控制句柄。停止、换源、撤权和窗口分离都会使旧游标失效。授权失败不会重试为普通来源。

独立测试可将 `PHUB_MEDIA_CLEARKEY_FIXTURES` 指向由 `../../plugins/phub_media/native/tests/fixture.sh` 生成的本地测试目录，随 CTest 验证受控短读、随机读取、停止、撤权和明文拒绝。`tests/media_packages_test.py` 可用环境变量 `PHUB_TEST_FFMPEG_ROOT` 编译启用授权播放的窗口代码。以上不验证 Windows 运行时解码和声音。

## HostVideo 清晰度

已授权的原生播放器通过 `getVideoSupport` 返回 `qualityVersion: 1`。同一 `playback-id` 下，首帧显示后，含多个选项的 `quality-menu` 会在画面右下角显示当前清晰度。点击按钮、右击画面或按 Q 可选择清晰度。关闭控件后仍可用 SDK 读取和选择画质。HLS 的档位和音频组由原生宿主从主清单读取，无需业务侧提供换源回调。

选择显式声明的 MP4 档位时宿主通过 `qualityrequest` 发送档位编号和一次性令牌。SDK 通过 `quality` 方法返回该档的地址或错误。地址解析与新播放器准备各限 15 秒。宿主重新验证来源和会话，保留进度、播放或暂停状态、静音及全屏状态，收到目标画面的有效帧后才发送 `qualitychange`。切换失败时发送 `qualityerror`，经重新授权后恢复原来源。停止、卸载和更换内容都会使未完成的请求失效。

## 接管当前在线播放器

`profile.videos/read` 只向当前账号返回最近激活的媒体窗口中已加载元素的 `authorizedSourceId`。它由原生随机数和窗口代次组成，独立于下载候选和小程序的 `playback-id`。使用此句柄调用 `open` 时保留原进度和播放状态，并拒绝同时传入下载 ID、角色或模型地址。在线会话禁止 `watch`。`close` 仅解除控制绑定，小程序继续播放。

原生宿主在窗口专属的匿名映射中交换定长命令和至多 8 KiB 的状态响应。窗口消息只唤醒创建 MFPlay 的 UI 线程，响应最多含 32 条事件。请求超时后不再执行排队中的操作。每次命令都检查窗口、账号、视频源和会话，双流还要核对音频授权。切换窗口、更换源、清晰度重建、撤权或元素销毁时，旧句柄不能重用。真正的地址、请求头和 Cookie 只在 Lynx 进程内使用。

## 当前视频下载

确认下载并同意采集分段资料后，宿主按 `page.metaInfo` 的 `video.episode` 和 `trackSegments` 分页调用 `page.prepTracks`，只保存公开文本和时间，限制为 4 MiB，换片或撤权即停止。离线备课只使用当前时间段的条目。

播放器加载完成后通过窗口专属的匿名共享内存发布随机编号。Flutter 的视频页确认编号后，由原窗口发起独立的 Range 读取，同一页面最多 8 项，暂停和继续仅在原窗口有效。分轨先写音轨再发布视频，离线播放和声音分析使用同一配套音轨。下载中间文件在句柄关闭时删除。校验分段范围、总长度和 MP4 文件头后，按账号保存到 LocalAppData 下的 PHub/Videos-v1。离线播放器由宿主管理，切换账号时关闭。画面亮度由 Media Foundation 在后台解码，按十秒间隔确定采样数，使用与 Android 内置脚本相同的 RGB 权重和暗场阈值。文件中断清理、编解码器、播放器窗口与曲线均需设备验证。

## 下载与分析

下载完成后由用户单独勾选分析项。原生宿主通过 [phub_media v2](../../../../../docs/phub-media-wire.md) 接受下载编号，保留 Media Foundation 解码器和原生窗口。窗口的「AI 陪看」菜单支持选角、换角和停止，切换时重新核对账号、角色和模型并清理历史。暂停、失焦和跳转会取消未完成的回复。

[备课依赖和数据范围](../../../native/voice/README.md)由宿主配置。Media Foundation 按窗口把单声道 PCM 写入私有临时目录，按用户选定的识别服务读取对白，再生成画面描述和段落摘要。字幕和解说按账号和视频编号使用 DPAPI 保护。普通播放不调用模型。单独确认开启 AI 陪看后，Rig 只接收近期已可见的证据。仅有曲线或事件时也能开启。识别和陪看期间需保持对应窗口在前台。

`PHUB_BUILD_WINDOWS_MEDIA` 启用本地媒体库和 Rig 备课。`PHUB_SHERPA_ROOT` 提供本地声音分析所需的推理运行库。启用第三方分析时，按 [视频扩展运行时](../../../../native/service-runtime/video/README.md) 构建包含 QuickJS 的 Rust 库，把 `PHUB_VIDEO_HOOKS_LIB` 指向对应的 Windows x64 MSVC 静态库。旧脚本沿用摘要别名，新结果按稳定生产者 ID 和实际脚本摘要区分。v2 需要按时间窗逐个调用，恢复任务时从头执行有状态的 v2 扩展，避免跳过上下文。

## 检查

在 `windows` 目录执行。使用 nlohmann/json 3.11 或更高版本。指定 `ZIG` 后交叉编译并链接 Windows x64 测试 EXE。同时设置 `FLUTTER_ROOT` 和 `LLAMA_SRC` 会编译启用和禁用第三方扩展的两种 Windows 宿主业务对象。

```sh
export PHUB_DISTRIBUTION_DIR="$(cd ../../../../tools/distribution && pwd)"
export JSON_INCLUDE=/path/to/include ZIG=/path/to/zig
export FLUTTER_ROOT=/path/to/flutter LLAMA_SRC=/path/to/llama.cpp
bash helpers/media/check.sh
```

生成 `guest.wasm` 后，还可以链接开发机原生的 Rust 静态库，运行 C++ 到真实 QuickJS 的窗口权限测试。

```sh
cargo build --release --locked --manifest-path ../../native/service-runtime/video/Cargo.toml \
  --target-dir "$PWD/.cache/media/rust"
cargo build --release --locked --manifest-path ../../native/rig-runtime/Cargo.toml \
  --target-dir "$PWD/.cache/media/rig"
PHUB_TEST_RIG_LIB="$PWD/.cache/media/rig/release/libphub_rig_runtime.a" \
PHUB_MEDIA_BENCHMARK=1 PHUB_TEST_VIDEO_HOOKS_LIB="$PWD/.cache/media/rust/release/libphub_video_hooks.a" \
  bash helpers/media/check.sh
```

`media_watch.cpp` 检查播放时钟早于拖动通知回退时，旧回复和历史能否立即清空。指定 `PHUB_TEST_RIG_LIB` 时使用真实 Rig 和本地模型回调，检查最终模型消息、静默、换角后的延迟回复和角色撤权。该测试不访问网络，也不测量 WinHTTP 取消耗时。

`media_timeline.cpp` 检查事件代次、时间可见性、轨道来源、旧曲线标签、保存和删除结果、脚本授权与窗口大小。交叉编译无法验证实际的 Windows 窗口、MFPlay 音画同步或模型响应。

`PHUB_MEDIA_BENCHMARK=1` 在开发机运行 `tests/media_benchmark.cpp`。它使用 24 小时合成轨道和实际陪看时钟，统计 2,880 次取证耗时、取证数据大小及一分钟进度轮询的 JSON 大小。若设置了含 Flutter 引擎源代码的 `FLUTTER_ROOT`，还会用宿主的 `StandardMethodCodec` 统计 240 条成功响应编码后的总字节数。取消和换角测试人为延迟回复，核对作用域失效和历史隔离。取消耗时只计算本地状态清理，不包含网络请求结束的等待。脚本测试经过实际 Rust、Wasm 和 QuickJS 运行时，包括 96×96 缩略图、长文本裁剪及越界输入。耗时单位为微秒。进程峰值内存包含合成数据、解析和脚本运行时。记录的数据不包含视频解码、模型响应、Flutter 请求和跨通道传输开销。

`media_authorized.cpp` 用可控制的播放器替身检查绑定、跨账号拒绝、播放命令、代次、换源和撤权。设置 `FLUTTER_ROOT` 后可额外覆盖宿主参数检查和真实响应编码。使用本地 Lynx 头文件可交叉编译完整的媒体窗口和运行器，测试使用临时生成的双应用清单。

```sh
LYNX_INCLUDE="$PWD/../.sdk/include" ZIG_LOCAL_CACHE_DIR="$PWD/.cache/local" \
  ZIG_GLOBAL_CACHE_DIR="$PWD/.cache/global" python3 -B tests/media_packages_test.py
```

可在执行前同时设置 `PHUB_DISTRIBUTION_DIR` 和 `PHUB_TEST_MEDIA_PACKAGES`，分别指向本地审核清单目录和配套包根目录的绝对路径。测试会额外检查真实包，使用 Zig 编译预览程序的源文件和 Windows 资源，逐个核对嵌入的包。设置 `FLUTTER_ROOT` 后还会编译 Flutter 窗口代码。若已有独立的 Zig 资源编译器，可以用 `PHUB_TEST_RESINATOR` 指定它的路径。此检查不链接 Windows 运行库。

在已安装 nlohmann_json 3.11+ CMake 包或设置 `JSON_INCLUDE` 的 Windows x64 开发环境中执行以下命令。

```powershell
cmake -S helpers/media -B .cache/native -A x64
cmake --build .cache/native --config Release
ctest --test-dir .cache/native -C Release --output-on-failure
```

`contract_test.cpp` 使用[共享协议向量](../../../../../shared/fixtures/host/network-media.json)和内存传输、凭据替身，检查公共后缀、Cookie、状态脱敏、清除、跨账号、取消、晚到响应、Range 和主备切换。`native_smoke.cpp` 在 Windows 运行时检查共享内存命令、窗口消息重放、模块注册、默认关闭和 DPAPI 合成值读写清除。两项测试均不代表 Windows 官方 Lynx SDK、真实网络、播放首帧、声音、全屏、双窗口或登录已验收。

`media_native_decode` 使用备课的 `PrepTrack` 读取本地 [media_clock.mp4](../../tests/fixtures/media_clock.mp4)。它核对首帧、前后跳转后的时间和亮度、16 kHz 单声道 PCM 的解码样本数与音量、开始前和帧回调中的取消。系统缺少 Media Foundation 或 H.264/AAC 解码器时测试失败。RGB32 格式不受支持时，备课可从 NV12 缓冲区按点取样。测试同时覆盖行填充、短缓冲区以及有限和全范围色彩值。该测试不打开播放窗口、音频设备或模型。

在 Windows 下可以单独执行 `.cache\native\Release\media_native_decode.exe tests\fixtures\media_clock.mp4`。设置 `ZIG` 后，`check.sh` 还会交叉链接 `.cache/media/media_native_decode.exe`。在已配好 Wine、GStreamer 和解码器的环境运行 `wine .cache/media/media_native_decode.exe tests/fixtures/media_clock.mp4` 可验证兼容层中的解码。只有退出码为 0 且输出 `Windows native decode PASS` 才算完成。

样本由 FFmpeg 8.1.1 的本地测试源生成，使用 H.264 Constrained Baseline 和 AAC-LC。前后各 4 秒为黑画面和 440 Hz 测试音，中间 4 秒为白画面和静音。备课读音频时提前最多 250 毫秒开始解码，按原时间窗裁剪，以免跳转后丢失 AAC 首帧。测试要求五个一秒窗口分别有 16,000 个实际解码的采样点，静音窗口也要满足。已安装 FFmpeg、ffprobe 和 libx264 时，可用 `python -B tests/media_fixture.py --verify` 独立校验现有样本，去掉 `--verify` 将重新生成并校验。Windows CTest 直接读取仓库样本，无需 FFmpeg。

独立 CTest 和 `check.sh` 的 `network_media_contract` 始终先执行合成策略用例，所有请求均由内存替身响应。未提供受审输入时，独立 CI 无需同级小程序仓库，不验证在线模板。设置 `PHUB_DISTRIBUTION_DIR` 或传入非空的 `-DPHUB_MEDIA_PACKAGES_DIR:PATH=<包根目录>` 后，测试还会逐一校验受审媒体应用的 ID、`resources/windows.json` 摘要和策略结构。路由行为由独立的合成样例覆盖。任一输入缺失或不匹配都会使配置失败。只传分发目录时沿用同级 `miniapps`，也可以通过同名环境变量指定包根目录。此处只检查策略，整包检查另验清单和模板。

## Windows x64 媒体整包验证

Windows 的 `host.yml` 先构建常规便携包，再用 `python -B helpers/media/verify_windows.py --library-only` 在 `build/windows-media-library` 单独构建离线媒体库。该模式不需要在线模板，要求运行器没有预览标记、没有 PHubMedia.exe 且预览摘要为空。它与下方完整模式都检查本地辅助程序、Lynx 库、TinyASR 模型和导出符号，要求九项 Release CTest 全部启用且通过。脚本使用 CTest 3.21 或更高版本的 JUnit 报告逐项核实执行结果，拒绝缺失、跳过、重复、失败或缺少原生程序成功输出的记录。工作流仍只上传常规便携包。

`helpers/media/verify_windows.py` 在本地验证已审核的媒体清单、策略和模板。先将 `PHUB_DISTRIBUTION_DIR` 设为受信任分发目录的绝对路径。在任意系统执行 `python -B helpers/media/verify_windows.py --check-inputs --packages <审核包根目录>` 可单独检查输入。

完整构建使用 Windows x64、Visual Studio 2022 桌面 C++、CMake、Flutter、Python 和 nlohmann/json 3.11+。先按宿主构建说明准备 Flutter 锁定依赖、分发清单要求的其他运行器和模板、`LLAMA_SRC`、Rig 的 MSVC 静态库、`PHUB_VIDEO_HOOKS_LIB` 以及 `.cache/lynx/lynx_sdk_windows_x64.zip`。默认同目录下的 CMake 配置仍会校验 Lynx 4.3.0 SDK 和所有包的摘要。

```powershell
python -B helpers/media/verify_windows.py --packages C:\approved\miniapps
```

脚本使用独立的 `build/windows-media/x64` 目录，同时启用 Windows 媒体库、Lynx 和媒体预览，检查宿主业务编译标记及安装后 PHubMedia.exe、Lynx 运行库与宿主固定的摘要是否一致。最后运行独立 CTest，覆盖真实 Flutter 编码、Rust 视频扩展、授权契约和原生烟雾测试。脚本不会发布、启动媒体账号或接受真实站点授权。窗口播放、清晰度和双流音画同步需要 Windows 设备另验。
