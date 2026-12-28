# Windows 原生网络和 MP4 组件

此目录实现 Windows Lynx Helper 可链接的 C++17 库。默认的 Flutter/Phaser 应用不链接该库。主工程可通过 `-DPHUB_BUILD_WINDOWS_MEDIA=ON` 编译它。独立 CMake 工程无需 Flutter 或 Phaser。

[Windows Lynx 窗口](../lynx/README.md) 默认没有网络权限。集成工程同时开启 PHUB_WINDOWS_LYNX、PHUB_BUILD_WINDOWS_MEDIA 和 PHUB_WINDOWS_MEDIA_PREVIEW 后，可选配独立的 PHubMedia.exe。构建时核对模板和清单摘要，宿主启动时核对程序和依赖。该预览仅做过代码检查，未在 Windows 上编译或验收。

使用 `PHUB_MEDIA_PACKAGES_DIR/<id>/` 提供各应用的 `dist/main.lynx.bundle`、`src/app.json` 和 `resources/windows.json`。三者分别核对审核摘要，网络策略中的 app 必须与目录 ID 一致。仅有一个媒体应用时可通过 `PHUB_MEDIA_PACKAGE_DIR` 指定单包路径。由旧工程切换多包时清空该缓存变量。

Flutter 确认后，宿主按审核 ID 启动独立进程，通过继承管道传入账号和一次性授权标识。每个进程只使用所选包的清单和策略。存储按账号与应用分区，登录会话不落盘。撤权时结束对应窗口的进程树。下载列表汇总当前账号各窗口的任务，优先展示最近由宿主打开或聚焦的可用候选。操作句柄必须唯一，窗口退出后不能继续操作旧任务。离线文件仍归账号所有。

在 windows 目录运行 `python3 -B tests/media_packages_test.py` 验证双包绑定与摘要拒绝。独立 CMake 测试中的 `media_routes` 覆盖跨窗口操作。以上均不启动 Windows 原生窗口。

## 接入其他应用的约束

1. 每个原生窗口创建一个 [Registry](registration.h)。在 Windows 原生端验证应用包和用户授权，将已核准的账号、应用、预览身份、授权代次、精确来源和授权域组写入 `Approved`。不要从页面、Flutter 或 URL 参数创建权限。由宿主提供完整、经过校验的 ASCII 公共后缀表，含私有后缀。调用 `PublicSuffixList` 得到查询函数，未知后缀会被拒绝。传给 `Register` 的 `app.json` 只能来自经过验证的包。它与授权列表再次求交，仅声明媒体通配符不会获得授权，还需宿主明确批准该后缀。
2. 仅在真机验收后启用 `validated`。将 `Registry::method` 绑定到 MiniAppHost，如已有同源网络能力，应只将 `ng:` 句柄的请求和清除路由到这里。请求在工作队列运行。回调按原窗口、账号授权代次和页面生命周期投递，取消命令要能并行执行。不得记录调用参数和返回体。登录响应只支持 `responseType=status` 的数字状态。组内 JSON 只能通过构建时固定摘要的 `resources/windows.json` 做白名单投影。`responseFields` 只能缩小范围。`resourceField` 指定的签名链接替换成来源和一次性 `resourceRef`，仅原窗口可在 60 秒内匿名读取，清除会话即失效。
3. 启动工作线程前初始化 COM 和 Media Foundation。将 `Registry::video` 工厂挂到原生视频元素，提交完整的 `src` 和互斥的 `media-sources` 或 `media-tracks` 后再创建播放器。UI 线程维护每个元素各自的 Player 并调用播放、暂停、跳转、全屏和尺寸接口。收到 `loaded` 后可以开始播放。收到 EVR 的有效帧图像后才发出 `firstframe`，图像随即释放。同一挂载元素用相同 playback-id 切换清晰度时尝试恢复播放进度和暂停状态。点击画面或空格切换播放，M 切换静音，方向键跳转，F 切换全屏，Esc 退出全屏。销毁组件时先释放 Player，再关闭窗口和 Media Foundation。
4. 将 `current` 绑定到可跨窗口读取的真实账号和授权代次。关闭单个窗口时调用 `Close`。退出、切号或撤权应提前作废旧代次、关闭关联播放器并调用 `Revoke`，待删除完成后报告结果。仅显式同意持久化的域组保存带有效期的 Cookie。DPAPI 保护的本地数据按账号、应用、预览身份、域组、来源和代次隔离。清除会话后，其他窗口持有的旧代次无法写回。

网络仅接受 HTTPS 默认端口和已批准来源。WinHTTP 关闭自动 Cookie、自动身份验证、自动跳转和代理。每一跳解析 IPv4 并检查地址，使用 [WinHTTP 的解析主机选项](https://learn.microsoft.com/en-us/windows/win32/winhttp/option-flags#winhttp_option_resolution_hostname) 固定解析结果。不支持该选项或只有 IPv6 时拒绝请求。组内请求只支持 GET 和 POST。跨来源媒体需绑定独立来源，播放器禁止跨域跳转。媒体授权与登录授权分开。仅给显式许可的媒体来源和指定会话添加 Cookie。原生 MP4 通过自定义可寻址 IStream 读取 Range，要求服务器返回匹配的 206 和长度。备用源应为同一文件的镜像。分轨只接受显式 videoSrc 和 audioSrc，两路独立校验，禁止将音频当作视频备用源。异步解析后分别检查单一视频流和单一音频流，通过 MFCreateAggregateSource 共用一个 MFPlay 播放器。未接入 HLS 或 DASH 清单解析。

## HostVideo 清晰度

已授权的原生播放器通过 `getVideoSupport` 返回 `qualityVersion: 1`。同一 `playback-id` 下，首帧显示后，含多个选项的 `quality-menu` 会在画面右下角显示当前清晰度。点击按钮、右击画面或按 Q 可选择清晰度。关闭控件后仍可用 SDK 读取和选择画质。此功能仅支持明确提供的 MP4 档位，包括单文件、备用源及分离音视频轨道。

选择时宿主通过 `qualityrequest` 发送档位编号和一次性令牌。SDK 通过 `quality` 方法返回该档的地址或错误。地址解析与新播放器准备各限 15 秒。宿主重新验证来源和会话，保留进度、播放或暂停状态、静音及全屏状态，收到目标画面的有效帧后才发送 `qualitychange`。切换失败时发送 `qualityerror`，经重新授权后恢复原来源。停止、卸载和更换内容都会使未完成的请求失效。

## 当前视频下载

确认下载并同意采集分段资料后，宿主按 `page.metaInfo` 的 `video.episode` 和 `trackSegments` 分页调用 `page.prepTracks`，只保存公开文本和时间，限制为 4 MiB，换片或撤权即停止。离线备课只使用当前时间段的条目。

播放器加载完成后通过窗口专属的匿名共享内存发布随机编号。Flutter 的视频页确认编号后，由原窗口发起独立的 Range 读取，同一页面最多 8 项，暂停和继续仅在原窗口有效。分轨先写音轨再发布视频，离线播放和声音分析使用同一配套音轨。下载中间文件在句柄关闭时删除。校验分段范围、总长度和 MP4 文件头后，按账号保存到 LocalAppData 下的 PHub/Videos-v1。离线播放器由宿主管理，切换账号时关闭。画面亮度由 Media Foundation 在后台解码，按十秒间隔确定采样数，使用与 Android 内置脚本相同的 RGB 权重和暗场阈值。Windows 版本尚未编译，文件中断清理、编解码器、播放器窗口与曲线均需设备验证。

## 解说与对白

[备课依赖和数据范围](../../../native/voice/README.md)由宿主配置。Media Foundation 分别读取画面和单声道 PCM，按实际帧时间保存解说。解说数据按账号和视频编号使用 DPAPI 保护。单独确认开启 AI 陪看后，Rig 根据近期对白和画面解说生成回应。普通离线播放不调用模型。需要在目标机检查暂停、跨段跳转、分轨对齐及取消时的网络超时。

## 检查

从 `windows` 目录执行。使用本机安装的 nlohmann/json 3.11 以上版本。macOS/Linux 上，设置 `ZIG` 才会交叉编译及链接 Windows x64 原生测试 EXE。

```sh
JSON_INCLUDE=/path/to/include ZIG=/path/to/zig bash helpers/media/check.sh
```

在已安装 nlohmann_json CMake 包的 Windows x64 开发环境中执行以下命令。

```powershell
cmake -S helpers/media -B .cache/native -A x64
cmake --build .cache/native --config Release
ctest --test-dir .cache/native -C Release --output-on-failure
```

`contract_test.cpp` 使用[共享协议向量](../../../../../shared/fixtures/host/network-media.json)和内存传输、凭据替身，检查公共后缀、Cookie、状态脱敏、清除、跨账号、取消、晚到响应、Range 和主备切换。`native_smoke.cpp` 在 Windows 运行时检查模块注册、默认关闭和 DPAPI 合成值读写清除。两项测试均不代表 Windows 官方 Lynx SDK、真实网络、播放首帧、声音、全屏、双窗口或登录已验收。
