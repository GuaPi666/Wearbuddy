package com.wear.wearbuddy.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本机模式历史投影的 JVM 回归测试。fixture 按桌面端
 * `wb:conversations:requestEntries` 实测回包形状脱敏构造（真实样本见
 * docs/local-mode-channel-protocol.md；内容不入库），覆盖 requests 排序、
 * user/assistant/reasoning/tool/terminalError 投影与相邻同角色合并。
 */
class LocalChannelHistoryTest {

    private val reply = JSONObject(
        """
        {
          "success": true,
          "channel": "wb:conversations:requestEntries",
          "result": {
            "requests": [
              {
                "id": "r2", "timestamp": 200, "state": "completed",
                "userMessage": {"type": "text", "content": [{"type": "text", "text": "second"}]},
                "assistantMessage": {"type": "text", "content": [
                  {"type": "reasoning", "text": "thinking"},
                  {"type": "tool", "toolName": "Bash", "title": "run cmd"},
                  {"type": "text", "text": "answer a"},
                  {"type": "text", "text": "answer b"}
                ]},
                "terminalError": {"message": "quota exceeded"}
              },
              {
                "id": "r1", "timestamp": 100, "state": "completed",
                "userMessage": {"type": "text", "content": [{"type": "text", "text": "first"}]},
                "assistantMessage": {"type": "text", "content": [{"type": "text", "text": "reply"}]}
              }
            ],
            "entries": [], "totalRequests": 2, "historyReady": true
          }
        }
        """.trimIndent()
    )

    @Test fun projectsRealReplyShapeInTimestampOrder() {
        val rows = LocalChannelHistory.parse(reply)
        assertEquals(
            listOf(
                ChatRole.USER to "first",
                ChatRole.ASSISTANT to "reply",
                ChatRole.USER to "second",
                ChatRole.THOUGHT to "thinking",
                ChatRole.TOOL to "run cmd",
                ChatRole.ASSISTANT to "answer a\nanswer b",
                ChatRole.TOOL to "执行失败：quota exceeded"
            ),
            rows.map { it.role to it.text }
        )
    }

    @Test fun toleratesMissingResultAndSkipsBlankBlocks() {
        assertTrue(LocalChannelHistory.parse(JSONObject("""{"success":true}""")).isEmpty())
        val sparse = JSONObject(
            """
            {"result": {"requests": [
              {"timestamp": 1, "userMessage": {"content": [{"type": "text", "text": "  "}]},
               "assistantMessage": {"content": [{"type": "tool", "summary": "fallback"},
                                                 {"type": "text", "text": "ok"}]}}
            ]}}
            """.trimIndent()
        )
        assertEquals(
            listOf(ChatRole.TOOL to "fallback", ChatRole.ASSISTANT to "ok"),
            LocalChannelHistory.parse(sparse).map { it.role to it.text }
        )
    }
}
