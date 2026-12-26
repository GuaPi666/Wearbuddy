package com.wear.wearbuddy.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备通道协议的 JVM 回归测试。ENVELOPE_VECTOR 由桌面端 channel-sdk 同款
 * Python 原型生成（tools/envelope-vector.json），用于确认 Kotlin 实现与官方
 * serializeEnvelopeNoSig / AES-GCM / HMAC 规格逐字节一致。
 */
class ChannelEnvelopeTest {

    private val encTable = mapOf("executor:dev-1" to ENC_KEY, "reply:#uid" to ENC_KEY)
    private val sigTable = mapOf("executor:dev-1" to SIG_KEY, "reply:#uid" to SIG_KEY)

    @Test fun serializeNoSigMatchesOfficialOrder() {
        val env = JSONObject(ENVELOPE_VECTOR)
        assertEquals(SIG_INPUT, String(ChannelEnvelope.serializeNoSig(env), Charsets.UTF_8))
    }

    @Test fun openDecryptsOfficialVector() {
        val plain = ChannelEnvelope.open(JSONObject(ENVELOPE_VECTOR), "executor:dev-1", encTable, sigTable)
        assertEquals("wb:conversations:requestEntries", plain.getString("type"))
        assertEquals("conv-1", plain.getJSONArray("args").getString(0))
        assertEquals("req-1", plain.getString("requestId"))
    }

    @Test fun openRejectsTamperedEnvelope() {
        val env = JSONObject(ENVELOPE_VECTOR).put("ciphertext", "AAAA")
        val e = runCatching { ChannelEnvelope.open(env, "executor:dev-1", encTable, sigTable) }.exceptionOrNull()
        assertTrue(e is IllegalStateException)
    }

    @Test fun sealThenOpenRoundTrips() {
        val payload = JSONObject().put("type", "wb:conversations:sendPrompt")
            .put("args", JSONArray().put("sid").put("hello"))
        val env = ChannelEnvelope.seal(payload, "executor:dev-1", encTable, sigTable, 1, "watch-1")
        assertEquals(1, env.getInt("v"))
        assertEquals(1, env.getInt("partTotal"))
        assertEquals("watch-1", env.getString("senderDeviceId"))
        val plain = ChannelEnvelope.open(env, "executor:dev-1", encTable, sigTable)
        assertEquals("wb:conversations:sendPrompt", plain.getString("type"))
        assertEquals("hello", plain.getJSONArray("args").getString(1))
    }

    @Test fun resolveScopeMatchesSdkLookupOrder() {
        val table = mapOf("reply:#uid" to "r", "executor:*" to "w", "user:uid:devices" to "d")
        assertEquals("reply:#uid", ChannelEnvelope.resolveScope(table, "reply:req-1#uid"))
        assertEquals("executor:*", ChannelEnvelope.resolveScope(table, "executor:dev-9"))
        assertEquals("user:uid:devices", ChannelEnvelope.resolveScope(table, "user:uid:devices"))
        assertEquals(null, ChannelEnvelope.resolveScope(table, "unknown:x"))
        assertNotNull(ChannelEnvelope.keysFor(encTable, sigTable, "reply:req-1#uid"))
    }

    @Test fun credentialsParseAndRenew() {
        val data = JSONObject()
            .put("connectToken", "ct").put("publishToken", "pt")
            .put("cfWsUrl", "wss://example/ws").put("apisixPublishUrl", "https://example/publish")
            .put("encryptionKeys", JSONObject().put("executor:dev-1", ENC_KEY))
            .put("signingKeys", JSONObject().put("executor:dev-1", SIG_KEY))
            .put("keyVersion", 1).put("expiresIn", 1800).put("renewBefore", 120)
        val cred = ChannelCredentials.parse(data)!!
        assertFalse(cred.needsRenew(cred.fetchedAtMs + 60_000L))
        assertTrue(cred.needsRenew(cred.fetchedAtMs + 1_700_000L))
        assertNotNull(cred.key("executor:dev-1"))
    }

    @Test fun historyProjectionKeepsUserAndAssistantText() {
        val reply = JSONObject("""{"success":true,"result":{"requests":[
            {"id":"r2","timestamp":20,"userMessage":{"content":[{"type":"text","text":"second"}]},
             "assistantMessage":{"content":[{"type":"reasoning","text":"think"},{"type":"text","text":"answer"},{"type":"tool","title":"Bash"}]}},
            {"id":"r1","timestamp":10,"userMessage":{"content":[{"type":"text","text":"first"}]},
             "terminalError":{"message":"boom"}}]}}""")
        val rows = LocalChannelHistory.parse(reply)
        assertEquals(ChatRole.USER, rows[0].role)
        assertEquals("first", rows[0].text)
        assertEquals(ChatRole.TOOL, rows[1].role)
        assertTrue(rows[1].text.contains("boom"))
        assertEquals("second", rows[2].text)
        assertEquals(ChatRole.THOUGHT, rows[3].role)
        assertEquals(ChatRole.ASSISTANT, rows[4].role)
        assertEquals("answer", rows[4].text)
        assertEquals(ChatRole.TOOL, rows[5].role)
    }

    private companion object {
        const val ENC_KEY = "S0tLS0tLS0tLS0tLS0tLS0tLS0tLS0tLS0tLS0tLS0s="
        const val SIG_KEY = "U1NTU1NTU1NTU1NTU1NTU1NTU1NTU1NTU1NTU1NTU1M="
        const val SIG_INPUT = """{"v":1,"msgId":"01JTESTTESTTESTTESTTESTTEST","partIndex":0,"partTotal":1,"eventId":"11111111-2222-4333-8444-555555555555","ts":1798311182953,"iv":"SUlJSUlJSUlJSUlJ","ciphertext":"HKsO4IqBLNsyLLL3kx7DW7QUer26LGZtuUlCESbX4KpMw+EVhlTmDvtJvEDa9BRDES2ofbc2m595TWFGpTphFBbo2GuFcte3d6mqaJpJOgpNyER7iHzZEUBrs+A=","tag":"A2UJMlxGheOxfKGK6OTvMQ==","keyVersion":1,"senderDeviceId":"watch-1"}"""
        const val ENVELOPE_VECTOR = """{"v":1,"msgId":"01JTESTTESTTESTTESTTESTTEST","partIndex":0,"partTotal":1,"eventId":"11111111-2222-4333-8444-555555555555","ts":1798311182953,"iv":"SUlJSUlJSUlJSUlJ","ciphertext":"HKsO4IqBLNsyLLL3kx7DW7QUer26LGZtuUlCESbX4KpMw+EVhlTmDvtJvEDa9BRDES2ofbc2m595TWFGpTphFBbo2GuFcte3d6mqaJpJOgpNyER7iHzZEUBrs+A=","tag":"A2UJMlxGheOxfKGK6OTvMQ==","keyVersion":1,"senderDeviceId":"watch-1","sig":"PC8zAq5Kdht35M5AnJON3QsekZsXeAIZ+EsfnTvHNoM="}"""
    }
}
