# Windows 本地对话

Windows 通过 `hostSettings` 的 `profile.lexicon` 页面读写账号级 `companionAllowed`。默认允许普通 Lynx 和 Godot 游戏请求陪玩或帮玩，游戏内仍须单独确认。关闭会撤销已授权的普通会话和在途操作，再打开也不能恢复旧授权。独立多席对局和 v3 工具沿用各自的授权流程。

普通角色聊天由 Flutter 通过 FFI 调用 Rust Rig。Dart 负责上下文、搜索、远程模型请求、工具事件和朗读时机。Rust 通过 `phub_llama_v2` 函数表调用 llama.cpp。Windows Runner 在 `phub/business/v1` 上提供账号、角色、图片、模型文件校验、模型凭据和语音能力。PHub 云端需登录，仅支持小皮和目录角色。自定义服务按账号用 DPAPI 保存密钥。Dart 在拼装聊天上下文前把计分板命令交给 Rust 匹配。匹配成功后仅向 `readCounter` 传递本地服务标识、会话与请求标识。宿主复核单次授权，Rust 核验回执并生成临时回复。

对话模型页支持访客下载、导入和测速。模型目录与 [Android 清单](../../../native/voice/weight_manifest.py)同步，Qwen 和 Huihui 各自配套视觉投影。选择按账号保存，可手动检查 PHub 陪玩模型更新。下载与导入都校验文件大小和 SHA-256。测速只向 Flutter 返回首 token 延迟、生成数量和速率，点击停止或切换账号会取消任务。

## 构建

1. 在 [rig-runtime](../../../../native/rig-runtime) 执行 `cargo build --locked -j1 --target x86_64-pc-windows-msvc`，将 `target/x86_64-pc-windows-msvc/debug/phub_rig_runtime.lib` 放到 `out/windows/`。也可用 CMake 变量 `PHUB_RIG_LIB` 指定库文件。
2. 设置 `LLAMA_SRC` 为与 Android 相同的 llama.cpp 源码目录，固定版本为 `d0a75b311e636c2aee571ba7ef0b555a60370523`。CMake 从该目录静态编译 CPU 推理库，使用自带的 nlohmann 头文件。切换路径时同时更新 CMake 缓存中的 `PHUB_LLAMA_SOURCE`。
3. 如需预装，可在初次配置时把环境变量 `PHUB_RIG_GGUF` 指向 Qwen3.5-0.8B Q4_K_M。未预装时，在「我的 → 对话模型」展开目标模型，点击「导入 GGUF 文件」并选择固定磁盘上的文件。安装和推理都会校验字节数及 SHA-256。
4. 按 [Flutter 宿主说明](../../../README.md) 构建 Windows 应用。模型权重及生成的静态库不进仓库。

## 账号和设备

在 CMake 中同时设置 WORKBENCH_AUTH_ORIGIN、WORKBENCH_RELEASE_ORIGIN（纯 HTTPS 源）及 WORKBENCH_AUTH_KEY（sb_publishable_ 开头的公开客户端键），即可使用邮箱登录、注册、重置邮件、资料编辑、头像和兑换。无需配置即可使用访客功能。会话凭据单独使用 DPAPI 保存，聊天和 Web 存档按账号隔离。支持 C++/WinRT 的构建可按系统接口开放前台 BLE 扫描、临时连接和文本分享。

只设置 WORKBENCH_RELEASE_ORIGIN 时可浏览公开角色目录。账号配置完整并登录后，可安装目录角色、收藏和点赞。目录角色不占自建名额。公开头像按目录中的 ID 和摘要请求。安装时将校验过的头像和参考原声按账号、角色和摘要保存在独立的 DPAPI 文件中。播放原声使用系统音频输出，退出页面或进入后台停止播放。个人角色头像从系统选择器读取并转成方形 JPEG，与角色设定一起保存。应用市场仍仅提供内置应用。

## 本地角色

从聊天页进入 Flutter 角色管理，通过 hostRoles 读写本地角色。可新增、修改或确认删除最多 32 个自定义角色。名称限 1–64 个 Unicode 码点，提示词最多 2000 个，开场白最多 8000 个。小皮不可编辑或删除。列表返回角色 ID、名称和最多 60 字的摘要。编辑角色时读取个人设定，保存和删除会校验版本。切换角色由聊天页完成，启动时默认小皮。每条角色资料的 `voice` 表示该角色是否启用朗读。切换朗读开关时调用 `settings` 并指定 `role`。

## 会话和朗读

Windows 使用独立的 DPAPI 资料文件，后缀为 `.roles-v1`，保存角色、模型选择、语音设置和小游戏角色绑定。旧版合并存档及图片文件保留在原处，应用不读取、不迁移、不删除这些文件。

Dart 创建会话并管理当前角色。Rust 使用账号的稳定 `storageKey`、角色和会话 ID 将消息写入共享 SQLite 库。历史、归档、清空和恢复由共享层处理。调用原生能力时只需传入角色 ID 和账号作用域。

`speakText` 播放 Dart 提供的文字。指定 `replay=true` 时等待播放结束，完成返回 true，替换、失焦或手动停止返回 false。自动朗读只在前台且角色已开启语音时启动。

## 运行和测试

`roleData` 返回角色字段、已确认经历、已启用的搜索地址和经令牌验证的 JPEG。`modelAccess` 校验账号、角色和引擎。本地模式在工作线程验证 GGUF 大小和 SHA-256，按需校验视觉投影模型，返回绝对路径和模型类型。宿主持有只读句柄，直到下一次成功校验、变更模型、切换账号或退出。远程模式向 Flutter 宿主提供 HTTPS 地址、模型 ID 和模型访问密钥。账号登录令牌留在原生层。

开发机设置 `LLAMA_SRC` 后执行 `bash windows/helpers/business/check.sh`，测试角色增改删、语音与偏好隔离、版本冲突和重新加载。设置 `ZIG` 和 `FLUTTER_ROOT` 可交叉编译 Windows x64 对象。另在 Mac 上设置 `PHUB_RIG_GGUF`、`PHUB_RIG_LIB`（对应 Mac ARM64 静态库）和 `LLAMA_LIB` 可测试小游戏动作选择和私有计分命令。Windows 验收需覆盖可执行文件导出 `phub_llama_v2`、图文推理、取消、模型切换、语音播放和账号隔离。

## 应用市场和下载

配置 WORKBENCH_RELEASE_ORIGIN 即可浏览公开市场，不依赖 OpenCV。内置条目直接启动，线上条目须匹配受审的内置资源，或使用绑定项目、策略和运行器的有效签名更新。Web 更新仅支持公开市场单文件 HTML。目录和下载使用固定 HTTPS 来源，不携带登录令牌。完整性校验和 DPAPI 加密暂存由后台线程完成。在窗口线程核对当前账号、运行状态和离线文件版本后才替换。打开任务前重新校验，损坏的副本可从下载管理中移除。执行源始终为受审核的本机运行包。

## 扫码打开

配置 WORKBENCH_RELEASE_ORIGIN 且启用受支持的 Lynx 运行器或带市场绑定的 WebView2 游戏后，CMake 会查找 OpenCV 4 的 core、objdetect、imgproc、imgcodecs 和 videoio 模块。可用 OpenCV_DIR 指向带二维码解码、JPEG 和 Media Foundation 支持的 OpenCVConfig.cmake 所在目录。建议使用静态库，使用动态库时需一并提供对应 DLL。缺少依赖时不声明扫码能力。

相机使用 Media Foundation，文件选择复用 WIC 的本地图片校验。扫码只启动与内置资源或当前已验证副本匹配的项目，不能直接下载或扩大权限。运行器在启动时继续校验其可执行文件和依赖项。
