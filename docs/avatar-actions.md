# Android 角色动作包 v1

在角色 ZIP 的 .model3.json 同级放置 phub/actions.json 和可选的 phub/triggers.json。无需编辑 moc3。已有安装的 Arch Chan Model0 按 moc3 SHA-256 匹配内置示例，包内 actions.json 优先。其他旧包继续使用基础动作。示例见 host-app/flutter/android/app/src/main/assets/aqi。

## 动作

```json
{"version":1,"actions":[{"id":"greeting","ms":[0,250,520,900],
"tracks":{"ParamAngleZ":[0,28,-12,0],"ParamBodyAngleZ":[0,8,-4,0],
"y":[0,-0.14,0.02,0],"scale":[1,1.15,0.98,1]}}]}
```

ms 是共用的递增时间轴，从 0 开始，允许 2 到 64 帧、总长 200 到 8000 毫秒。每个动作至少一条模型曲线，最多 24 条轨道。头角度 ±30、身体角度 ±10，眼、眉、脸红、嘴角参数按模型实际范围在 ±1 内使用。口型由语音控制。x/y 以当前角色视图宽高为单位，±0.3，正向为右下。scale 为 0.7 到 1.35，rotation 单位为度，范围 ±25。四条视图轨道首尾须为原值。动作幅度按角色的 motion 倍率缩放头部和身体角度、位移、旋转及相对原大小的缩放变化，保留眨眼、表情和口型。共允许 48 个动作。只选用模型实际绑定的参数。

## 事件

| 事件 | 默认动作 | 时机 |
| --- | --- | --- |
| chat.enter | greeting | 对话首次渲染成功，默认冷却 60 秒 |
| chat.wait | thinking | 提交后等待 1200 毫秒，首个文本块到达时取消 |
| chat.reply | 仅规则 | 取得完整可见回复，语音开关不影响匹配 |
| chat.error / chat.interrupt | error / interrupt | 请求失败或取消 |
| avatar.tap | touch | 点击非透明区域，缺少动作时保持点头 |
| game.enter | game_enter | 游戏或小程序挂载角色并首次就绪 |
| companion.start / companion.reply | companion_start / 仅规则 | 选择或恢复陪玩角色、陪玩可见回复 |
| game.start / game.victory / game.defeat | game_start / victory / defeat | 前台游戏开启陪玩后，通过现有 Agent 上下文事件精确上报，包括 silent 事件 |

离页、切后台、切角色会释放旧播放器。游戏退出不推断胜负。规则不扩展 SDK 或 MCP 可用动作。

```json
{"version":1,"rules":[
  {"event":"chat.reply","contains":["哈哈","笑死"],"action":"laugh","cooldownMs":3000},
  {"event":"chat.wait","action":"thinking","delayMs":1500}
]}
```

同一事件的显式规则替代默认映射，依次选择第一条匹配项。contains 为任一子串匹配，省略时无条件匹配。延迟最多 5 秒，冷却最多 1 小时。按当前播放器内的动作 ID 冷却，入场另按页面持久化冷却。规则只执行声明的动作，不运行脚本。每个配置文件不超过 1 MiB，最多 96 条规则。

## 语音与口型

Android 离线合成统一返回 SpeechAudio。samples 为单声道浮点 PCM，sampleRate 是采样率，phones 是可选的 TimedPhone 列表。各段按起始采样点升序排列，区间左闭右开，以本次返回的 PCM 第一个样本为零点。模型适配层负责把自己的符号映射到 MouthPose，open 表示嘴部开合（0 到 1），form 表示嘴型（-1 到 1）。不能提供真实音素时间的适配器省略 phones。

播放时读取 AudioTrack 的 playbackHeadPosition。时间线重叠、越界或取值非法时，整段回退为 PCM 音量。合法时间线的空隙也按音量处理。显式静音或闭唇的帧保持闭嘴。停止和切换播放代次会解除旧口型。

- LtVox 在解码器裁剪和插入停顿后采集帧级音素编号。每帧对应 200 个 16 kHz 采样点，使用语言标志区分中英文编号。
- Tiny Mix 前端生成发音标记，当前推理只取 audio。AISHELL-3 和 NeuTTS Mini 1 分别通过 Sherpa 和 NeuTTS 接口获得 PCM，均使用原有音量算法。
- 系统在线语音当前只上报播放状态，继续使用播放期间模拟开合。它没有提供可直接分析的 PCM。
