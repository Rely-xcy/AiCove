package com.aicove.feature.agent.domain.workflow

import com.aicove.feature.agent.domain.model.AgentImage
import com.aicove.feature.agent.domain.memory.MemoryExtractor
import com.aicove.feature.agent.domain.model.AgentMessage
import com.aicove.feature.agent.domain.model.AgentMessageRecord
import com.aicove.feature.agent.domain.model.MessageRole
import com.aicove.feature.agent.domain.preferences.AgentRuntimeSettings
import com.aicove.feature.agent.domain.prompt.SystemPromptProvider
import com.aicove.feature.agent.domain.provider.AIProvider
import com.aicove.feature.agent.domain.provider.AIResponse
import com.aicove.feature.agent.domain.provider.ModelMetadataSource
import com.aicove.feature.agent.domain.repository.LlmCallRecordRepository
import com.aicove.feature.agent.domain.repository.MessageRepository
import com.aicove.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicove.feature.agent.domain.tool.ToolCall
import com.aicove.feature.agent.domain.provider.model.ModelMetadata
import com.aicove.feature.agent.domain.workflow.LlmCallStats
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ContextCompactorTest {
    private val messages = mockk<MessageRepository>(relaxed = true)
    private val records = mockk<LlmCallRecordRepository>(relaxed = true)
    private val metadata = mockk<ModelMetadataSource>()
    private val prompts = mockk<SystemPromptProvider>()
    private val settings = mockk<AgentRuntimeSettings>()
    private val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
    private val provider = mockk<AIProvider>(relaxed = true)
    private val archive = mockk<CompactedHistoryArchive>(relaxed = true)
    private val memoryExtractor = mockk<MemoryExtractor>(relaxed = true)
    private val compactor = ContextCompactor(messages, metadata, prompts, records, settings, persistence, archive, memoryExtractor)

    private fun prepare(context: Int = 16_000) {
        every { provider.providerId } returns "provider"
        every { provider.model } returns "summary"
        every { provider.maxOutputTokens } returns 8_000
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(id = "summary", contextTokens = context)
        coEvery { settings.compactionThresholdPercent() } returns 90
        every { prompts.resolvePrompt(any()) } returns "{{INSTRUCTION}}"
        coEvery { provider.complete(any(), any(), any(), any()) } returns AIResponse("Concise handoff", stopReason = "stop")
    }

    private fun history(size: Int = 20_000): List<AgentMessage> = listOf(
        AgentMessage.UserMessage(id = "old", content = "汉".repeat(size)),
        AgentMessage.AssistantMessage(id = "answer", content = "done"),
        AgentMessage.UserMessage(id = "goal", content = "continue the task")
    )

    @Test
    fun projectionUsesModelResultAndPreservesBothEnds() {
        val message = AgentMessage.ToolResultMessage(id = "call", toolName = "read", result = "not sent to model",
            modelResult = "BEGIN" + "x".repeat(3_000) + "END")
        val text = CompactionText.project(message)
        assertTrue(text.contains("BEGIN"))
        assertTrue(text.endsWith("END"))
        assertFalse(text.contains("not sent to model"))
        assertEquals(3_008, message.modelResult!!.length)
    }

    @Test
    fun projectionRemovesMediaAndProtocolThinkingForEveryRole() {
        val image = AgentImage("image/png", "secret-media")
        val messages = listOf(
            AgentMessage.UserMessage(content = "data:image/png;base64,c2VjcmV0", images = listOf(image)),
            AgentMessage.AssistantMessage(content = "answer", reasoning = "private-thinking", signature = "signature",
                thinkingBlocksJson = "snapshot", images = listOf(image)),
            AgentMessage.ToolResultMessage(toolName = "image", result = "{\"images\":[{\"base64Data\":\"secret-media\"}],\"value\":\"kept\"}", images = listOf(image))
        )
        val text = messages.joinToString { CompactionText.project(it) }
        assertFalse(text.contains("secret-media"))
        assertFalse(text.contains("c2VjcmV0"))
        assertFalse(text.contains("private-thinking"))
        assertFalse(text.contains("signature"))
        assertFalse(text.contains("snapshot"))
        assertTrue(text.contains("kept"))
    }

    @Test
    fun splitKeepsAllToolResultsWithAssistant() {
        val messages = listOf(
            AgentMessage.UserMessage(content = "goal"),
            AgentMessage.AssistantMessage(content = "", toolCalls = listOf(ToolCall("one", "read", emptyMap()), ToolCall("two", "read", emptyMap()))),
            AgentMessage.ToolResultMessage(id = "one", toolName = "read", result = "one"),
            AgentMessage.ToolResultMessage(id = "two", toolName = "read", result = "two")
        )
        assertEquals(1, CompactionText.adjustSplitIndex(messages, 3))
        assertEquals(2, CompactionText.units(messages).size)
    }

    @Test
    fun splitDoesNotSeparatePreviousSummaryPair() {
        val messages = listOf(
            AgentMessage.UserMessage(content = com.aicove.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER),
            AgentMessage.AssistantMessage(content = "summary"),
            AgentMessage.UserMessage(content = "continue")
        )
        assertEquals(0, CompactionText.adjustSplitIndex(messages, 1))
    }

    @Test
    fun cursorNeverDiscardsOversizedOrLeadingAssistantMaterial() {
        val source = "汉".repeat(1_000)
        val cursor = CompactionText.Cursor(listOf(source, "LAST"))
        val chunks = mutableListOf<String>()
        repeat(32) { if (!cursor.finished) chunks.add(cursor.next(100)) }
        assertTrue(cursor.finished)
        assertEquals(1_000, chunks.sumOf { chunk -> chunk.count { it == '汉' } })
        assertTrue(chunks.last().contains("LAST"))
        assertTrue(chunks.all { CompactionText.tokens(it) <= 100 })
        assertTrue(CompactionText.units(listOf(AgentMessage.AssistantMessage(content = "leading"))).single().contains("leading"))
    }

    @Test
    fun cursorIncrementalBudgetMatchesWholeTextCounting() {
        val units = List(120) { index -> if (index % 2 == 0) "ascii-$index" else "混合-$index" }
        val cursor = CompactionText.Cursor(units)
        val chunks = mutableListOf<String>()
        while (!cursor.finished) chunks.add(cursor.next(160))
        assertTrue(chunks.all { CompactionText.tokens(it) <= 160 })
        assertEquals(units.size, chunks.sumOf { chunk -> Regex("\\[history-unit ").findAll(chunk).count() })
        units.forEach { unit -> assertTrue(chunks.any { it.contains("\n$unit\n") }) }
    }

    @Test
    fun multipleBlocksFusePreviousSummaryAndRetainLatestGoal() = runTest {
        prepare()
        val requests = mutableListOf<List<AgentMessage>>()
        coEvery { provider.complete(any(), capture(requests), any(), any()) } returns AIResponse("Concise handoff", stopReason = "stop")
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertTrue(result.compacted)
        assertTrue(requests.size > 1)
        assertTrue((requests[1].single() as AgentMessage.UserMessage).content.contains("<previous-summary>\nConcise handoff"))
        assertTrue(requests.flatten().all { it is AgentMessage.UserMessage })
        assertSame(original.last(), result.messages.last())
        coVerify { provider.maxOutputTokens = 8_000 }
        coVerify(exactly = requests.size) { records.record(any(), any()) }
    }

    @Test
    fun currentUsageTriggersBeforeSending() = runTest {
        prepare()
        val original = history(100)
        assertFalse(compactor.compactIfNeeded(original, provider).compacted)
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any()) }
        val events = mutableListOf<AgentEvent>()
        compactor.compactIfNeeded(original, provider, currentInputTokens = 99_999, onEvent = { events.add(it) })
        assertTrue(events.any { it is AgentEvent.CompactionStarted })
    }

    @Test
    fun skipsWhenFixedOverheadMakesCompactionUseless() = runTest {
        prepare(30_000)
        // 预算 27k、触发线 90% = 24.3k：系统提示词估算 ~25k，历史再怎么压也降不到触发线以下。
        val original = history()
        val events = mutableListOf<AgentEvent>()
        val result = compactor.compactIfNeeded(original, provider, systemPrompt = "汉".repeat(25_000),
            currentInputTokens = 25_000, onEvent = { events.add(it) })
        assertFalse(result.compacted)
        assertTrue(events.none { it is AgentEvent.CompactionStarted })
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any()) }
    }

    @Test
    fun invalidResponsesDoNotCommitAndCountFailedCalls() = runTest {
        prepare()
        for (response in listOf(AIResponse(""), AIResponse("partial", stopReason = "length"), AIResponse("blocked", stopReason = "refusal"))) {
            coEvery { provider.complete(any(), any(), any(), any()) } returns response
            val original = history()
            val result = compactor.compactIfNeeded(original, provider, force = true)
            assertFalse(result.compacted)
            assertSame(original, result.messages)
        }
        coVerify(exactly = 3) { records.record(any(), match { it.status == "error" }) }
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any()) }
    }

    @Test
    fun missingUsageFallsBackToLocalEstimate() = runTest {
        prepare()
        val inserted = mutableListOf<LlmCallStats>()
        coEvery { records.record(any(), capture(inserted)) } returns Unit
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        assertTrue(inserted.isNotEmpty())
        assertTrue(inserted.all { it.tokensEstimated })
        assertTrue(inserted.all { it.inputTokens > 0 && it.outputTokens > 0 })
    }

    @Test
    fun blockLimitReturnsOriginalWithoutCommitting() = runTest {
        prepare(2_000)
        val original = history(100_000)
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
        coVerify(atMost = 32) { provider.complete(any(), any(), any(), any()) }
        coVerify(exactly = 0) { messages.commitCompaction(any(), any(), any()) }
    }

    @Test
    fun missingPersistedAnchorFailsBeforeSummaryCall() = runTest {
        prepare()
        coEvery { messages.getCompactionCandidates("session") } returns emptyList()
        val original = history()
        assertSame(original, compactor.compactIfNeeded(original, provider, sessionId = "session", force = true).messages)
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any()) }
    }

    @Test
    fun commitUsesHeadIdsAndCompactionTriggerTimestamp() = runTest {
        prepare()
        every { persistence.nextTimestamp() } returnsMany listOf(300L, 301L)
        val expectedHistory = listOf(
            AgentMessageRecord(id = "old", sessionId = "session", role = MessageRole.USER, content = "history", timestamp = 50),
            AgentMessageRecord(id = "answer", sessionId = "session", role = MessageRole.ASSISTANT, content = "done", timestamp = 200),
            AgentMessageRecord(id = "goal", sessionId = "session", role = MessageRole.USER, content = "goal", timestamp = 250)
        )
        coEvery { messages.getCompactionCandidates("session") } returns expectedHistory
        val result = compactor.compactIfNeeded(history(), provider, sessionId = "session", force = true)
        assertTrue(result.compacted)
        coVerify(exactly = 1) {
            messages.commitCompaction(
                "session",
                match { rows ->
                    rows.map { row -> row.timestamp } == listOf(300L, 301L) &&
                        rows.first().isCompactionMarker &&
                        rows.last().isContextSummary &&
                        rows.last().foldsUpToTimestamp == 50L
                },
                expectedHistory
            )
        }
        coVerify(exactly = 1) { persistence.invalidateHistory("session") }
    }

    @Test
    fun adjustedEmptyHeadFailsWithoutCallingModel() = runTest {
        prepare()
        val original = listOf(
            AgentMessage.AssistantMessage(id = "assistant", content = "", toolCalls = listOf(ToolCall("call", "read", emptyMap()))),
            AgentMessage.ToolResultMessage(id = "call", toolName = "read", result = "result")
        )
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
        coVerify(exactly = 0) { provider.complete(any(), any(), any(), any()) }
    }

    @Test
    fun mainSystemBudgetIsIncludedInFinalValidation() = runTest {
        prepare()
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, force = true, systemPrompt = "汉".repeat(20_000))
        assertFalse(result.compacted)
        assertSame(original, result.messages)
    }

    @Test
    fun transactionFailureReturnsOriginal() = runTest {
        prepare()
        coEvery { messages.getCompactionCandidates("session") } returns listOf(
            AgentMessageRecord(id = "old", sessionId = "session", role = MessageRole.USER, content = "history", timestamp = 50),
            AgentMessageRecord(id = "goal", sessionId = "session", role = MessageRole.USER, content = "goal", timestamp = 100)
        )
        coEvery { messages.commitCompaction(any(), any(), any()) } throws IllegalStateException("transaction failed")
        val original = history()
        val result = compactor.compactIfNeeded(original, provider, sessionId = "session", force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
        coVerify(exactly = 1) { messages.commitCompaction(any(), any(), any()) }
        coVerify(exactly = 0) { persistence.invalidateHistory(any()) }
    }

    @Test
    fun cancellationPropagatesAndRecordsFailure() = runTest {
        prepare()
        coEvery { provider.complete(any(), any(), any(), any()) } throws CancellationException("cancelled")
        try {
            compactor.compactIfNeeded(history(), provider, force = true)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            coVerify(exactly = 1) { records.record(any(), match { it.status == "error" }) }
            coVerify { provider.maxOutputTokens = 8_000 }
        }
    }

    @Test
    fun oversizedTailFailsWithoutReplacingHistory() = runTest {
        prepare()
        val original = history() + AgentMessage.UserMessage(id = "huge-tail", content = "汉".repeat(30_000))
        val result = compactor.compactIfNeeded(original, provider, force = true)
        assertFalse(result.compacted)
        assertSame(original, result.messages)
    }

    @Test
    fun enforceWindowLimitTruncatesOldestMessagesFirst() {
        val huge = AgentMessage.ToolResultMessage(
            id = "call",
            toolName = "Bash",
            result = "x".repeat(200_000)
        )
        val messages = listOf(
            AgentMessage.UserMessage(id = "old", content = "汉".repeat(40_000)),
            huge,
            AgentMessage.UserMessage(id = "new", content = "short")
        )
        // 预算远小于当前估算：应当截断，且最后一条短消息原样保留
        val budget = 5_000
        val trimmed = compactor.enforceWindowLimit(messages, budget)
        assertNotSame(messages, trimmed)
        assertEquals(3, trimmed.size)
        assertEquals("short", (trimmed.last() as AgentMessage.UserMessage).content)
        val trimmedTokens = trimmed.sumOf { ContextTokenEstimator.estimate(it).toLong() }
        val originalTokens = messages.sumOf { ContextTokenEstimator.estimate(it).toLong() }
        assertTrue(trimmedTokens < originalTokens)
        // 不动输入本身
        assertEquals(40_000, (messages.first() as AgentMessage.UserMessage).content.length)
    }

    @Test
    fun enforceWindowLimitIsNoOpWhenWithinBudget() {
        val messages = listOf(AgentMessage.UserMessage(id = "a", content = "hi"))
        assertSame(messages, compactor.enforceWindowLimit(messages, 100_000))
    }

    @Test
    fun failedCompactionIsSuppressedUntilContextGrows() = runTest {
        prepare()
        val original = history()
        val events = mutableListOf<AgentEvent>()
        // 第一次：会话锚点缺失（relaxed dao 返回空表）→ 压缩失败并记下位点
        compactor.compactIfNeeded(
            original, provider, sessionId = "session-x", currentInputTokens = 99_999,
            onEvent = { events.add(it) }
        )
        assertTrue(events.any { it is AgentEvent.CompactionFailed })
        val firstRound = events.size
        // 同一量级再调：被抑制，不再发起任何压缩事件
        compactor.compactIfNeeded(
            original, provider, sessionId = "session-x", currentInputTokens = 99_999,
            onEvent = { events.add(it) }
        )
        assertEquals(firstRound, events.size)
        // 上下文再长出来（+5% 以上）→ 解除抑制，再试一次
        compactor.compactIfNeeded(
            original, provider, sessionId = "session-x", currentInputTokens = 110_000,
            onEvent = { events.add(it) }
        )
        assertTrue(events.size > firstRound)
    }

    @Test
    fun compactionExtractsMemoriesFromFoldedHistory() = runTest {
        prepare()
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
        coVerify(exactly = 1) { memoryExtractor.extract(any(), any()) }
    }

    @Test
    fun memoryExtractionFailureDoesNotBlockCompaction() = runTest {
        prepare()
        coEvery { memoryExtractor.extract(any(), any()) } throws IllegalStateException("memory failed")
        val result = compactor.compactIfNeeded(history(), provider, force = true)
        assertTrue(result.compacted)
    }

    @Test
    fun toolResultMatchesPersistedRowIdInsteadOfToolCallId() = runTest {
        prepare()
        every { persistence.nextTimestamp() } returnsMany listOf(300L, 301L)
        val expectedHistory = listOf(
            AgentMessageRecord(id = "u0", sessionId = "session", role = MessageRole.USER, content = "u0", timestamp = 50),
            AgentMessageRecord(id = "tool_call1", sessionId = "session", role = MessageRole.TOOL, content = "result", timestamp = 60,
                toolCallId = "call1", toolName = "read"),
            AgentMessageRecord(id = "big", sessionId = "session", role = MessageRole.USER, content = "history", timestamp = 100),
            AgentMessageRecord(id = "a", sessionId = "session", role = MessageRole.ASSISTANT, content = "a", timestamp = 200),
            AgentMessageRecord(id = "b", sessionId = "session", role = MessageRole.USER, content = "b", timestamp = 250)
        )
        coEvery { messages.getCompactionCandidates("session") } returns expectedHistory
        val original = listOf(
            AgentMessage.UserMessage(id = "u0", content = "u0"),
            AgentMessage.ToolResultMessage(id = "call1", messageId = "tool_call1", toolName = "read", result = "result"),
            AgentMessage.UserMessage(id = "big", content = "汉".repeat(3_000)),
            AgentMessage.AssistantMessage(id = "a", content = "a"),
            AgentMessage.UserMessage(id = "b", content = "b")
        )

        val result = compactor.compactIfNeeded(original, provider, sessionId = "session", force = true)

        assertTrue(result.compacted)
        coVerify(exactly = 1) {
            messages.commitCompaction(
                "session",
                match { rows ->
                    rows.map { row -> row.timestamp } == listOf(300L, 301L) &&
                        rows.first().isCompactionMarker &&
                        rows.last().isContextSummary &&
                        rows.last().foldsUpToTimestamp == 100L
                },
                expectedHistory
            )
        }
    }
}
