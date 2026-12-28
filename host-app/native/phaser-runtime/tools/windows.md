# Windows x64 原生 Phaser 调试宿主

本工程将同一份受信任的《接星星》游戏包、QuickJS、NativeScript Canvas 和 Skia 编译到 `phub_phaser.dll`。Flutter 通过原生窗口启动游戏，窗口取用 CPU 绘制的 1080 × 540 BGRA 帧。暂未验证 Windows 真机帧率、音频和输入。

## 环境

- Windows x64、Visual Studio 2022「使用 C++ 的桌面开发」、Windows SDK、CMake 和 LLVM 的 `clang-cl`。使用 **x64 Native Tools Command Prompt for VS 2022**，保证 `where link.exe` 首项为 MSVC 链接器。
- 64 位 Python 3.11 以上、Rust MSVC 工具链、Git for Windows、Node.js 与 npm、Bun、Flutter 3.41.9。用 `rustup target add x86_64-pc-windows-msvc` 安装目标。首次构建需要下载锁定依赖和 Skia 预编译库。
- 以 LF 检出两个仓库。将 Git for Windows 的 `bin` 放在系统 WSL 启动器之前，使 `bash` 运行 Git Bash。不要将 Git 的 `usr\bin` 放在 MSVC 之前。构建脚本对新克隆的 Canvas 源码单独关闭换行转换。
- 先按[运行库说明](../README.md)生成原生夹具。也可从可信开发机复制 `artifacts/phaser-native/stars/`、`stars.index.json` 和 `stars.sha256`，放在父仓库相同位置。脚本对照源码内的受信任摘要，拒绝修改过的输入。

## 构建

从含有 `phub-app` 的父仓库根目录执行，任一步失败都应停止。

```bat
set "PATH=%ProgramFiles%\Git\bin;%ProgramFiles%\LLVM\bin;%PATH%"
cd phub-app\host-app\native\phaser-runtime
python tools\windows.py
cd ..\..\flutter
flutter pub get
flutter build windows --release
build\windows\x64\runner\Release\phub_desktop.exe
```

`windows.py` 在 `out/windows-x64` 生成导入库和 DLL，并通过 ctypes 加载 DLL、打开内嵌游戏、验证非空首帧再关闭。CMake 把 DLL 安装到可执行文件旁。修改脚本、资源或共享内核后，需要重新执行原生构建和 Flutter 打包。分发本地调试副本时应保留整个 Release 目录。

QuickJS 使用 Clang 的 GNU C 扩展和 MSVC ABI，仅在临时源码副本中关闭依赖 pthread 的 JavaScript Atomics，并用 C11 时间接口适配 Date。保留 QuickJS 栈检查、执行时限和中断。运行库使用 Windows 性能计数器计算单调时间。资源读取回调和释放逻辑在同一 DLL 内，避免跨 C 运行库释放内存。

验收时从 Flutter 打开游戏，拖动接星，切换窗口并恢复，完成两局后关闭再重开。检查游戏显示、声音和输入坐标，确认关闭后宿主仍能响应。离屏首帧检查不能替代这些交互测试。
