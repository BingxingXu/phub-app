# phub_media 宿主接口 v2

所有调用复用当前账号已授权的 hostSettings 通道，page 为 profile.videos。宿主识别 action，拒绝跨账号、失效会话、越界时间和过期的模型授权。Dart 不提供路径、真实 URL、请求头、人设或密钥。原生扩展内部处理私有文件。旧版动作继续由适配器支持。

## 播放

- `open` 有两种互斥的来源，均返回 `{session:{id,generation},player:{...}}`。
  - 离线播放传 id（已完成且已验证的 downloadId），默认开始播放。可同时传 roleId 和 destination 开启已确认的陪看。
  - 在线控制只传 `authorizedSourceId`，来源为当前账号 `read` 返回的短期不透明句柄。它独立于下载候选，不能从 URL、文件路径或媒体信息生成。绑定已就绪、可见、仍有授权的原生播放器，不重新打开媒体，不改变播放位置、暂停状态或原有音量。禁止同时传 id、roleId 或 destination，禁止发送 `watch`。换源、切换账号、撤权或播放器失效后丢弃旧句柄，刷新后重新连接。原生入口继续负责双流授权、弹幕、清晰度和渲染。
- `command` 带 session 对象、op（play、pause、seek、speed、volume），seek 用 positionMs，speed 和 volume 用 value。合法倍速 0.25 到 4，音量 0 到 1。
- `watch` 带 session、roleId 和 destination，关闭陪看时后两项均省略。更换角色必须复核安装状态和当前授权。原生播放器也提供换角入口。清理历史、取消旧请求并保持播放位置。
- `close` 带 session。离线会话关闭播放器并停止推理，在线会话只断开控制，原播放器继续保持其状态。原生窗口退出也能触发关闭。
- `events` 带 session 和 after（已读序号，初始为 0）。仅返回 `{session,player,events:[...]}`，命令也返回至少 session 与 player。player 和各事件为 `{seq,type,positionMs,durationMs,playing,generation,roleId?,error?}`，type 为 ready、playing、paused、buffering、seeked、ended、error、closed、progress 或 watch。队列保留最近 32 条，合并连续进度，轮询间隔至少 250 ms。session.id 为不可复用的原生句柄字符串，generation 为整数。seek、pause、换角、关闭递增失效代次。events 允许同一会话用旧代次追上原生交互，写操作检查代次。普通播放绝不创建模型任务。

## 分析

- `read` 的紧凑快照包含 mediaVersion=2，analysisExtensions、watchRoles、videos 和已有能力字段。扩展描述为 `{id,name,version,digest,bundled,enabled,grant,inputs,outputs,audio,requires}`，outputs 为含 id、kind、name 的数组，requires 为所依赖的扩展 ID 数组，inputs 为 AI 轨道名数组。内置 ID 为 builtin.preparation、builtin.audio、builtin.brightness。第三方以 manifest.id 作为稳定生产者 ID，digest 为脚本摘要，禁止冒用 builtin. 前缀。兼容旧 hooks 及 digest 别名，旧动作的 plugins 继续使用历史 ID。
- 完整快照声明 `supportsAnalysisProgress: true` 时，自动刷新可用 `read` 的可选参数 `progressOnly: {id, jobId, preparing}`。只在单个本地任务运行且没有视频或模型下载时使用。原生端在读取目录和模型信息前核验当前账号、视频 ID、任务 ID 及阶段。`preparing` 依上次快照的 `prep.stage` 是否存在决定。Android 本地分析也可通过该字段报告阶段。为真时返回 `{progress: {id, jobId, stage}}`，stage 非空且最多 256 个 UTF-16 单元。为假时返回 `{progress: {id, jobId, percent}}`，percent 为 0 至 99 的整数。两种进度互斥。
- 任务结束、阶段变化或匹配失败时返回当前账号的完整快照。客户端丢弃过期回复，无法合并的进度触发一次完整读取。每连续 9 次进度更新后强制完整读取。进度只更新对应行的展示字段，不能创建任务、触发授权或单独判定任务完成。
- 视频行含 producers 数组（至少 id、name），tracks 为轨道数量。列表和进度均不带完整曲线。扩展卸载后已有结果仍可移除。安装、卸载和旧动作保留。
- 空闲视频行可返回 `pendingAnalysis: {sound: boolean, plugins: string[], reuseAudio?: boolean}`。plugins 使用本地脚本或内置亮度摘要。控制器按当前已安装摘要还原剩余任务。仅当媒体、任务与依赖都匹配时允许 `restart: false`，恢复请求不能选择 AI 备课或携带 destination、asrDir。账号和单视频任务忙时禁止并发恢复。
- `analyze` 带 id、selected（稳定生产者 ID 数组）、selectedDigests（所选第三方扩展 ID 到当前安装摘要的映射）和 restart（布尔值，默认 true）。只有内置扩展时传空映射。原生在开始前检查映射和本地脚本完全匹配，拒绝漏项、多项和同 ID 换版。为兼容旧控制器，缺省映射时仍按本机扩展目录校验。AI 需要与 prepare 相同的 destination、asrDir 等经授权参数。
- 视频行的 `audioReusable: true` 表示可请求复用当前视频已完成的声音分析。列表只提供可用标记。该标记与设备是否安装声音模型无关。
- 对含声音依赖的计划，选中 `builtin.audio` 会重新计算声音。若本视频可复用且用户只选脚本，`analyze` 发送 `reuseAudio: true` 并省略 `builtin.audio`。该字段只允许布尔类型，省略视作 false。无声音依赖、声音被显式选中或验证失败时拒绝复用。原生侧复核视频身份和声音结果，不能在复用失败后自动启动模型。复用任务的断点保留 `reuseAudio: true`，不恢复额外授权。旧版未声明可复用时继续显式选择声音分析。
- `analyze` 返回快照并附 jobId。每次提交都会生成新编号，备课和随后的本地分析共用同一编号。调用 `cancel` 同时传入视频 id 和当前 jobId。旧编号不能取消新任务。控制器会忽略迟到的旧快照，避免恢复已撤销的授权或过期任务。旧宿主由 Dart 适配到 prepare、redo、cancelPrep、cancelAnalysis。
- `removeTrack` 带 id、producer，按生产者移除该视频对应输出。返回快照。
- `listTracks` 带 id，返回 `{tracks:[{id,name,kind,source,count}],durationMs}`，source 含 extension、version、digest。可选 revision。
- `preview` 带 id、producer、trackId、startMs、endMs、limit（整数 1 到 64）。可选的 digest 必须是与 source.digest 匹配的非空字符串，offset 为整数 0 到 2147483647，默认 0。按 availableAtMs 落在 [startMs,endMs) 的条目升序读取，同一时间戳按轨道原序返回。尾部可传 durationMs+1。
- 返回 `{entries:[TimelineEntry], nextOffset?:number}`。offset 在窗口内计数，跳过空白事件后再计算。还有结果时返回 nextOffset，值等于 offset 加本页条数。到达或超过末尾返回空数组，不提供下一页。没有 nextOffset 时停止，兼容只提供单页的旧宿主。下一页沿用同一窗口和轨道，生产者摘要变化后重新列出轨道。预览只读，不发起模型请求。AI 陪看按播放时钟独立过滤。
- Rust phub_hook_describe 保持 id 为摘要（历史 ABI），新增 producer（manifest.id）、digest、apiVersion、inputs、output（id、kind、name），旧权限字段保留。phub_hook_analyze 对 v2 增加 endMs、tracks 授权输入，轨道数组至多 16 条，每条 text 最多 320 个字符，整体 JSON 不超过 65536 字节。曲线仍返回 value 和 label，其他轨道返回 text（空字符串表示跳过）。窗口内轨道必须来自 builtin.preparation，availableAtMs 不得晚于 endMs。
