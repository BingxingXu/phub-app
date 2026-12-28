# Android 宿主插件

每个 Flutter 引擎在 [HostFlutterActivity](../flutter/android/app/src/flutterHost/java/com/mydeepdesign/phub/HostFlutterActivity.kt) 注册一次插件。引擎销毁时反向注销。插件随宿主编译，共用 Kotlin 内部类型和账号校验，不单独发布到 pub。

| 目录 | 通道 | 业务 |
| --- | --- | --- |
| [phub_runtime](phub_runtime/) | `phub/host/v1` 与 `phub/host/events/v1` | 目录、启动、前后台切换、关闭和权限 |
| [phub_agent](phub_agent/) | `phub/agent/v1` | 角色、模型、自定义 API、词典 |
| [phub_media](phub_media/) | `phub/media/v1` | 声音、视频任务与离线播放 |
| [phub_network](phub_network/) | `phub/network/v1` | 代理读取、验证和保存 |
| [phub_device](phub_device/) | `phub/device/v1` | 蓝牙配对、服务、控制授权与对局记录 |

Dart 读取 `state` 中的 `androidPlugins` 决定路由。功能通道按方法和页面过滤，再进入 [BusinessChannel](../flutter/android/app/src/flutterHost/java/com/mydeepdesign/phub/BusinessChannel.kt) 校验请求所属引擎和账号。账号切换会使旧句柄失效。跨平台聊天、目录下载、登录和通用设置仍走 `phub/business/v1`。运行器进程不创建 Flutter 引擎。
