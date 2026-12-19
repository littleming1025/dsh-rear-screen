# DSH 引擎 Web API 协议参考

本文件记录「DSH 背屏助手」所依赖的 DSH 引擎（`dsh web` Host）线上协议。
来源：DSH Go 仓库 `packages/dsh_client`（Dart 源码）+ 本地 DSH 0.3.0-rc 安装源码
（`@deepseek-ai/dsh-host-authentication-token`），并已对本地运行引擎实测验证
（自签 cookie → `session/list` 返回 200）。

参考源码副本：`refs/models.dart`、`refs/session_api.dart`（来自 DSH Go，AGPL-3.0）。

## 1. 认证（cookie）

- 登录：`GET /?token=<launch-token>` → `303` + `Set-Cookie: dsh-auth-<…>=v1.<body>.<sig>; Max-Age=2592000`
  - launch token 由引擎进程启动时生成（`dsh web` stdout 打印 `dsh web: http://127.0.0.1:PORT/?token=…`）。
- Cookie 名：`dsh-auth-` + base64url(sha256(authority))，authority = `host:port`（http 时）。
- Cookie 值：`v1.` + base64url(payloadJson) + `.` + base64url(HMAC-SHA256(secret, body))
  - payload：`{version:1, deviceKind:"phone", nonce:<b64url 16B>, authority, issuedAt, expiresAt}`
  - secret：`$DSH_HOME/.credentials.yaml` 中 `client-connection/browser-session` 记录的
    `secret`（base64url，32 字节）。
- cookie 绑定 host:port，默认 30 天有效，引擎重启（同一 DSH_HOME）后仍有效；401 时重新登录。
- 请求必须带正确的 `Host` 头且**不带** `Origin`（Host/Origin 信任围栏，403）。
  远程访问需要引擎以受信 Host 提供服务（或回环地址 + 隧道）。

## 2. 一元 RPC（Typert Remote）

`POST /api/<endpoint>`，`Content-Type: application/json`，携带 Cookie：

```json
{"type":"client-request","rpcId":"<uuid>","method":"<endpoint>","payload":{"args":{…}}}
```

响应：

```json
{"type":"server-response","rpcId":"<uuid>","result":{"ok":true,"value":{…}}}
{"type":"server-response","rpcId":"<uuid>","result":{"ok":false,"error":{"code":"…","message":"…"}}}
```

常用端点：

| endpoint | args | 说明 |
|---|---|---|
| `session/list` | `{"_request":{}}` | 全部会话（含归档/子会话），`value.items[]` |
| `$events/result` | `{"clientId","eventId","outcome"}` | 应答 `$events` 上的审批/提问 waterfall |

`SessionSummary`（items 元素）：`sessionId, updatedAt(epoch ms), running, blank,
agentAvailable, cwd, parentSessionId, origin("subagent"=子会话), projections.values{title,
todos[{content,status}], …}`。

## 3. WebSocket 多路复用 `/api/remote.mux`

一个 WS 连接承载多条逻辑流。帧（每条 WS 消息一个 JSON）：

```
client → host  {"type":"open","streamId":"<uuid>","endpoint":"<ep>","payload":{"args":{…}}}
client → host  {"type":"item","streamId":"…","value":…}      （上行 item，本应用不用）
client → host  {"type":"end"|"cancel","streamId":"…"}
host → client  {"type":"item","streamId":"…","value":…}
host → client  {"type":"end","streamId":"…"}
host → client  {"type":"error","streamId":"…","error":{"code","message","details"}}
```

连接打开后必须先开 `$events` 流：`{"type":"open","streamId":"<uuid>","endpoint":"$events","payload":{"args":{}}}`。
其第一个 item 必须是 `{"type":"ready","clientId":"…","host":{"home":"…"}}`；
之后承载 `emit` / `waterfall` / `cancel` item。断线重连后 Host 会以同一 `eventId`
重投未应答的 waterfall；所有逻辑流需重新 open（follow 流会重发 snapshot）。

### `$events` item（`value` 内容）

```json
{"type":"ready","clientId":"…","host":{"home":"…"}}
{"type":"emit","event":"api-session/status","args":["<sessionId>", true]}
{"type":"emit","event":"api-session/added","args":[{SessionSummary}]}
{"type":"emit","event":"api-session/removed","args":["<sessionId>"]}
{"type":"waterfall","event":"approval/request","eventId":"…","agentId":"<sessionId>",
 "request":{"toolName":"…","callId":"…","reason":"…","displayReason":{"en":"…","zh":"…"}}}
{"type":"waterfall","event":"user-questions/request","eventId":"…","agentId":"…",
 "request":{"questions":[{"id","question","detail","header","options":[{"label","description"}],"multiSelect"}],
            "wait":{"callId","timed"}}}
{"type":"cancel","eventId":"…"}
```

### 应答审批 / 提问

`POST /api/$events/result`，args：`{"clientId":<ready 时的 clientId>,"eventId":…,"outcome":{…}}`

- 允许（单次）：`{"kind":"result","value":"allowed-once"}`
- 拒绝：`{"kind":"result","value":"rejected"}`
- 弃权（让其他客户端应答）：`{"kind":"next"}`
- 回答提问：`{"kind":"result","value":{"answers":[{"id":"<q.id>","selected":["<label>"],"custom":"…"?}]}}`
- 拒绝提问：`{"kind":"rejected","error":{"name":"UserQuestionError","message":"declined"}}`

若返回 "identifies no active event stream"（旧 generation 的 clientId），等待后重试
（Host 会用新 generation 重投同一 eventId）。

## 4. `session/follow` 流

open：

```json
{"type":"open","streamId":"<uuid>","endpoint":"session/follow","payload":{"args":{
  "request":{"address":{"kind":"session","sessionId":"<id>"},
             "assistantStream":true,"maxMessages":300,
             "turnWindow":{"minMessages":50,"minTurns":2}}}}}
```

（子会话需经父路由 address：`{"kind":"subagent","parentSessionId":…,"childSessionId":…,"mode":…}`。）

流内 item（`value`）：

1. 首帧必为 snapshot：

```json
{"type":"snapshot","header":{…},"cursor":<seq>,"records":[{"event":{"seq","time","type","data"}}],
 "hasMore":bool,"projections":{"asOfSeq":…,"values":{"title","todos":[…],…}},
 "assistantStream":{"revision":<int>,"activeAttempt":{…}|absent}}
```

2. 后续帧：

```json
{"type":"event","event":{"seq":…,"time":…,"type":"tool/call|todo/write|turn/start|turn/end|user/message|assistant/message|session/title|approval/asked|approval/decided|…","data":{…}}}
{"type":"assistant-stream","frame":{"attemptId":"…","revision":<+1>,"type":"start","turn":…,"step":…,"startedAfterSeq":…}}
{"type":"assistant-stream","frame":{"attemptId":"…","revision":…,"type":"chunk","index":…,"time":…,
  "chunk":{"type":"block-start","index":…,"blockType":"text|reasoning|tool-call"}
        | {"type":"text-delta","index":…,"text":"…"}
        | {"type":"reasoning-delta","index":…,"text":"…"}     ← 思考过程增量
        | {"type":"tool-call-delta","index":…,"id","name","argumentsDelta"}
        | {"type":"block-end","index":…,"block":{…}}
        | {"type":"usage","usage":{…}}
        | {"type":"finish","reason":{"kind":"stop|tool-calls|max-tokens|aborted|error","failure":{…}}}}}
{"type":"assistant-stream","frame":{"attemptId":"…","revision":…,"type":"end","index":…,"outcome":{"kind":"committed","eventType","seq"}}}
```

- `reasoning-delta` 的 `text` 即模型的思考流——背屏「最新思考」区持续追加它。
- `turn/start`/`turn/end`、`tool/call`、`todo/write` 用于进度显示。
- snapshot 的 `projections.values.todos` 给出任务进度（pending/in_progress/completed）。

## 5. 背屏（小米 17 Pro Max 妙享背屏）

- 背屏 = Android **display 1**（976×596 物理像素，左侧摄像头条约 277px）。
- 第三方应用不能直接绘制，且 HyperOS 对第三方应用**静默拒绝** `am start --display 1`
  （无报错、activity 不启动）。
- 实测可用的机制（MRSS 同款，小米 17 Pro Max / HyperOS 3 验证）：
  1. 正常启动 Activity（独立 `taskAffinity` 自成独立 root task）；
  2. 用隐藏 ATMS 事务把该 root task 移到 display 1：
     `su -M -c "service call activity_task 50 <rootTaskId> 1"`（moveRootTaskToDisplay；
     rootTaskId 从 `am stack list` 的 "RootTask id=N" 块解析）。
     成功输出 `Result: Parcel(00000000)`；重复调用返回 "Trying to move rootTask=…"（排队，非错误）。
- 背屏无法截图（`screencap -d 1` 报 "Display Id '1' is not valid"），uiautomator 只能
  dump display 0——验证背屏内容只能靠肉眼。
- 社区先例：folia-android（Shizuku + move-stack）、MiRearScreenSwitcher、mi-back-screen。
