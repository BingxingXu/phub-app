# Windows 独立 Lynx 窗口

`PHubLynx.exe` 用 Win32 和 Lynx Desktop 4.3.0 加载审核清单中的 companion 模板。每次启动拥有独立进程、顶层窗口、JS 运行时和 `MiniAppHost` 模块。窗口只在加载成功、收到 Lynx 首屏事件和完成 `gameIntro` 回调后显示。加载失败或超过 20 秒没有通过启动检查，窗口会关闭。关闭后重开会创建新实例。可选的 `PHubStorage.exe` 加载本地模板。集成到 Flutter 的构建通过继承管道接收账号标识，需用户授权后才能访问本机存储。关闭窗口后授权失效。独立探针不接收账号，仅验证导航栏和初始读取回调。

两个程序都只接受编译进可执行文件的固定模板，存储运行器可通过 --app 选择已编入的标识，不依赖 Flutter 引擎或 WebView。权限和账号不通过进程参数传递。仅集成构建的 companion 模板可经用户确认调用已校验的本地模型 提供单次建议、选择一次动作或代操作已授权席位。每次授权最多 5 步、3 分钟，切出应用、最小化和关闭时撤销。需要安装已校验的模型，独立探针不含推理桥。事件陪玩另行授权，按当前账号的对话模型使用本机推理、PHub 云端或自定义 API。在线事件陪玩无需安装本地模型。打开 [Windows 媒体库](../media/README.md) 开关后会注册能力查询、原生 `video` 元素及其播放控制。离线包没有网络和媒体授权，能力查询保持关闭，任何媒体来源都无法打开。选配 PHUB_WINDOWS_MEDIA_PREVIEW 的独立预览窗口另行处理授权、异步请求、按账号隔离的本地数据和撤权。详见[媒体组件](../media/README.md)。

标准、陪玩和多席窗口可按[独立更新协议](../../../native/distribution/README.md)接收已审核的新脚本。没有预设项目和公钥的应用继续使用原摘要。安装时再次读取公开清单，凭证、摘要或大小发生变化会中止操作。已打开窗口需关闭后再启动。父进程检查账号下的副本，子进程用 Windows CNG 验证签名和脚本。凭证过期或损坏时需重新安装或删除副本。

在 windows 目录执行 `bash tests/check-approval.sh` 检查跨平台校验。Windows 的 VS 2022 x64 开发者命令行另运行 `python -B tests/approval_fixture.py`，需要 PATH 中有 OpenSSL。使用临时密钥和两个测试项目验证系统验签及子进程只读映射。

标准窗口与媒体窗口共用存储策略校验。Windows 发行审核表为每个应用指定一项规则。用 `onlyKey` 限制可保存的唯一键，或用 `record` 指定需要验证的地址记录。后者只约束指定键，其他键仍受通用配额限制。必填与可选字段合计最多八项，拒绝额外字段、重复字段及附带账号、查询或片段的网址。一个运行器包含多个应用时必须指定 `--app=<id>`。用 `bash tests/check_sessions.sh` 在 windows 目录执行策略和路由测试。

每个审核 ID 对应一个独立进程。陪玩、标准存储和多席对局从 `PHUB_TEMPLATE_ROOT/<id>/dist/main.lynx.bundle` 读取，默认根目录为 `flutter/build/miniapps`。旧路径参数只覆盖各类第一个包，仍须通过该 ID 的摘要校验。多包时陪玩与对局进程拒绝缺失或未知的 `--app`。角色与对局记录按账号、应用分别保存。

在 windows 目录运行 `python3 -B tests/media_packages_test.py` 检查三种权限类型的资源绑定。`bash tests/check-table-replays.sh` 使用 Flutter SDK 的 C++ 头文件，`JSON_INCLUDE` 指向包含 nlohmann/json.hpp 的目录。用相同版本号模拟两个独立对局，验证继续、阅读、删除和过期拒绝。

陪玩和帮玩与 Godot 使用相同的 Rust Rig 入口 `phub_game_run`。宿主负责授权、字典命中、账号校验、模型文件锁、系统语音和最终动作校验。每个窗口独立保管 Rust 返回的会话状态。任务开始、交付与取消均交给 Rust 校验，后台撤权同时中断正在进行的推理或网络请求。Rust 还负责构建模型请求、受限选择和本地 llama.cpp 推理。云端和自定义 API 的游戏请求由 Rust `phub_provider` 组装并解析 JSON 或完整 SSE 响应。Windows 负责账号校验、凭据、代理、HTTP 传输和取消，凭据不进入模型请求参数。密封席位只提供该席的观察和候选项。

## 多席对局

Flutter 集成构建可同时启用 `PHUB_WINDOWS_LYNX` 和 `PHUB_WINDOWS_SESSION`。`PHUB_SESSION_BUNDLE` 默认指向 `flutter/build/miniapps/<id>/dist/main.lynx.bundle`，使用审核清单中的模板摘要。独立探针不提供此功能。需要本地 Qwen，缺失时通过 Flutter 对话模型设置导入。

`PHubSession.exe` 只从继承管道读取账号和可选的存档版本。最近使用列表选中未结案记录后，窗口启动时请求恢复并再次授权。若页面未收到事件，可在游戏首页点“恢复上次对局”。失焦撤销当前授权，已确认的进度留在本机。由游戏定义轮次、真人席位、候选动作、结局及公开摘要。密封选择在全部就绪前不会传给模板。公开回放不保留席位私有观察。逐席进度通过页面事件发送，需验证 SDK 的全局事件接口。实时语音需要配置账号和发布服务、有效登录、麦克风权限和可用音频设备。用户确认后由原生 WinHTTP 连接语音服务，握手完成才启动 WinMM 录音。单次最长 120 秒，离开前台、投票确认和对局关闭会停止。待验证实际设备的打断和回声表现。

`tests/check_sessions.sh` 包含独立对局协议测试，使用内存存档和固定选择。Windows 还需核对 Lynx 线程回调、最小化时的撤权、重新授权、模型调用、账号隔离和回放删除。

## 构建输入

1. 从 [Lynx 4.3.0 官方发布页](https://github.com/lynx-family/lynx/releases/expanded_assets/4.3.0) 下载 [Windows x64 SDK](https://github.com/lynx-family/lynx/releases/download/4.3.0/lynx_sdk_windows_x64.zip)，放到 `flutter/windows/.cache/lynx/lynx_sdk_windows_x64.zip`，或用 CMake 的 `PHUB_LYNX_SDK` 指向归档绝对路径。配置阶段在本地校验 SHA-256 后解包，校验失败会停止构建。不要提交归档或解压产物。发布前还需核对上游许可和第三方声明。
2. 复用 Mac 演示工程的离线模板。安装 miniapps 依赖后，从 `host-app/flutter` 运行下列命令。Windows 构建机也可以使用相同路径的已核验模板，或指定 `PHUB_LYNX_BUNDLE` 及 `PHUB_STORAGE_BUNDLE` 文件路径。模板更新时要更新并审核父仓库分发清单中的摘要。

```sh
export MINIAPP_OUTPUT="$PWD/build/miniapps"
for id in ice-x libretv; do
  (cd "${PHUB_MINIAPPS_DIR:-../../../miniapps}" && bun tools/check-miniapps.ts "$id")
done
```

主工程在 CMake 配置时传 `-DPHUB_WINDOWS_LYNX=ON`，可选 `-DPHUB_BUILD_WINDOWS_MEDIA=ON` 和 `-DPHUB_WINDOWS_STORAGE=ON`。开关默认关闭。安装目录中的 `lynx.dll`、`lynx_core.js` 和 `lynx-data/icudtl.dat` 需与可执行文件一起保留，后者与 Flutter 的 `data/icudtl.dat` 分开。

## 验证

在 `flutter/windows` 执行。Windows x64 开发机可独立构建离线窗口，不需要安装 Flutter。

```powershell
cmake -S helpers/lynx -B .cache/lynx/native -A x64 -DPHUB_WINDOWS_STORAGE=ON
cmake --build .cache/lynx/native --config Release
ctest --test-dir .cache/lynx/native -C Release --output-on-failure
cmake --install .cache/lynx/native --config Release --prefix .cache/lynx/stage
cd .cache/lynx/stage
.\PHubLynx.exe
```

macOS 上可运行启动状态单测。设置 Zig 0.13 路径后，还会交叉编译和链接两个 Windows x64 GUI 程序，检查内嵌模板和 Lynx 符号。脚本需要 CMake、Python 3 和已准备好的 SDK 和模板。设置 `PHUB_WINDOWS_SESSION=1` 增加多席窗口和会话代码的编译检查。最后两行是可选的媒体库联编检查。

```sh
bash helpers/lynx/check.sh
export ZIG=/path/to/zig
bash helpers/lynx/check.sh
export JSON_INCLUDE=/path/to/include
PHUB_WINDOWS_SESSION=1 bash helpers/lynx/check.sh
bash helpers/media/check.sh
PHUB_WINDOWS_MEDIA=1 bash helpers/lynx/check.sh
```

交叉编译没有验证 Windows 上的加载、首屏或操作。实机需检查 ICE-X 的“出发”与地图更新、最小化恢复和高 DPI 切换、从主宿主聚焦和关闭、退出后无残留进程，以及 LibreTV 的存储授权、拒绝、撤销、退出重开和切换账号隔离。视频播放、声音、登录与授权恢复需另行验收。
