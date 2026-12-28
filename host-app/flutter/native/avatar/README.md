# Flutter 宿主动态形象

iOS、macOS、Windows 复用 Android 的 companion 资源和 [Ayatsuri2D 0.6.6](https://github.com/Ayatsuri2D/ayatsuri_2d/tree/v0.6.6) C 接口。引擎版本和许可证可对照 [Android 准备脚本](../../android/avatar/prepare.sh)。SDK 由构建环境提供。模型本身需要独立的使用授权。

- Apple 的 Runner 已包含 bridge.cpp 和 companion。启用时在 Runner 配置中设置 GCC_PREPROCESSOR_DEFINITIONS = $(inherited) PHUB_AYATSURI=1，将 ayatsuri.h 所在目录加入 HEADER_SEARCH_PATHS，在 OTHER_LDFLAGS 中保留 $(inherited) 并链接目标平台和架构对应的 libayatsuri_capi.a。将上游 LICENSE、LICENSE-MIT 和 THIRD-PARTY.md 随包分发。发布时确保 phub_avatar_version、phub_avatar_open、phub_avatar_add、phub_avatar_frame、phub_avatar_close 在进程中可见，检查导出列表和符号裁剪。
- Windows 在 CMake 配置 PHUB_AYATSURI_ROOT，目录下需要 include/ayatsuri.h、lib/ayatsuri_capi.lib、bin/ayatsuri_capi.dll 和上述三个许可文件。Runner 的安装规则复制 DLL、许可文件和伴随资源。

Flutter 探测桥接口版本 1。缺失时保留静态头像和角色文本编辑，不显示模型导入入口。引擎负责模型更新和网格输出，Flutter 负责纹理、遮罩、预览和聊天交互。页面停用或进入后台时释放模型。

本地文件由系统选择器提供，目录下载校验 SHA-256。ZIP 最大 64 MiB、最多 256 项，仅读取模型引用的资源，累计解压上限 96 MiB。保存前先解析并试绘，原生按账号和角色核对选择令牌。位置绑定角色与模型版本。更换模型后清除原位置。
