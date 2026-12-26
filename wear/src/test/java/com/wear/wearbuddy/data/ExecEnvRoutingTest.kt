package com.wear.wearbuddy.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 云上模式 / 连接电脑（本机模式）路由与设备解析的纯 JVM 验证。 */
class ExecEnvRoutingTest {
    private val baseUrl = "https://www.workbuddy.cn"
    private val account = "13800138000"

    @Test fun `local context carries hostId and cloud context does not`() {
        val cloud = ExecContext(ExecEnv.CLOUD)
        assertFalse(cloud.isLocal)
        assertNull(cloud.hostId)

        val missingDevice = ExecContext(ExecEnv.LOCAL)
        assertFalse(missingDevice.isLocal)
        assertNull(missingDevice.hostId)

        val local = ExecContext(ExecEnv.LOCAL, "dev-abc", "9600X-RTX5060")
        assertTrue(local.isLocal)
        assertEquals("dev-abc", local.hostId)
    }

    @Test fun `conversation list path follows official mobile and web endpoints`() {
        assertEquals(
            "/console/as/conversations/?type=cloud&page=1&size=1",
            WorkBuddyCloudClient.conversationListPath(ExecContext(ExecEnv.CLOUD), 1)
        )
        assertEquals(
            "/v2/as/conversations/?type=local&page=1&size=30",
            WorkBuddyCloudClient.conversationListPath(ExecContext(ExecEnv.LOCAL, "dev-abc"), 30)
        )
        // LOCAL 但缺少 deviceId 时按云端兜底，与 CloudSettings.execContext() 一致。
        assertEquals(
            "/console/as/conversations/?type=cloud&page=1&size=5",
            WorkBuddyCloudClient.conversationListPath(ExecContext(ExecEnv.LOCAL), 5)
        )
    }

    @Test fun `parseDevice reads official online devices payload`() {
        val raw = JSONObject()
            .put("deviceId", "a1b2c3d4")
            .put("displayName", "9600X-RTX5060")
            .put("deviceType", "local")
            .put("onlineFlag", true)
            .put("appVersion", "5.13.2")
            .put("remoteViewFlag", 1)
            .put("lastSeenAtMs", 1766800000000L)
        val device = WorkBuddyCloudClient.parseDevice(raw)
        assertNotNull(device)
        device!!
        assertEquals("a1b2c3d4", device.id)
        assertEquals("9600X-RTX5060", device.displayName)
        assertEquals("9600X-RTX5060", device.label)
        assertTrue(device.isComputer)
        assertTrue(device.online)
        assertEquals("5.13.2", device.appVersion)
        assertEquals(1, device.remoteViewFlag)
        assertEquals(1766800000000L, device.lastSeenAtMs)
    }

    @Test fun `parseDevice rejects blank ids and falls back to id label`() {
        assertNull(WorkBuddyCloudClient.parseDevice(null))
        assertNull(WorkBuddyCloudClient.parseDevice(JSONObject().put("displayName", "no id")))
        val phone = WorkBuddyCloudClient.parseDevice(
            JSONObject().put("device_id", "phone-12345678").put("deviceType", "mobile")
        )!!
        assertFalse(phone.isComputer)
        assertEquals("phone-12", phone.label) // 无名称时取 deviceId 前 8 位
        assertTrue(phone.appVersion.isNullOrBlank())
        assertFalse(phone.online)
    }

    @Test fun `preference scope keeps cloud keys compatible and isolates local devices`() {
        val cloud = ExecContext(ExecEnv.CLOUD)
        val localA = ExecContext(ExecEnv.LOCAL, "pc-A")
        val localB = ExecContext(ExecEnv.LOCAL, "pc-B")

        assertEquals(
            "session_pins:$baseUrl:$account",
            CloudSettings.scopeKey("session_pins", baseUrl, account, cloud)
        )
        assertEquals(
            "session_pins:$baseUrl:$account:local:pc-A",
            CloudSettings.scopeKey("session_pins", baseUrl, account, localA)
        )
        assertEquals(
            "session_pins:$baseUrl:$account:local:pc-B",
            CloudSettings.scopeKey("session_pins", baseUrl, account, localB)
        )
        assertNotEquals(
            CloudSettings.scopeKey("session_pins", baseUrl, account, localA),
            CloudSettings.scopeKey("session_pins", baseUrl, account, localB)
        )
        // LOCAL 但无 deviceId 时必须与云端同 key，避免出现 ":local:" 孤立作用域。
        assertEquals(
            CloudSettings.scopeKey("session_pins", baseUrl, account, cloud),
            CloudSettings.scopeKey("session_pins", baseUrl, account, ExecContext(ExecEnv.LOCAL))
        )
    }
}
