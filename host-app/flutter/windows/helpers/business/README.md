# Windows 本地对话

Windows Runner 持有 `phub/business/v1` 通道。当前支持访客、小皮、本地角色管理、最近会话、新建独立会话、历史、清空、安装本地模型、流式对话和取消。有系统 SAPI 语音时开放朗读和停止。支持可选邮箱账号。模型默认使用本地引擎。客户端配置完整且用户已登录时，可在 Flutter 中手动选择 PHub 云端，切换引擎会取消旧请求。PHub 云端支持自动或指定模型，不接收本地角色。自定义服务按账号用 DPAPI 保存密钥，启用后接收对话和角色提示词。图片和计分板请求仅限本地。模型和文件路径留在原生层。

对话模型页支持访客下载、导入和测速。模型目录与 [Android 清单](../../../native/voice/weight_manifest.py)同步，Qwen 和 Huihui 各自配套视觉投影。选择按账号保存，可手动检查 PHub 陪玩模型更新。下载与导入都校验文件大小和 SHA-256。测速只向 Flutter 返回首 token 延迟、生成数量和速率，点击停止或切换账号会取消任务。

## 构建

1. 在 [rig-runtime](../../../../native/rig-runtime) 执行 `cargo build --locked -j1 --target x86_64-pc-windows-msvc`，将 `target/x86_64-pc-windows-msvc/debug/phub_rig_runtime.lib` 放到 `out/windows/`。也可用 CMake 变量 `PHUB_RIG_LIB` 指定库文件。
2. 设置 `LLAMA_SRC` 为与 Android 相同的 llama.cpp 源码目录，固定版本为 `d0a75b311e636c2aee571ba7ef0b555a60370523`。CMake 从该目录静态编译 CPU 推理库，使用自带的 nlohmann 头文件。切换路径时同时更新 CMake 缓存中的 `PHUB_LLAMA_SOURCE`。
3. 如需预装，可在初次配置时把环境变量 `PHUB_RIG_GGUF` 指向 Qwen3.5-0.8B Q4_K_M。未预装时，在「我的 → 对话模型」展开目标模型，点击「导入 GGUF 文件」并选择固定磁盘上的文件。安装和推理都会校验字节数及 SHA-256。
4. 按 [Flutter 宿主说明](../../../README.md) 构建 Windows 应用。模型权重及生成的静态库不进仓库。

## 账号和设备

在 CMake 中同时设置 WORKBENCH_AUTH_ORIGIN、WORKBENCH_RELEASE_ORIGIN（纯 HTTPS 源）及 WORKBENCH_AUTH_KEY（sb_publishable_ 开头的公开客户端键），即可使用邮箱登录、注册、重置邮件、资料编辑、头像和兑换。无需配置即可使用访客功能。会话凭据单独使用 DPAPI 保存，聊天和 Web 存档按账号隔离。支持 C++/WinRT 的构建可按系统接口开放前台 BLE 扫描、临时连接和文本分享。

只设置 WORKBENCH_RELEASE_ORIGIN 时可浏览公开角色目录。账号配置完整并登录后，可安装目录角色、收藏和点赞。目录角色不占自建名额，使用第 5 版存储格式。公开头像按目录中的 ID 和摘要请求。安装时将校验过的头像和参考原声按账号、角色和摘要保存在独立的 DPAPI 文件中。播放原声使用系统音频输出，退出页面或进入后台停止播放。个人角色头像从系统选择器读取并转成方形 JPEG，与角色设定一起保存。应用市场仍仅提供内置应用。

## 本地角色

从聊天页进入 Flutter 角色管理，通过 hostRoles 读写本地角色。可新增、修改或确认删除最多 32 个自定义角色。名称限 1–64 个 Unicode 码点，提示词最多 2000 个，开场白最多 8000 个。小皮不可编辑或删除。列表返回角色 ID、名称和最多 60 字的摘要。编辑角色时读取个人设定，保存和删除会校验版本。切换角色由聊天页完成，启动时默认小皮。共享控制器在切换时发出带角色 ID 的 `history`，Windows 据此同步当前角色和朗读开关，发送 `stateChanged` 刷新 UI。

## 会话和朗读

角色、历史和朗读开关保存在同一份按 Windows 用户加密的 DPAPI 文件里。小皮旧数组和第 2 版角色历史按默认会话读取，首次写入时升级到第 3 版。旧记录没有时间戳，摘要返回 0，页面不显示日期。编辑角色保留原 ID、历史和设置，移除角色会保留名称和非空对话，存在此类记录时使用第 4 版格式。可从全部历史接续到不同角色的独立会话或永久删除。

`newThread` 为每个角色复用当前窗口尚未提交的随机句柄。首次成功发送后才持久化并加入 `conversations`，按最后提交时间倒序显示，每条预览最多 160 个 Unicode 码点。`history`、`send`、`clear` 和 `replayVoice` 仅在省略 `thread` 时访问默认会话，拒绝空值、无效或跨角色句柄。删除独立会话会使句柄失效。写入沿用跨窗口互斥锁，模型提交时复核角色资料和目标会话的修订号，其他会话的独立更新不会使本次回复失效。

系统 SAPI 有可用语音和完成通知时，宿主支持 `replayVoice`。前台只能重播当前会话最近 200 条消息中的助手原文。播放完成返回 true，替换、切换会话、失焦或手动停止返回 false。原生按语音流编号丢弃迟到的结束事件，停止时也阻止当前尚在生成的回答自动朗读。

## 运行和测试

模型在工作线程内经 Rig 和 llama.cpp 执行，不启动 HTTP 服务。模型仅接收最近九轮完整问答，上下文超限时丢弃最早的整轮输入。取消和失败均不写入聊天历史。应用关闭时先停工作线程，再销毁 Flutter 通道。历史在当前 Windows 用户的本地应用数据目录下由 DPAPI 加密保存，按完整回合原子更新，达到 16 MiB 后拒绝继续写入。

开发机设置 `LLAMA_SRC` 后执行 `bash windows/helpers/business/check.sh`，测试访客数据迁移、角色增改删、会话与偏好隔离、并发冲突、重新加载、单条朗读范围和迟到回调。设置 `ZIG` 和 `FLUTTER_ROOT` 可交叉编译Windows x64 对象。另在 Mac 上设置 `PHUB_RIG_GGUF`、`PHUB_RIG_LIB`（对应 Mac ARM64 静态库）和 `LLAMA_LIB` 可使用同一份 turn.cpp 测实际推理、首片取消、重试、最终文本一致性和自定义人设。仍需在 Windows 实测安装、朗读、角色编辑器、切换后重启、DPAPI 历史持久化、取消和退出中的资源释放。

## 应用市场和下载

配置 WORKBENCH_RELEASE_ORIGIN 即可浏览公开市场，不依赖 OpenCV。内置条目直接启动，线上条目须匹配受审的内置资源，或使用绑定项目、策略和运行器的有效签名更新。Web 更新仅支持公开市场单文件 HTML。目录和下载使用固定 HTTPS 来源，不携带登录令牌。完整性校验和 DPAPI 加密暂存由后台线程完成。在窗口线程核对当前账号、运行状态和离线文件版本后才替换。打开任务前重新校验，损坏的副本可从下载管理中移除。执行源始终为受审核的本机运行包。

## 扫码打开

配置 WORKBENCH_RELEASE_ORIGIN 且启用受支持的 Lynx 运行器或带市场绑定的 WebView2 游戏后，CMake 会查找 OpenCV 4 的 core、objdetect、imgproc、imgcodecs 和 videoio 模块。可用 OpenCV_DIR 指向带二维码解码、JPEG 和 Media Foundation 支持的 OpenCVConfig.cmake 所在目录。建议使用静态库，使用动态库时需一并提供对应 DLL。缺少依赖时不声明扫码能力。

相机使用 Media Foundation，文件选择复用 WIC 的本地图片校验。扫码只启动与内置资源或当前已验证副本匹配的项目，不能直接下载或扩大权限。运行器在启动时继续校验其可执行文件和依赖项。
