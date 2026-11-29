package com.aicove.feature.agent.presentation.component

import com.aicove.feature.agent.presentation.AgentUIMessage
import com.aicove.feature.agent.presentation.LLM_FAILURE_TOOL_NAME
import com.aicove.feature.agent.presentation.MessageRole
import com.aicove.feature.agent.presentation.hasRenderableChatContent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型调用失败行（TOOL 角色、无配对 toolCallId）的可见性。
 *
 * 回归的是一次真实故障：调用失败只写内存状态、不落库，重开会话只剩一条孤立提问，
 * 看起来像「问了没人答」。现在失败以 TOOL 行落库，必须在界面上可见，且不能被当成普通工具行折叠。
 */
class LlmFailureRowTest {

    private fun failureRow(content: String = "LLM 调用失败: HTTP 503") = AgentUIMessage(
        id = "f1",
        role = MessageRole.TOOL,
        content = content,
        toolName = LLM_FAILURE_TOOL_NAME,
        isError = true,
        isLlmFailure = true
    )

    @Test
    fun failure_row_is_renderable() {
        assertTrue(failureRow().hasRenderableChatContent())
    }

    @Test
    fun failure_row_is_not_grouped_as_ordinary_tool() {
        // 普通工具行会被折进「N 次工具调用」分组默认收起，失败提示不能跟着藏起来。
        val row = failureRow()
        assertFalse(row.isGroupableToolForTest())
    }

    @Test
    fun failure_row_is_treated_as_system_card_in_turn() {
        // 系统卡片会随轮过程折叠，且不会被选为该轮的「结果」。
        assertTrue(failureRow().isSystemCardInTurnForTest())
    }

    @Test
    fun ordinary_tool_row_stays_groupable() {
        val row = AgentUIMessage(
            id = "t1",
            role = MessageRole.TOOL,
            content = "ok",
            toolName = "bash"
        )
        assertTrue(row.isGroupableToolForTest())
        assertFalse(row.isSystemCardInTurnForTest())
    }
}
