package com.wear.wearbuddy.data

import org.json.JSONObject

/**
 * 把 `wb:conversations:requestEntries` 的回包投影成手表端 [ChatMessage] 列表。
 *
 * 实测回包形状：
 * ```
 * {"success":true,"channel":"wb:conversations:requestEntries","result":{
 *   "requests":[{"id":...,"timestamp":...,"state":"completed",
 *                "userMessage":{"type":"text","content":[{"type":"text","text":"..."}]},
 *                "assistantMessage":{"type":"text","content":[
 *                    {"type":"text","text":"..."},{"type":"reasoning","text":"..."},
 *                    {"type":"tool","toolName":"Bash","title":"...","summary":"..."}]}}],
 *   "entries":[...],"hasOlder":true,"totalRequests":3,"historyReady":true}}
 * ```
 * `entries` 只是骨架索引（request-message / timeline），实际文本在 `requests` 里，
 * 因此按 request 的 timestamp 顺序展开即可，无需依赖 entries 顺序。
 */
internal object LocalChannelHistory {

    fun parse(reply: JSONObject): List<ChatMessage> {
        val result = reply.optJSONObject("result") ?: return emptyList()
        val requests = result.optJSONArray("requests") ?: return emptyList()
        val rows = (0 until requests.length()).mapNotNull { requests.optJSONObject(it) }
            .sortedBy { it.optLong("timestamp") }
        val out = mutableListOf<ChatMessage>()
        rows.forEach { request ->
            out += contentMessages(request.optJSONObject("userMessage"), ChatRole.USER)
            val assistant = request.optJSONObject("assistantMessage")
            out += contentMessages(assistant, null)
            val error = request.optJSONObject("terminalError")?.optString("message").orEmpty()
            if (error.isNotBlank()) out += ChatMessage(ChatRole.TOOL, "执行失败：$error")
        }
        return mergeAdjacent(out)
    }

    /** role 为 null 时按 content 块类型自动判定（text→助手、reasoning→思考、tool→工具）。 */
    private fun contentMessages(message: JSONObject?, fixedRole: ChatRole?): List<ChatMessage> {
        val content = message?.optJSONArray("content") ?: return emptyList()
        val out = mutableListOf<ChatMessage>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            val type = block.optString("type")
            val text = when {
                type == "tool" -> block.optString("title").ifBlank { block.optString("toolName") }
                    .ifBlank { block.optString("summary") }
                else -> block.optString("text")
            }
            if (text.isBlank()) continue
            val role = fixedRole ?: when (type) {
                "reasoning", "thought" -> ChatRole.THOUGHT
                "tool" -> ChatRole.TOOL
                else -> ChatRole.ASSISTANT
            }
            out += ChatMessage(role, text)
        }
        return out
    }

    /** 同角色相邻块合并，避免手表上一屏被碎块刷满。 */
    private fun mergeAdjacent(rows: List<ChatMessage>): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        rows.forEach { row ->
            val last = out.lastOrNull()
            if (last != null && last.role == row.role && last.attachments.isEmpty()) {
                out[out.lastIndex] = last.copy(text = last.text + "\n" + row.text)
            } else out += row
        }
        return out
    }
}
