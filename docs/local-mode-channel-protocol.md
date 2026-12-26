# 本机模式设备通道协议调查（1.0.21 后续实现依据）

> 结论先行：**官方「连接电脑」的实时发送不走 REST，也不走云端 ACP `session/prompt`**。
> 手机端与桌面端通过 WorkBuddy 官方 `edge-cloud` / Channel SDK（Centrifugo）设备通道通信。
> 1.0.21 已实现 REST 层（设备列表、本机会话、工作空间、环境切换），
> 但**发送/追问/停止/实时流仍需实现下方通道客户端**。

调查来源（均为本地只读）：

- 官方手机端 `workbuddy-latest.apk` → `lib/arm64-v8a/libapp.so`（Dart AOT，`dae v0.1.17` 导出 `text/strings.txt`）
- 桌面端 5.13.2：`app.asar.unpacked/resources/extensions/edge-sync/server/index.cjs`
- 桌面端 5.13.2：`app.asar.unpacked/resources/extensions/remote-desktop/server/index.cjs`
- 本地运行日志：`~/.workbuddy/logs/<date>/edge-sync.log`
- 桌面端 `wbipc` 只读探测：`GET /v2/as/conversation-sync/devices/online` 等

## 1. 为什么本机会话的 `link` / `token` 恒为空

`GET /v2/as/conversations/{id}/session` 对 `type=local` 会话返回 200，但 `link`、`token` 为空。
不是「电脑离线」，而是**本机会话本来就没有云端 ACP 沙箱接入点**：执行发生在用户电脑上，
由桌面端 `edge-sync` 扩展接收命令并本地执行，实时结果通过设备通道回推。

桌面端日志实证（`~/.workbuddy/logs/2026-12-26/edge-sync.log`）：

```
[EdgeSync] §5 LISTENING channel=executor:01872348-df19-430c-9dd1-ae5604275ed4 handlers=...
[EdgeSync] CHANNEL-CREDS urls: apisixPublishUrl=https://www.workbuddy.cn/cf-publish/api/publish cfWsUrl=wss://www.workbuddy.cn/cf-connect/websocket
[EdgeSync] CHANNEL-SDK: handshake starting userId=3cb12935-... deviceId=01872348-...
[EdgeSync] CHANNEL-SDK: handshake OK
```

**REST 层确实没有历史消息接口**（逐个只读探测，非推测）：

| 路径 | 结果 |
|---|---|
| `/v2/as/conversations/{id}/session` | 200，但 `sessionId`/`sandboxId`/`e2bEndpoint`/`link`/`token` **全为空** |
| `/v2/as/conversations/{id}` | 200，仅元数据（name/status/workDir/hostId…），无消息 |
| `/v2/as/conversations/{id}/messages` | 404 |
| `/console/as/conversations/{id}/messages` | 404 |
| `/v2/as/conversations/{id}/requests` | 404 |
| `/v2/as/conversations/{id}/request-entries` | 404 |
| `/api/session/messages` | 404 Route Not Found |

所以手表端打开本机会话时，`loadHistory` → `linkOf` → `fetchSession(LOCAL)` 必然失败，
异常被 `runCatching` 吞掉后历史列表空白。手机端对应的读取命令是
`wb:conversations:requestEntries` / `get_page`（`LocalChannelHistoryPager`），同样走设备通道。

## 2. 完整链路

1. **取凭证**：`POST /edge-cloud/credentials`
   （`edge-sync/server/index.cjs` `fetchChannelCredentials`，约 129613 行）

   ```json
   {
     "userId": "<账号 uid>",
     "deviceId": "<本端设备 ID>",
     "clientType": "desktop",       // 手表端应为移动端对应值
     "deviceName": "<设备名>",
     "useDefaultScopes": true,
     "scopes": [],
     "chSdkVersion": "<SDK 版本>",
     "appVersion": "...",
     "capabilities": {}
   }
   ```

   响应关键字段（`mapToCredentials`，约 10619 行）：
   `connectToken`、`publishToken`、`subscriptionTokens`、`encryptionKeys`、`signingKeys`、
   `apisixPublishUrl`、`cfWsUrl`、`maxPayloadBytes`、`expiresIn`、`renewBefore`、
   `heartbeatIntervalMs`、`keyVersion`、`serverTimeMs`。

2. **建连**：`handshake({ userId, deviceId, clientType, fetchCredentials, ... })`
   → 内部 `new Centrifuge(cfWsUrl, { token: connectToken, getToken })`
   （约 21595 / 22598 行）。`clientType: "desktop"` 为桌面端；
   移动端 SDK 另有 `wx-transport`（小程序 WebSocket 适配）。

3. **命令通道**：桌面端订阅 `executor:<电脑 deviceId>`（约 132737 行）：

   ```js
   const channel = `executor:${deviceId}`;
   client.subscribe(channel, (payload, meta) => { ... });
   ```

   `meta` 携带 `senderDeviceId`、`traceId`、`spanId`；`device.active` 要求
   sender 是在线 `cloud` 设备（`consumeActivation`，约 130102 行）。

4. **移动端实际发送命令**（约 131905 行注释，明确写出）：

   > 远端发 prompt 有两条命令：executor `prompt.submit`，以及**移动端实际在用的
   > `wb:conversations:sendPrompt`**（走 wb 通配透传，不经过任何 handler）。

   `resolveSendPromptSessionId`（约 133495 行）给出信封形状：

   ```json
   { "type": "wb:conversations:sendPrompt", "args": ["<sessionId>", ...] }
   ```

   其余可用 `wb:` 方法见 `REMOTE_WB_METHOD_BINDINGS`（约 126440–126531 行），
   例如 `wb:conversations:cancel`、`wb:conversations:requestEntries`、
   `wb:conversations:rename`、`wb:conversations:configSetModel` 等。

5. **HTTP publish 兜底**（无需实现 WebSocket 也能发命令）：
   `publishEnvelopeToAPISIX` / `doSinglePublish`（约 7618 行）：

   ```
   POST https://www.workbuddy.cn/cf-publish/api/publish
   Content-Type: application/json
   X-Channel: executor:<电脑 deviceId>
   X-Channel-Scope: <deriveChannelScope(channel)>
   X-User-Id: <uid>
   Authorization: Bearer <publishToken>
   traceparent / X-B3-TraceId / X-B3-SpanId / X-B3-Sampled / x-trace-id

   {"channel": "executor:<电脑 deviceId>", "data": <envelope>}
   ```

6. **信封加密/签名**（约 6498–6696 行，确切规格）：

   `serializeEnvelopeNoSig` 给出信封字段：
   `v, msgId, partIndex, partTotal, eventId, seq?, ts, iv, ciphertext, tag,
   keyVersion, senderDeviceId?, eventType?, enc?`，末尾附 `sig`。

   - `AAD = utf8("msgId|partIndex|partTotal|keyVersion")` (`buildAAD`，6592 行)
   - `AES-GCM-256`：32 字节密钥、12 字节 IV、128 位 tag；密文与 tag 分开 base64 存放
   - `sig = base64(HMAC-SHA-256(signKey, serializeEnvelopeNoSig(env)))`
   - 密钥按 channel scope 从 `credentials.encryptionKeys` / `signingKeys` 取，
     用 `keyVersion` 标识版本

   这是手表端复刻的主要工作量，不能省略。

**凭证接口已实测可用**（经桌面端 `wbipc` 的 `http.fetch` 转发，body 需放在 `body_b64`）：
`POST /edge-cloud/credentials` 返回 `code:0`，字段为
`connectToken`(297B)、`publishToken`(277B)、`subscriptionTokens`、`encryptionKeys`、
`signingKeys`、`apisixPublishUrl`(47B)、`cfWsUrl`(43B)、`maxPayloadBytes`、`expiresIn`、
`renewBefore`、`heartbeatIntervalMs`、`keyVersion`、`serverTimeMs`。
即手表端实现所需的全部密钥与端点均可从官方通道取得，路径不存在鉴权障碍。

7. **实时流**：桌面端 `publishMessageEvent`（约 131928 行）把 ACP `sessionUpdate`
   以 `acp_update` 形式回推；手机端对应 `LocalChannelRealtimeOwner` / `LocalChannelWbRealtime`。

## 3. 手机端 APK 侧佐证（`libapp.so` 字符串）

- 组件：`ChannelSdkService`、`LocalChannelPromptService`、`LocalChannelSendCoordinator`、
  `LocalChannelRealtimeOwner`、`LocalChannelHistoryPager`、`ChannelDevicePresence`、`ChannelDeviceProber`
- 命令：`device.active`、`prompt.submit`、`rosterSnapshot`、`hello` / `helloAck`、
  `device.offline`、heartbeat
- 头：`X-Channel-Device-Id`、`X-device-id-list`、`X-Device-Id`
- 路径：`/im/api/channel/join`、`/conversation-sync/remotedesk/{alloc,start,stop,urlsign}`、
  `/conversation-sync/devices/{online,self,access-check,access-policy/peer,delete}`

## 4. 端到端实证（Python 原型，非推测）

`tools/channel_probe.py` 以手表身份走完整链路，结果：

1. `POST /edge-cloud/credentials`：
   `clientType=app`、`deviceId=<手表 UUID>`、`useDefaultScopes=true`，
   **必须显式传 `scopes=["executor:<电脑 deviceId>"]`**，否则 `encryptionKeys` 只有
   `executor:#<uid>` 而没有目标电脑的精确 key，`getEncryptionKey` 查不到。
   加了该 scope 后返回 8 个 scope（含 `reply:#<uid>`、`executor:<电脑 deviceId>`）与
   `subscriptionTokens`（`convmsg:<uid>`、`user:<uid>:{conversations,devices,backendevent}` 等）。
   实测值：`expiresIn=1800`、`renewBefore=120`、`heartbeatIntervalMs=30000`、
   `maxPayloadBytes=49152`、`keyVersion=1`。
2. `wss://www.workbuddy.cn/cf-connect/websocket`：`{"id":1,"connect":{"token":connectToken}}`
   → `{"id":1,"connect":{"client":"...","version":"...","expires":true,"ttl":1799,"ping":25,"pong":true}}`。
3. `{"id":2,"subscribe":{"channel":"reply:<requestId>#<uid>"}}` → `{}`（无需 subscription token）。
4. 命令信封经 `POST /cf-publish/api/publish` 发布到 `executor:<电脑 deviceId>`：
   返回 `200 {"result":{"offset":610,"epoch":"..."}}`。
5. 桌面端回推 `{"push":{"channel":"reply:<requestId>#<uid>","pub":{"data":<envelope>}}}`，
   HMAC 验签 + AES-GCM 解密成功，`wb:conversations:requestEntries` 返回真实历史：
   `{"success":true,"channel":"...","result":{"requests":[...],"entries":[...],
   "hasOlder":true,"totalRequests":3,"historyReady":true,"frameChars":70887,...}}`。
   `requests[]` 的 `userMessage` / `assistantMessage.content[]` 才是消息正文
   （`text` / `reasoning` / `tool` 块），`entries[]` 只是骨架索引。
6. 以不存在的会话探测 `wb:conversations:sendPrompt`
   （`args=[conversationId, [{"type":"text","text":...}], {emitUserMessage,_skipPromptDispatched,clientRequestId}]`）
   返回 `{"success":false,"code":"INVOKE_FAILED","error":"Remote WB only supports local conversations: ..."}`，
   证明命令已正确路由到 `localConversationMethod` 且参数形状被接受，未触发真实任务。

**纯 HTTP publish 只能发命令、收不到结果**：回复只在 Centrifugo 的 `reply:` 频道推送，
所以 WebSocket 是必需的最小实现。

Centrifugo 帧为换行分隔 JSON：带 `id` 的是命令/回复；`{"push":{...}}` 是推送；
空帧或 `{"ping":{}}` 需回 `{"pong":{}}`。

## 5. 实现状态（1.0.22）

- **已实现 P0**：`ChannelCredentials` / `ChannelEnvelope` / `ChannelClient` /
  `LocalChannelHistory`；凭证获取与续期、Centrifugo 连接与 reply 订阅、信封加解密验签、
  HTTP publish、`requestEntries` 历史投影；`loadHistory()` 按环境分流；切换环境清空凭证与连接。
- **已实现 P1（部分）**：`wb:conversations:sendPrompt` / `cancel` send-only 下发，
  接入 `dispatch` / `reply` / `retry` / `stop` 的本机模式分支。
- **P2 待办**：
  - 订阅 `convmsg:<uid>`（用 `subscriptionTokens`），解析 `acp_update` 增量并喂给 `AcpEvents`，
    实现真正的逐字实时流；补 `device.active` / presence 与心跳。
  - 授权问答、历史分页（`hasOlder` + `historyPosition`）、工作区文件、模型切换，
    对齐 `REMOTE_WB_METHOD_BINDINGS`。
  - 重连、限流退避、多包分片（`partTotal > 1`）与真机联调。

## 6. 真机验证前置

桌面端需开启「允许移动端连接此设备」（`remote-desktop` 扩展
`/console/as/conversation-sync/devices/remote-view`），手表端登录同一账号，
确认 `GET /v2/as/conversation-sync/devices/online` 返回的电脑 `onlineFlag=true`
且 `devices/self?deviceId=...` 的 `remoteViewFlag=1`。
