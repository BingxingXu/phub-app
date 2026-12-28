# phub 使用的 Iris UI

上游为 [Markus-Q/ColorOS-17-Jetpack-Compose](https://github.com/Markus-Q/ColorOS-17-Jetpack-Compose/tree/6eecaf8bdd7280ece47381d2567bba535feff734)，按 Apache 2.0 许可引入。LICENSE 和 NOTICE 位于 src/main/assets/licenses/iris，随 APK 分发。

本模块合并上游 core、effects、content 以及 buttons、inputs、navigation、popups 中本阶段使用的源文件，沿用 phub 的 Android、Kotlin 和 Compose 版本。页面栈仍由 Navigation 3 管理。升级时保留带 phub 标注的改动。

- IrisColors.copy 支持覆盖文字色和输入框底色。
- IrisTextField 支持 visualTransformation，供 API Key 掩码使用。
- IrisRadioButton 在整行可选时仅绘制指示器，内圆使用 onAccent。

- IrisSegmentedTabs 暴露选中状态及无障碍点击。搜索和聊天输入使用中文操作标签。
- IrisBottomSheet 支持设备安装等不可取消的操作，弹层内保留实时更新的原生设备控件。

主题入口为 HostComposeTheme.kt。使用 PhubRootPage、PhubSpacing 和 IrisTheme 统一首页标题、间距、颜色、圆角和动效。普通列表使用 IrisGroupedList，保留原生视图的业务列表由 FeedCard 承载。设置子页使用 IrisTopBar 和 SettingsGroup。修改后检查两种主题、系统返回、滚动、底栏点击和拖动。
