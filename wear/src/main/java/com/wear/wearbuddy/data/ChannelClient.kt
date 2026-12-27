package com.wear.wearbuddy.data

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 官方设备通道客户端（手机端「连接电脑」同源）。
 *
 * 端到端流程（已用桌面端 wbipc + Python 原型实证）：
 *  1. `GET /console/accounts` 取 uid；`POST /edge-cloud/credentials` 取 connectToken /
 *     publishToken / 各 scope 密钥 / cfWsUrl / apisixPublishUrl。
 *  2. `wss://www.workbuddy.cn/cf-connect/websocket` 建连（Centrifugo JSON 协议，换行分隔）。
 *  3. 订阅 `reply:<requestId>#<uid>`；命令封装成加密信封后 HTTP publish 到
 *     `executor:<电脑 deviceId>`；桌面端 dispatch 后把结果 reply 回该频道。
 *  4. 验签解密回包，交给 [LocalChannelHistory] 投影成消息列表。
 *
 * 纯 HTTP publish 只能发命令、收不到结果，所以 WebSocket 是必需的最小实现。
 */
internal class ChannelClient(
    private val settings: CloudSettings,
    private val client: WorkBuddyCloudClient
) {
    private val ids = AtomicInteger(0)
    private val http = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var connected = false
    @Volatile private var heartbeat: Thread? = null
    @Volatile private var credentials: ChannelCredentials? = null
    private val connectLock = Any()
    private val credLock = Any()
    private val pendingCalls = ConcurrentHashMap<Int, PendingCall>()
    private val pushQueues = ConcurrentHashMap<String, LinkedBlockingQueue<String>>()
    /** 频道名没匹配上的推送：超时错误里带上频道名，才能区分「订阅频道不对」和「没人回」。 */
    private val strayChannels = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val strayFrames = java.util.concurrent.CopyOnWriteArrayList<String>()

    private class PendingCall(val latch: CountDownLatch) {
        @Volatile var error: String? = null
    }

    /** 切换设备/环境或登录态变化时调用，清空凭证与连接，避免使用旧设备密钥。 */
    @Synchronized fun reset() {
        stopHeartbeat()
        runCatching { socket?.close(1000, "environment changed") }
        socket = null
        connected = false
        credentials = null
        pendingCalls.values.forEach { it.error = "设备通道已重置"; it.latch.countDown() }
        pendingCalls.clear()
        pushQueues.clear()
        strayChannels.clear()
        strayFrames.clear()
    }

    /** 本机模式读取会话历史。 */
    fun requestEntries(conversationId: String): List<ChatMessage> {
        val creds = ensureCredentials()
        val uid = client.channelUserId() ?: throw IllegalStateException("无法获取当前账号信息")
        val deviceId = settings.execContext().deviceId
            ?: throw IllegalStateException("尚未选择要连接的电脑")
        val channel = "executor:$deviceId"
        val args = JSONArray().put(conversationId).put(JSONObject().put("limit", HISTORY_LIMIT))
        val reply = request(channel, "wb:conversations:requestEntries", args, creds, uid)
        if (reply.optBoolean("success", true).not()) {
            throw IllegalStateException(reply.optString("error").ifBlank { "电脑端读取会话失败" })
        }
        return LocalChannelHistory.parse(reply)
    }

    /**
     * 本机模式下发首轮指令或追问。手机端同样用 send-only 命令（不等任务完成回包），
     * 后续进度由会话状态轮询与历史同步补齐。
     */
    fun sendPrompt(conversationId: String, text: String) {
        val blocks = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        val options = JSONObject()
            .put("emitUserMessage", true)
            .put("_skipPromptDispatched", true)
            .put("clientRequestId", UUID.randomUUID().toString())
        send("wb:conversations:sendPrompt", JSONArray().put(conversationId).put(blocks).put(options))
    }

    /** 本机模式停止当前回合。 */
    fun cancel(conversationId: String) {
        send("wb:conversations:cancel", JSONArray().put(conversationId))
    }

    /** 发一条不等待 reply 的通道命令（阻塞到 publish 完成，调用方应在 IO 线程）。 */
    fun send(type: String, args: JSONArray) {
        val creds = ensureCredentials()
        val uid = client.channelUserId() ?: throw IllegalStateException("无法获取当前账号信息")
        val deviceId = settings.execContext().deviceId
            ?: throw IllegalStateException("尚未选择要连接的电脑")
        val channel = "executor:$deviceId"
        ensureConnected(creds)
        val payload = JSONObject()
            .put("type", type)
            .put("args", args)
            .put("commandId", UUID.randomUUID().toString())
        val envelope = ChannelEnvelope.seal(
            payload, channel, creds.encryptionKeys, creds.signingKeys,
            creds.keyVersion, settings.channelDeviceId
        )
        publish(creds, channel, uid, envelope)
    }

    /** 发一条命令并等待 reply（阻塞，调用方应在 IO 线程）。 */
    fun request(
        channel: String,
        type: String,
        args: JSONArray,
        creds: ChannelCredentials = ensureCredentials(),
        userId: String = client.channelUserId() ?: throw IllegalStateException("无法获取当前账号信息")
    ): JSONObject {
        ensureConnected(creds)
        val requestId = UUID.randomUUID().toString()
        val replyChannel = "reply:$requestId#$userId"
        val queue = LinkedBlockingQueue<String>()
        pushQueues[replyChannel] = queue
        strayChannels.clear()
        strayFrames.clear()
        try {
            call(JSONObject().put("subscribe", JSONObject().put("channel", replyChannel)))
            val payload = JSONObject()
                .put("type", type)
                .put("args", args)
                .put("requestId", requestId)
                .put("commandId", requestId)
                .put("replyChannel", replyChannel)
            val envelope = ChannelEnvelope.seal(
                payload, channel, creds.encryptionKeys, creds.signingKeys,
                creds.keyVersion, settings.channelDeviceId
            )
            publish(creds, channel, userId, envelope)
            val raw = queue.poll(REPLY_TIMEOUT_SEC, TimeUnit.SECONDS)
            if (raw == null) {
                // 兜底：频道名不完全匹配但确实收到了本次请求的回包时，按 reply scope 密钥解密。
                val salvaged = strayFrames.firstOrNull { it.contains(requestId) }?.let { line ->
                    runCatching {
                        val env = JSONObject(line).optJSONObject("push")
                            ?.optJSONObject("pub")?.optJSONObject("data")
                        env?.let { ChannelEnvelope.open(it, replyChannel, creds.encryptionKeys, creds.signingKeys) }
                    }.getOrNull()
                }
                if (salvaged != null) return salvaged
                val stray = strayChannels.take(3).joinToString()
                val hint = if (strayChannels.isEmpty()) "无任何推送"
                else "收到 ${strayChannels.size} 个未匹配推送：$stray"
                throw IllegalStateException(
                    "电脑端未响应 · 已发布到 ${channel.substringBefore(':')}:${channel.substringAfter(':').take(8)} · $hint"
                )
            }
            // 连接断开时由 [failAll] 投递错误帧，避免白等满 REPLY_TIMEOUT_SEC。
            if (raw.startsWith("{\"__channelError\"")) {
                throw IllegalStateException(
                    JSONObject(raw).optString("__channelError").ifBlank { "设备通道已断开" }
                )
            }
            val frame = JSONObject(raw)
            val pub = frame.optJSONObject("push")?.optJSONObject("pub") ?: throw IllegalStateException("设备通道回包格式异常")
            val env = pub.optJSONObject("data") ?: throw IllegalStateException("设备通道回包缺少信封")
            return ChannelEnvelope.open(env, replyChannel, creds.encryptionKeys, creds.signingKeys)
        } finally {
            pushQueues.remove(replyChannel)
            strayChannels.clear()
            strayFrames.clear()
        }
    }

    // ---------- 凭证 ----------

    private fun ensureCredentials(): ChannelCredentials {
        credentials?.takeIf { !it.needsRenew() }?.let { return it }
        synchronized(credLock) {
            credentials?.takeIf { !it.needsRenew() }?.let { return it }
            val deviceId = settings.execContext().deviceId
                ?: throw IllegalStateException("尚未选择要连接的电脑")
            val fresh = client.fetchChannelCredentials(listOf("executor:$deviceId"))
                ?: throw IllegalStateException("获取设备通道凭证失败，请检查登录态")
            credentials = fresh
            return fresh
        }
    }

    // ---------- WebSocket / Centrifugo JSON 协议 ----------

    private fun ensureConnected(creds: ChannelCredentials) {
        if (connected && socket != null) return
        synchronized(connectLock) {
            if (connected && socket != null) return
            runCatching { socket?.cancel() }
            socket = null
            connected = false
            val id = ids.incrementAndGet()
            val pending = PendingCall(CountDownLatch(1))
            pendingCalls[id] = pending
            val connectFrame = JSONObject()
                .put("id", id)
                .put("connect", JSONObject()
                    .put("token", creds.connectToken)
                    .put("name", "wear"))
                .toString()
            val request = Request.Builder().url(creds.cfWsUrl).build()
            socket = http.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(connectFrame)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    text.split('\n').forEach { line -> if (line.isNotBlank()) dispatch(webSocket, line) }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    failAll(t.message ?: "设备通道连接失败")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    failAll("设备通道已断开")
                }
            })
            if (!pending.latch.await(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                throw IllegalStateException("设备通道连接超时")
            }
            pendingCalls.remove(id)
            pending.error?.let { throw IllegalStateException(it) }
            connected = true
        }
    }

    private fun dispatch(ws: WebSocket, line: String) {
        val frame = runCatching { JSONObject(line) }.getOrNull() ?: return
        val id = frame.optInt("id", 0)
        if (id > 0) {
            val pending = pendingCalls.remove(id) ?: return
            val error = frame.optJSONObject("error")
            pending.error = error?.optString("message")?.takeIf { it.isNotBlank() }
                ?: error?.optInt("code")?.let { "设备通道错误 code=$it" }
            pending.latch.countDown()
            // connect 回包声明心跳间隔（实测 ping=25 秒），据此主动保活。
            frame.optJSONObject("connect")?.let { startHeartbeat(it.optInt("ping", 25)) }
            return
        }
        val push = frame.optJSONObject("push")
        if (push != null) {
            val channel = push.optString("channel")
            val queue = pushQueues[channel]
            if (queue != null) {
                queue.offer(line)
            } else if (strayFrames.size < MAX_STRAY) {
                strayChannels.add(channel)
                strayFrames.add(line)
            }
            return
        }
        // Centrifugo JSON 协议：空帧是服务端 ping，客户端回空帧；显式 ping 命令回 pong。
        if (frame.length() == 0) runCatching { ws.send("{}") }
        else if (frame.has("ping")) runCatching { ws.send("{\"pong\":{}}") }
    }

    /** 按服务端 connect 回包的 ping 间隔主动发应用层心跳，防止 25 秒后被判离线断开。 */
    private fun startHeartbeat(pingSec: Int) {
        stopHeartbeat()
        val intervalMs = pingSec.coerceIn(5, 60) * 1000L
        heartbeat = Thread {
            while (!Thread.currentThread().isInterrupted && connected) {
                try {
                    Thread.sleep(intervalMs)
                } catch (e: InterruptedException) {
                    break
                }
                val ws = socket ?: break
                if (!ws.send("{}")) break
            }
        }.apply {
            isDaemon = true
            name = "wb-channel-heartbeat"
            start()
        }
    }

    private fun stopHeartbeat() {
        heartbeat?.interrupt()
        heartbeat = null
    }

    private fun failAll(reason: String) {
        connected = false
        socket = null
        stopHeartbeat()
        pendingCalls.values.forEach { it.error = reason; it.latch.countDown() }
        pendingCalls.clear()
        // 正在等 reply 的请求立即失败，不要空等到超时才提示。
        val err = JSONObject().put("__channelError", reason).toString()
        pushQueues.values.forEach { it.offer(err) }
    }

    /** 发一条带 id 的 Centrifugo 命令并等待对应 reply。 */
    private fun call(frame: JSONObject) {
        val ws = socket ?: throw IllegalStateException("设备通道未连接")
        val id = ids.incrementAndGet()
        frame.put("id", id)
        val pending = PendingCall(CountDownLatch(1))
        pendingCalls[id] = pending
        if (!ws.send(frame.toString())) {
            pendingCalls.remove(id)
            throw IllegalStateException("设备通道发送失败")
        }
        if (!pending.latch.await(CALL_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            pendingCalls.remove(id)
            throw IllegalStateException("设备通道命令超时")
        }
        pending.error?.let { throw IllegalStateException(it) }
    }

    // ---------- HTTP publish ----------

    private fun publish(creds: ChannelCredentials, channel: String, userId: String, envelope: JSONObject) {
        val body = JSONObject().put("channel", channel).put("data", envelope).toString()
        val conn = URL(creds.apisixPublishUrl).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT_SEC.toInt() * 1000
            conn.readTimeout = CALL_TIMEOUT_SEC.toInt() * 1000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-Channel", channel)
            conn.setRequestProperty("X-Channel-Scope", channel.substringBefore(':'))
            conn.setRequestProperty("X-User-Id", userId)
            conn.setRequestProperty("Authorization", "Bearer ${creds.publishToken}")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            // Centrifugo 把「频道无人订阅 / 权限不足」放在 HTTP 200 的 error 字段里，
            // 只看状态码会把失败当成发布成功，然后白等到超时。
            val error = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull()
            if (code !in 200..299 || error != null) {
                val reason = error?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: error?.optInt("code")?.let { "code=$it" }
                    ?: text.take(160)
                throw IllegalStateException("设备通道发布失败 HTTP $code $reason")
            }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_SEC = 15L
        const val CALL_TIMEOUT_SEC = 15L
        const val REPLY_TIMEOUT_SEC = 30L
        const val HISTORY_LIMIT = 50
        const val MAX_STRAY = 5
    }
}
