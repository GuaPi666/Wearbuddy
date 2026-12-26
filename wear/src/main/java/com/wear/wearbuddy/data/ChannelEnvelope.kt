package com.wear.wearbuddy.data

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 官方设备通道信封（channel-sdk v1）：AES-GCM-256 加密 + HMAC-SHA256 签名。
 *
 * 规格来自桌面端 `edge-sync/server/index.cjs` 的 `pack` / `seal` / `verifyEnvelopeSignature`：
 *  - `AAD = utf8("msgId|partIndex|partTotal|keyVersion")`
 *  - 32 字节密钥、12 字节 IV、128 位 tag，密文与 tag 分开 base64 存放
 *  - `sig = base64(HMAC-SHA256(signKey, serializeEnvelopeNoSig(env)))`
 *
 * [serializeNoSig] 必须按桌面端 `serializeEnvelopeNoSig` 的**固定字段顺序**拼接，
 * 不能用 `JSONObject.toString()`（org.json 内部是 HashMap，顺序不确定）。
 * 桌面端验签时也是自己按固定顺序重新构造对象，因此发出的 JSON 字段顺序无关紧要。
 */
internal object ChannelEnvelope {
    const val VERSION = 1
    private const val ULID_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val TAG_BITS = 128
    private val random = SecureRandom()

    data class Key(val encryption: ByteArray, val signing: ByteArray)

    /** 从 encryptionKeys / signingKeys 两张表里按 channel 取同一 scope 的密钥（对齐 CredentialManager.lookupKey）。 */
    fun keysFor(encTable: Map<String, String>, sigTable: Map<String, String>, channel: String): Key? {
        val scope = resolveScope(encTable, channel) ?: return null
        val enc = encTable[scope] ?: return null
        val sig = sigTable[scope] ?: resolveScope(sigTable, channel)?.let { sigTable[it] } ?: return null
        return runCatching { Key(b64d(enc), b64d(sig)) }.getOrNull()
    }

    /** 查找顺序与桌面端 `lookupKey` 一致；返回匹配的 scope 名。 */
    fun resolveScope(table: Map<String, String>, channel: String): String? {
        if (table.containsKey(channel)) return channel
        val hash = channel.indexOf('#')
        if (hash > 0) {
            val colon = channel.indexOf(':')
            if (colon in 1 until hash) {
                val reduced = channel.substring(0, colon + 1) + channel.substring(hash)
                if (table.containsKey(reduced)) return reduced
            }
        }
        val lastColon = channel.lastIndexOf(':')
        if (lastColon > 0) {
            val wildcard = channel.substring(0, lastColon + 1) + "*"
            if (table.containsKey(wildcard)) return wildcard
        }
        return null
    }

    /** ULID：10 字符时间 + 16 字符随机，与桌面端 generateULID 同字母表。 */
    fun ulid(nowMs: Long = System.currentTimeMillis(), randomBytes: ByteArray = ByteArray(10).also { random.nextBytes(it) }): String {
        var ts = nowMs
        val head = StringBuilder(10)
        repeat(10) {
            head.insert(0, ULID_ALPHABET[(ts and 31L).toInt()])
            ts = ts ushr 5
        }
        var bits = randomBytes.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
        val tail = StringBuilder(16)
        repeat(16) {
            tail.insert(0, ULID_ALPHABET[(bits and 31L).toInt()])
            bits = bits ushr 5
        }
        return head.toString() + tail
    }

    /**
     * 按固定顺序序列化无签名字段，作为 HMAC 输入。
     * 可选字段（seq / senderDeviceId / eventType / enc）仅在存在时写入。
     */
    fun serializeNoSig(env: JSONObject): ByteArray {
        val sb = StringBuilder(256)
        sb.append('{')
        fun num(key: String, value: Any) {
            if (sb.length > 1) sb.append(',')
            sb.append(JSONObject.quote(key)).append(':').append(value)
        }
        fun str(key: String, value: String) {
            if (sb.length > 1) sb.append(',')
            sb.append(JSONObject.quote(key)).append(':').append(JSONObject.quote(value))
        }
        num("v", env.getInt("v"))
        str("msgId", env.getString("msgId"))
        num("partIndex", env.getInt("partIndex"))
        num("partTotal", env.getInt("partTotal"))
        str("eventId", env.getString("eventId"))
        if (env.has("seq")) num("seq", env.getLong("seq"))
        num("ts", env.getLong("ts"))
        str("iv", env.getString("iv"))
        str("ciphertext", env.getString("ciphertext"))
        str("tag", env.getString("tag"))
        num("keyVersion", env.getInt("keyVersion"))
        if (env.has("senderDeviceId")) str("senderDeviceId", env.getString("senderDeviceId"))
        if (env.has("eventType")) str("eventType", env.getString("eventType"))
        if (env.has("enc")) str("enc", env.getString("enc"))
        sb.append('}')
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    /** 构造单包信封；大于 maxPayloadBytes 的分包由调用方避免（本机命令都很小）。 */
    fun seal(
        payload: JSONObject,
        channel: String,
        encTable: Map<String, String>,
        sigTable: Map<String, String>,
        keyVersion: Int,
        senderDeviceId: String
    ): JSONObject {
        val key = keysFor(encTable, sigTable, channel)
            ?: throw IllegalStateException("设备通道缺少频道密钥：$channel")
        val msgId = ulid()
        val eventId = java.util.UUID.randomUUID().toString()
        val ts = System.currentTimeMillis()
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val aad = "$msgId|0|1|$keyVersion".toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.encryption, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad)
        val out = cipher.doFinal(payload.toString().toByteArray(Charsets.UTF_8))
        val ct = out.copyOfRange(0, out.size - TAG_BYTES)
        val tag = out.copyOfRange(out.size - TAG_BYTES, out.size)
        val env = JSONObject()
            .put("v", VERSION)
            .put("msgId", msgId)
            .put("partIndex", 0)
            .put("partTotal", 1)
            .put("eventId", eventId)
            .put("ts", ts)
            .put("iv", b64e(iv))
            .put("ciphertext", b64e(ct))
            .put("tag", b64e(tag))
            .put("keyVersion", keyVersion)
            .put("senderDeviceId", senderDeviceId)
        env.put("sig", b64e(hmac(key.signing, serializeNoSig(env))))
        return env
    }

    /** 验签 + 解密；返回明文 JSON。不处理多包重组（本机模式下命令与回复均为单包）。 */
    fun open(env: JSONObject, channel: String, encTable: Map<String, String>, sigTable: Map<String, String>): JSONObject {
        val key = keysFor(encTable, sigTable, channel)
            ?: throw IllegalStateException("设备通道缺少频道密钥：$channel")
        val expected = hmac(key.signing, serializeNoSig(env))
        if (!java.security.MessageDigest.isEqual(expected, b64d(env.getString("sig")))) {
            throw IllegalStateException("设备通道回包签名校验失败")
        }
        val aad = "${env.getString("msgId")}|${env.getInt("partIndex")}|${env.getInt("partTotal")}|${env.getInt("keyVersion")}"
            .toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.encryption, "AES"),
            GCMParameterSpec(TAG_BITS, b64d(env.getString("iv"))))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(b64d(env.getString("ciphertext")) + b64d(env.getString("tag")))
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    private fun hmac(key: ByteArray, input: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(input)
    }

    private fun b64e(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun b64d(s: String) = Base64.getDecoder().decode(s)
}
