package com.aicove.feature.agent.domain.provider

import com.aicove.feature.agent.domain.model.AgentImage
import com.aicove.feature.agent.domain.tool.ToolCall
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 空流判定：区分「模型确实没内容」与「上游回了个空响应」。
 *
 * 回归的是一次真实故障：中转站回 HTTP 200 但流里一个字都没有，workflow 把它当成正常完成，
 * 整轮静默收尾——界面没有回应、库里也没有痕迹，用户只看到自己那句提问。
 */
class EmptyStreamTest {

    @Test
    fun response_without_content_tools_or_images_is_empty() {
        assertTrue(AIResponse(content = "").isEmptyStream())
    }

    @Test
    fun whitespace_only_content_counts_as_empty() {
        assertTrue(AIResponse(content = "   \n\t ").isEmptyStream())
    }

    @Test
    fun content_makes_it_non_empty() {
        assertFalse(AIResponse(content = "好的").isEmptyStream())
    }

    @Test
    fun tool_calls_make_it_non_empty() {
        val call = ToolCall(id = "t1", name = "bash", arguments = emptyMap())
        assertFalse(AIResponse(content = "", toolCalls = listOf(call)).isEmptyStream())
    }

    @Test
    fun generated_images_make_it_non_empty() {
        val image = AgentImage(mimeType = "image/png", base64Data = "AAAA")
        assertFalse(AIResponse(content = "", images = listOf(image)).isEmptyStream())
    }
}
