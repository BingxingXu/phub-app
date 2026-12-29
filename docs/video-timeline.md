# 视频分析 API v2 与时间轨道

[使用指南](video-analysis.md)介绍下载、分析和陪看。[宿主桥接](phub-media-wire.md)供原生播放器与 Flutter 使用。本文和 [TypeScript 类型声明](../sdk/miniservice/video-timeline.d.ts)描述扩展作者可使用的同步采样接口。宿主是否支持导入及具体能力，以当前构建返回的目录为准。

## 第一个事件扩展

下载 [dark-scene.js](../host-app/flutter/android/app/src/main/assets/video-hooks/dark-scene.js)，保留首行 JSON 注释和 `export function createService()`，可直接从下载列表导入。它只申请缩略图，每个窗口从图中等步长抽取最多 25 个像素，按 RGB 加权估算亮度。低于 36（满量程 255）返回一条事件，否则返回空对象。采样结果只能提示可能的暗场。

[voice-level.js](../host-app/flutter/android/app/src/main/assets/video-hooks/voice-level.js) 是只读取声音分数的示例。导入后选择「人声提示」。每个约 6 秒的窗口读取一个已完成的 `audio.voice` 采样，分数达到 0.5 时附带「有人声」标签，缺少采样时标记「无采样」。这是分类分数，不能用于还原对白或判断整个窗口内是否一直有人说话。已验证的声音曲线可以复用，选择与校验由宿主完成，脚本接收的字段相同。

下面是更简单的纯轨道示例。它读取本窗已完成的对白，存在对白时写一条提示。若视频没有已保存的备课，先在详情确认运行 AI 备课。

```js
// {"apiVersion":2,"id":"demo.speech-mark","name":"对白提示","version":"1.0","hook":"tracks.analyze","permissions":["video.tracks.read"],"inputs":["dialogue"],"intervalMs":10000,"output":{"id":"speech","kind":"event","name":"对白提示"}}
export function createService() {
  return {
    methods: {
      analyze({ tracks }) {
        return tracks.length ? { text: '本段有对白' } : {}
      }
    }
  }
}
```

## 清单与授权

使用单文件 UTF-8 JS，最大 256 KiB。第一行由 `// ` 和一个 JSON 对象组成，前面不要加空行或 BOM。类型声明仅供开发时使用，构建后保留首行。扩展按账号安装，当前上限为 32 个导入项。脚本按内容摘要校验。更换同 ID 脚本时，部分平台要求先卸载旧版。

| 字段 | 跨端写法 |
| --- | --- |
| `apiVersion` | 整数 2 |
| `id` | 1 至 64 位 ASCII 字母、数字、点、下划线或短横线。不要使用保留前缀 `builtin.` 或形似 SHA-256 摘要的 64 位小写十六进制 ID。发布新版本时保持 ID 稳定。 |
| `version` | 1 至 24 位，与 ID 使用相同的字符集 |
| `name` | 1 至 32 个 UTF-16 码元，不含控制字符 |
| `intervalMs` | 1,000 至 600,000 的整数。请确保整片最多 10,000 个窗口。 |
| `output` | 一个对象，包含 `id`、`name`、`kind`。ID 和名称长度同上。每个脚本声明一条轨道。 |
| `hook`、`permissions`、`inputs` | 按下表组合。权限和输入数组各自去重。 |

| hook | 必需权限 | 可追加权限 |
| --- | --- | --- |
| `frames.analyze` | `video.frames.read` | `video.audio.read`、`video.tracks.read` |
| `audio.ready` | `video.audio.read` | `video.tracks.read` |
| `tracks.analyze` | `video.tracks.read` | 无 |

声明 `video.tracks.read` 时必须提供非空的 `inputs`，仅允许 `dialogue`、`scene.description`、`scene.summary`。未申请该权限时省略 `inputs`。只能读取本视频的内置备课结果，不能指定其他扩展、文件或账号。

宿主在受限 QuickJS 实例里调用 `createService().methods.analyze(input)`。方法同步返回一个 JSON 对象。脚本无法自行访问媒体 URL、凭据、原始音轨、文件、网络、模型或数据库。`AnalysisHost` 只是类型文件中对原生内置能力的描述，不会作为 JS 参数注入。所有插件输出都按不可信数据处理，不提供工具或页面操作授权。

## 输入与输出

时间从已校验视频的起点算起，单位为整数毫秒。单片分析最多 24 小时，还受设备解码和任务限制。设时长为 D，窗口数 N 为 D 除以 `intervalMs` 后向上取整。第 i 窗从 `floor(i × D / N)` 到 `floor((i + 1) × D / N)`，i 从 0 开始。实际窗长可能小于设定间隔。超过 10,000 窗时，v2 路径会拒绝执行。请增大间隔。Android 的 v1 兼容路径仍会降低采样密度。

每次传入 `hook`、`positionMs`、`endMs` 和 `durationMs`。宿主依据清单提供以下字段。

| 字段 | 内容 |
| --- | --- |
| `frame` | 最多一张缩略图，宽高均不超过 96。按行排列的 RGB888 十六进制字符串，每像素 6 字符，从左上角开始。读取 `width` 和 `height`，不要假定固定尺寸。 |
| `audio` | 本机分析的 `activity`、`voice`、`whisper`，范围 0 到 1。无音轨或没有可用的已完成样本时，可能收到空对象或零值。 |
| `tracks` | 最多 16 条获准的备课条目，可能为空或截短。文本最多 320 个字符。只依赖 `availableAtMs <= endMs` 的资料，条目起点可以早于本窗。精确落在窗界的条目由宿主分配，避免依赖某一端的边界归属。 |

输入 JSON 总量最多 65,536 字节，部分桥接预留额外空间。96 × 96 缩略图本身占 55,296 个十六进制字符。混合多种输入时宿主可能减少轨道条数或拒绝过大的请求。只申请必需的输入。每次调用受限时或执行预算约束，避免逐像素重计算或跨窗口累积内存。

| `output.kind` | 每窗同步返回 |
| --- | --- |
| `curve` | `{ value: 0.6, label: '较亮' }`。value 必须是 0 至 1 的有限数，label 可省略，最多 80 个 UTF-16 码元。 |
| `event` | `{ text: '画面较暗' }`，最多一条事件 |
| `segment`、`summary` | `{ text: '本段有对白' }`，最多一条覆盖该窗的片段或摘要 |

非曲线文本最多 320 个 UTF-16 码元，不含控制字符。返回 `{}` 或空白文本可以跳过本窗。来源、轨道名、起止时间和可见时间均由宿主写入。输出中无需重复传入这些字段。

## 时间与可见性

轨道按生产者和轨道 ID 区分。相同名字不表示来源相同。来源包含 `extension`、`version`、`digest`。内置生产者可以用固定 ID 作为 digest，旧结果可能沿用脚本摘要别名。不要把 digest 当成媒体指纹。

| 生产者 | 轨道 | 最早可用于陪看的时间 |
| --- | --- | --- |
| `builtin.preparation` | `dialogue`、`scene.description` 为 segment，`scene.summary` 为 summary | 对白说完、对应画面出现、摘要段落结束 |
| `builtin.audio` | `activity`、`voice`、`whisper` | 对应采样完成 |
| `builtin.brightness` | `brightness` | 对应采样完成 |
| 导入脚本 | 清单声明的轨道 | 采样窗口结束。即使事件标在窗首，也不能提前用于陪看。 |

归一化对白条目的示例如下。

```json
{
  "track": "dialogue",
  "source": {"extension":"builtin.preparation","version":"1","digest":"builtin.preparation"},
  "kind": "segment",
  "startMs": 10000,
  "endMs": 12000,
  "availableAtMs": 12000,
  "text": "这是备用钥匙"
}
```

在第 10 秒出现钥匙的画面可以先用于陪看。上面的对白到第 12 秒才可用。覆盖第 10 至 15 秒的扩展标注要等到第 15 秒，覆盖前 30 秒的摘要要等到第 30 秒。拖回第 11 秒时，后面三项不能带入新一轮。满足时间条件的条目还要经过近期窗口和条数筛选，角色也可以选择静默。

详情预览与陪看分别查询。传递给插件和陪看模型的画面描述从起点可见，结束时间截到查询上限或当前播放时刻。恰好处于画面起点时允许起止相同。对白必须完整说完，摘要要等整段结束。内置声音分类使用两秒重叠窗，最早可见时间取采样格结束加 2000 毫秒与片长的较小值。用户主动预览保留原始画面时间。

同一窗口的多页结果按可见时间排序，时间相同时保留轨道原序。使用返回的 `nextOffset` 翻页，避免按上一条时间加一跳过同时间戳的片尾采样。切换轨道或窗口后从零开始。请求可携带 `source.digest` 以校验生产者，详见[宿主协议](phub-media-wire.md)。

宿主通过 `listTracks` 查看描述，再按 `availableAtMs` 查询左闭右开区间 `[startMs, endMs)`，每次 1 至 64 条。最后一段可用 `durationMs + 1` 纳入片尾。预览供用户主动查看，不会触发模型调用，也不会直接成为陪看的上下文。

## 进度与兼容

单个分析任务运行时，宿主可按视频和任务 ID 向界面返回阶段或百分比，避免反复发送整个视频列表。扩展仍通过原有任务接口报告进度，无需直接调用播放器。结果、失败和取消以完整快照为准。详见[播放器通信协议](phub-media-wire.md)。

Android 将尚未完成的本地任务记在视频目录的 `analysis/pending-v2.json`，上限 4 KiB。记录绑定媒体摘要、剩余扩展摘要及声音依赖的完成状态。已经成功的备课不会再次发送给云端。详情页只在任务空闲、扩展和依赖仍匹配时显示「继续分析」。若脚本内容、权限或输入变化，需重新选择任务。记录不含账号凭据、云端授权或媒体地址。

Android 在暂存目录生成整组声音结果，完成后一起替换三条曲线、事件文件和输入校验记录。轮询时只读文件状态及短记录，执行复用任务前核对摘要、时长、曲线类型、采样数量和取值。旧轨道没有校验记录时保留查看能力，下一次显式重算声音后才可复用。发布被打断时，下次读取会先恢复上一组文件。无音轨视频使用独立状态，避免沿用旧曲线。该操作不会覆盖亮度、备课或其他扩展的结果。原有平铺的 `.track` 文件仍可读取。

四端都以任务编号取消作业。恢复时只接受本地阶段，模型备课需要新的明确确认。控制器把本次选中的第三方扩展及安装摘要一并提交，宿主发现同 ID 的脚本已经变更时拒绝启动。授权和恢复参数见[宿主协议](phub-media-wire.md)。

- v1 使用[原曲线协议](../sdk/miniservice/video-analysis.d.ts)。保留 `frames.analyze` 或 `audio.ready`、同步 `analyze` 和 `value` 输出。v1 不提供 `endMs` 或备课轨道输入。升级 v2 时新增 `output`，按需要声明读轨道权限。
- Flutter v2 使用稳定生产者 ID 选择分析项。旧宿主由控制器适配到 `prepare`、`redo` 等动作。卸载按安装摘要处理。旧版 `prep.json`、曲线和原生轨道文件由各平台读取，能否复用以视频身份和原生校验结果为准。
- 任务取消后，只有界面明确提供「继续分析」且原选择、媒体、扩展及依赖仍匹配时才尝试恢复。Android 亮度与脚本扩展每 16 个点保存局部进度。恢复时校验媒体摘要、脚本、时长、采样间隔和已声明的依赖文件。旧版缺少绑定信息的临时进度会重算，已完成的结果仍可读取。Apple 的 v2 脚本不会复用 v1 曲线采样日志。Windows 对曲线和文本标注的恢复策略不同。AI 备课重新执行可能重新识别并产生模型费用。
- 扩展实例可能重新创建。每个窗口应能独立计算，勿依赖全局变量或上一次调用留下的状态。
