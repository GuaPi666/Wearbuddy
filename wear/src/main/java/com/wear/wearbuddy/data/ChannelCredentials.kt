package com.wear.wearbuddy.data

import org.json.JSONObject

/**
 * `POST /edge-cloud/credentials` 的响应（channel-sdk 凭证）。
 *
 * 端点与字段由桌面端 `edge-sync` 扩展的 `mapToCredentials` 确认，并经桌面端 wbipc
 * 只读探测实测：手表身份（`clientType=app` + `useDefaultScopes=true` +
 * 显式 `scopes=["executor:<电脑 deviceId>"]`）可拿到目标电脑频道的精确密钥。
 *
 * 密钥以 channel scope 为键（如 `reply:#<uid>`、`executor:<deviceId>`），
 * 按 [ChannelEnvelope.resolveScope] 的规则匹配，不在此处导出或持久化任何密钥原文。
 */
internal data class ChannelCredentials(
    val connectToken: String,
    val publishToken: String,
    val subscriptionTokens: Map<String, String>,
    val encryptionKeys: Map<String, String>,
    val signingKeys: Map<String, String>,
    val apisixPublishUrl: String,
    val cfWsUrl: String,
    val maxPayloadBytes: Int,
    val expiresInSec: Int,
    val renewBeforeSec: Int,
    val heartbeatIntervalMs: Long,
    val keyVersion: Int,
    val serverTimeMs: Long,
    val fetchedAtMs: Long = System.currentTimeMillis()
) {
    /** 提前 renewBefore 秒视为需要续期，避免网关 jwt-auth 直接 401。 */
    fun needsRenew(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs - fetchedAtMs >= (expiresInSec - renewBeforeSec).coerceAtLeast(60) * 1000L

    fun key(channel: String): ChannelEnvelope.Key? =
        ChannelEnvelope.keysFor(encryptionKeys, signingKeys, channel)

    companion object {
        fun parse(data: JSONObject?): ChannelCredentials? {
            if (data == null) return null
            val ws = data.optString("cfWsUrl")
            val publish = data.optString("apisixPublishUrl")
            val connect = data.optString("connectToken")
            val token = data.optString("publishToken")
            if (ws.isBlank() || publish.isBlank() || connect.isBlank() || token.isBlank()) return null
            return ChannelCredentials(
                connectToken = connect,
                publishToken = token,
                subscriptionTokens = stringMap(data.optJSONObject("subscriptionTokens")),
                encryptionKeys = stringMap(data.optJSONObject("encryptionKeys")),
                signingKeys = stringMap(data.optJSONObject("signingKeys")),
                apisixPublishUrl = publish,
                cfWsUrl = ws,
                maxPayloadBytes = data.optInt("maxPayloadBytes", 49152),
                expiresInSec = data.optInt("expiresIn", 1800),
                renewBeforeSec = data.optInt("renewBefore", 120),
                heartbeatIntervalMs = data.optLong("heartbeatIntervalMs", 30_000L),
                keyVersion = data.optInt("keyVersion", 1),
                serverTimeMs = data.optLong("serverTimeMs", 0L)
            )
        }

        private fun stringMap(o: JSONObject?): Map<String, String> {
            if (o == null) return emptyMap()
            val out = LinkedHashMap<String, String>()
            o.keys().forEach { k -> o.optString(k).takeIf { it.isNotBlank() }?.let { out[k] = it } }
            return out
        }
    }
}
