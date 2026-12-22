package com.aicove.feature.agent.domain.memory

import com.aicove.feature.agent.domain.model.AgentMessage
import io.mockk.every
import io.mockk.isNull
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 折叠前记忆抽取：
 *
 * - 从对话里解析三标签格式，写入全局记忆；
 * - 同一段里多次出现 name: 时以空行分隔；
 * - 没有可记内容、或模型返回空时返回 0；
 * - 抽取失败不影响调用方（由调用方兜底）。
 */
class MemoryExtractorTest {

    private val repository = mockk<MemoryRepository>(relaxed = true)
    private val extractor = MemoryExtractor(repository)

    @Test
    fun `标签格式解析两条记忆并写入全局`() = runTest {
        every { repository.listMemories(isNull()) } returns emptyList()
        every {
            repository.saveMemory(any(), any(), any(), any(), isNull())
        } returns true
        val output = """
            name: concise-replies
            description: 用户偏好简洁回复
            content: 不要客套话

            name: chinese-replies
            description: 用户偏好中文
            content: 用中文回复
        """.trimIndent()

        val written = extractor.extract(listOf(AgentMessage.UserMessage(content = "记住：我只要中文"))) { output }

        assertEquals(2, written)
        verify(exactly = 2) { repository.saveMemory(any(), any(), any(), MemoryScope.GLOBAL, isNull()) }
    }

    @Test
    fun `模型返回空时不计写入`() = runTest {
        every { repository.listMemories(isNull()) } returns emptyList()

        val written = extractor.extract(listOf(AgentMessage.UserMessage(content = "hi"))) { "" }

        assertEquals(0, written)
    }

    @Test
    fun `空历史直接返回零不调用模型`() = runTest {
        var called = false
        val written = extractor.extract(emptyList()) { called = true; "name: x\ncontent: y" }

        assertEquals(0, written)
        assertEquals(false, called)
    }

    @Test
    fun `解析容忍项目符号代码块与中英文冒号`() {
        val raw = """
            - name: build-env
            - description：构建环境
            - content: 使用 PRoot 容器
            ```
            name: next-one
            content: 第二条
            ```
        """.trimIndent()

        val entries = extractor.parseEntries(raw)

        assertEquals(listOf("build-env", "next-one"), entries.map { it.name })
        assertEquals("构建环境", entries[0].description)
        assertEquals("使用 PRoot 容器", entries[0].content)
    }
}
