# 小程序网络会话与视频接口

使用 `getHostCapabilitySDK()` 获取下列接口。普通无状态 GET 仍可直接调用 `host.network.request(url)`。需要保存 Cookie 时，声明网络与存储权限，针对具体服务创建会话。

```ts
const session = await host.network.createSession(base)
const response = await session.request(base + '/search', {
  method: 'POST', json: { query }, timeout: 15000, requestId: 'search'
})
if (response.status === 200) return JSON.parse(response.body)
```

- 支持 GET、POST、PUT、PATCH、DELETE。请求体可用 `json` 或字符串 `body`，二选一。GET 不接受请求体。请求选项合计不超过 1 MiB。超时以毫秒计，范围 1 至 120000，默认 15000。使用 `host.network.cancel(requestId)` 取消同一页面的匹配请求。
- 普通请求沿用网络授权。创建会话会先请求服务授权。账号、应用和来源共同确定 Cookie 存储，同源指协议、主机和端口都相同。会话 ID 是规范化来源，不是访问令牌。相同应用重新连接同源可复用登录状态。调用 `await session.clear()` 清除该来源的 Cookie。
- Host 校验 Cookie 的有效期、路径和 Secure 标记，不自动跟随重定向。小程序无权直接设置 Cookie 或读取 Set-Cookie。响应的 `headers` 仅包含可用的 content-type、content-length、etag、last-modified、cache-control、retry-after。
- 用 `host.images.load(url, {sessionId: session.id})` 加载需要认证的同源图片。播放前调用 `host.video.setMediaContext({src, title, episode, sessionId: session.id, mimeType})`，其中 episode 是小程序生成的稳定标识。播放其他来源时省略 sessionId，离开时传 `{title:''}`。播放器、备课和下载只向同源且路径匹配的请求附加 Cookie。下载任务不保存原始 Cookie。
- 页面通过 `host.mcp.registerTools(tools, {watch:true})` 选择视频陪伴，在页面卸载时调用注册结果的 `dispose()`。普通工具页可省略 watch。宿主单次授权后执行页面工具。注册工具不会自动开启角色陪伴。
- 使用 `agent.emit` 和 `agent.updateContext` 发送事件与快照。视频陪伴状态可由 `agent.getState`、`agent.onStateChange` 获取。使用 `agent.openChat`、`agent.sendMessage` 和 `agent.onMessage` 操作视频陪伴聊天。使用 `video.setDanmakuVisible`、`video.sendDanmaku`、`video.onDanmaku` 管理弹幕，用 `video.prepareAnalysis` 和 `video.onAnalysisProgress` 操作备课。监听接口返回取消函数。
