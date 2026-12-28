# 视频分析扩展与普通服务运行时

Apple 和 Windows 的可选库，负责解析 [v1 清单和采样协议](../../../../sdk/miniservice/video-analysis.d.ts)。普通 MiniService 使用独立实例和入口。默认构建无需此库，内置亮度分析仍可独立运行。

## 构建接入

1. 在安装 Emscripten 的构建机进入本目录，运行 bash build-guest.sh。脚本复用 Android 的 QuickJS 源码校验，生成固定大小内存的 guest.wasm。只编译引擎核心和 guest.c。不要用用户导入的文件替换该构建产物。
2. 在本目录使用目标平台的 Rust 工具链执行 cargo build --release --target 对应的目标三元组。库通过 include_bytes! 嵌入上一步的 guest.wasm。分发时附上 [QuickJS 许可](../LICENSES.txt) 和 Rust 依赖许可。
3. Apple 的 Runner 设置 PHUB_SERVICE_RUNTIME=YES，PHUB_VIDEO_HOOKS_LIB 指向同架构 libphub_video_hooks.a 的绝对路径。iOS 真机、模拟器和 macOS 使用各自的目标库。ServiceRuntime.xcconfig 保留 Dart FFI 入口，并启用视频扩展。
4. Windows 将 CMake 的 PHUB_VIDEO_HOOKS_LIB 指向对应架构的 phub_video_hooks.lib。普通服务不依赖 BiliLite。配置 BiliLite 后还可使用视频扩展。

## 普通服务

- 构建时由 bootstrap.py 从 Android quickjs-jni.c 提取生命周期、事件和定时器实现。普通服务使用受限上下文，不能访问蓝牙、持久存储、文件系统或网络。
- 只允许登录用户在 Flutter 管理服务页主动启动。打开前重新请求分发授权，核对本地版本、发布记录、策略和文件摘要。若当前分发版本已变化，需要重新确认安装。没有向小程序或聊天提供通用调用权限。
- 独立 Dart isolate 串行执行，启动限时 10 秒，每次调用需确认，按 API 校验输入、输出和事件。退出页面、应用失去前台、切换账号、超时或策略失效时关闭。最长 15 分钟，每个实例最多 10000 步。

## 视频扩展数据边界

- 每个账号最多安装 32 个扩展。原生文件选择器读取不超过 256 KiB 的单文件 UTF-8 源码。导入时只解析首行。任务按完整源码的 SHA-256 选择并在执行前复核。卸载不删除已保存的轨道。
- 每条轨道创建独立的 wasmi Store，在其线性内存中执行 QuickJS。使用固定的 20 MiB 内存和 512 KiB C 栈，加载与每次采样分别限制解释器指令预算。没有 JIT、WASI 上下文或宿主服务端口。仅对构建所需的已知导入提供拒绝、常量或终止处理。未知导入拒绝实例化。
- 宿主根据权限重新组装输入。每次最多提供一张最长边 96 像素的 RGB 缩略图和当前位置的三项声音值。无音轨时声音对象为空。每个请求及回复最多 64 KiB。仅保留 0 到 1 的数值和最多 80 个 UTF-16 单元的标签。单条轨道最多 10000 点，视频分析结果文件小于 16 MiB。
- Flutter 显示扩展名称、权限和曲线预览。单个扩展失败时仍保存其他成功曲线。全部失败或任务取消时保留上次成功结果。以相同的扩展摘要和声音选项继续任务时，宿主会恢复已保存的采样和标签，再从下一采样点调用新实例。扩展不能依赖前一次执行的内存状态。

## 社区调试示例

对应 Android communityDebug 的 ExampleActivity。使用相同的 example-miniapp 和 example-service。服务 ID 从已校验摘要的示例清单读取，依赖声明和安装绑定必须与之匹配。仅调试构建选配，普通构建不嵌入这组资源。在本目录准备好 guest.wasm 后，用 cargo build --release --features service-demo --target 对应三元组生成独立静态库，避免与正式构建共用产物。调试库也含普通服务入口。iOS 同时启用普通服务时，两处链接设置使用同一份调试库。

- 三端从独立仓库内的 `shared/fixtures/android/example-miniapp/service-dependencies.json` 读取与 Rust 示例同源的审核清单。无需检出 miniapps 仓库。修改清单时需重新审核 Apple 和 Windows 的清单摘要以及 Rust 的接口约束。普通构建不保留示例清单。
- macOS 在执行 Flutter 目录下的 demo.sh build 时设置 PHUB_SERVICE_DEMO=1 和 PHUB_DEMO_LIB 的绝对路径。该模式使用 Debug Runner 和独立的 PHubLynxDemo 构建产物。
- iOS 启用 Lynx 后，在 Debug 配置设置 PHUB_SERVICE_DEMO=YES 和 PHUB_DEMO_LIB 的绝对路径。
- Windows 启用 Lynx 后，设置 CMake 的 PHUB_DEMO_LIB 并安装 Debug 配置。PHubServiceDemo.exe 与 Lynx 资源均使用运行器摘要校验。
- 在 Flutter 管理服务页选择“运行本地服务示例”。Flutter 在打开页面前一次性确认本页的读取和停止权限。仅此页面注册 MiniAppService，支持 servicesGetInstallation、servicesOpen、servicesInvoke 和 servicesClose。安装状态仅返回本页获准使用的版本。宿主校验模板、服务文件、API 摘要、依赖声明、请求及会话标识。关闭窗口或切换账号时释放实例。此入口始终使用内置示例。
- 已安装与示例声明匹配的普通服务时，可单独选择“用示例小程序运行”。Flutter 按已确认的发布 ID 在线复核版本、策略和文件，核对安装记录与接口摘要后仅传入脚本及本次授权元数据。原生端通过页内对象、父子进程管道或只读共享内存传递数据。Rust 复核服务 ID、1.x 版本、API 1 和内容摘要。授权最长 15 分钟，并受发布策略过期时间限制。仅支持即时完成的读取和停止。更新服务库存时关闭示例页面。与旧调试静态库的启动接口不兼容，需要同步更新。
- 调试验收时取消授权应停留在管理页。批准后点击 Run local service 应显示 Ready → Stopped。关闭后再开应从初始状态开始。另检查普通构建不包含示例模板及入口。

## 待验证

本轮仅对照源码。构建环境就绪后先检查 guest.wasm 的导出及导入列表，运行本目录的 cargo test，覆盖 普通服务异步启动、调用、事件与关闭、Android 亮度示例、摘要不匹配、声音权限、非法结果及死循环。再验证三端文件选择器、切换账号、卸载、静音视频、模型未安装、执行预算与长视频取消。
