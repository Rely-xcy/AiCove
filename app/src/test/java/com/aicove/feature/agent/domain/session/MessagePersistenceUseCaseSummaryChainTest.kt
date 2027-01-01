package com.aicove.feature.agent.domain.session

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicove.feature.agent.data.local.database.AgentDatabase
import com.aicove.feature.agent.data.local.entity.AgentMessageEntity
import com.aicove.feature.agent.data.repository.RoomMessageRepository
import com.aicove.feature.agent.domain.model.AgentMessage
import com.aicove.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.aicove.feature.agent.domain.model.id
import com.aicove.feature.plugin.runtime.PluginObservationEvents
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 链式摘要回放：未淘汰的摘要块全部按序前置，原文窗口按最大 foldsUpToTimestamp 裁剪；
 * 旧单块（边界 0）只取最新一对且不抬边界。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class MessagePersistenceUseCaseSummaryChainTest {

    private lateinit var db: AgentDatabase
    private lateinit var useCase: MessagePersistenceUseCase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AgentDatabase::class.java
        ).allowMainThreadQueries().build()
        useCase = MessagePersistenceUseCase(RoomMessageRepository(db.agentMessageDao(), db), PluginObservationEvents { null })
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun replaysAllChainBlocksAndCropsHistoryAtLatestBoundary() = runTest {
        val dao = db.agentMessageDao()
        dao.insertAll(
            listOf(
                user("u0", 50, "最早的话"),
                marker("m1", 100),
                summary("s1", 101, "旧摘要", foldsUpTo = 60),
                user("u1", 150, "中间的话"),
                marker("m2", 200),
                summary("s2", 201, "新摘要", foldsUpTo = 160),
                user("u2", 300, "最新的话")
            )
        )

        val history = useCase.buildHistory(SESSION, NO_PENDING_MARKER)

        assertEquals(
            listOf(CONTEXT_COMPACTION_MARKER, "旧摘要", CONTEXT_COMPACTION_MARKER, "新摘要", "最新的话"),
            history.map { it.text() }
        )
        val rows = dao.getMessagesBySessionOnce(SESSION)
        assertFalse("链式摘要不标 isCompacted", rows.any { it.isCompacted })
    }

    @Test
    fun legacyZeroBoundaryBlockReplaysLatestPairOnlyWithoutCropping() = runTest {
        val dao = db.agentMessageDao()
        dao.insertAll(
            listOf(
                user("u0", 50, "早已折叠的话").copy(isCompacted = true),
                marker("m1", 100),
                summary("s1", 101, "旧摘要", foldsUpTo = 0),
                user("u1", 150, "中间的话"),
                marker("m2", 200),
                summary("s2", 201, "新摘要", foldsUpTo = 0),
                user("u2", 300, "最新的话")
            )
        )

        val history = useCase.buildHistory(SESSION, NO_PENDING_MARKER)

        assertEquals(
            listOf(CONTEXT_COMPACTION_MARKER, "新摘要", "中间的话", "最新的话"),
            history.map { it.text() }
        )
    }

    @Test
    fun legacyBlockComesBeforeModernBlocks() = runTest {
        val dao = db.agentMessageDao()
        dao.insertAll(
            listOf(
                marker("m1", 100),
                summary("s1", 101, "旧摘要", foldsUpTo = 0),
                user("u1", 150, "中间的话"),
                marker("m2", 200),
                summary("s2", 201, "新摘要", foldsUpTo = 160),
                user("u2", 300, "最新的话")
            )
        )

        val history = useCase.buildHistory(SESSION, NO_PENDING_MARKER)

        assertEquals(
            listOf(CONTEXT_COMPACTION_MARKER, "旧摘要", CONTEXT_COMPACTION_MARKER, "新摘要", "最新的话"),
            history.map { it.text() }
        )
    }

    @Test
    fun synthesizesMarkerWhenSummaryHasNoPairedMarker() = runTest {
        val dao = db.agentMessageDao()
        dao.insertAll(
            listOf(
                marker("m1", 100, compacted = true),
                summary("s1", 101, "摘要", foldsUpTo = 150),
                user("u1", 200, "最新的话")
            )
        )

        val history = useCase.buildHistory(SESSION, NO_PENDING_MARKER)

        assertEquals(
            listOf(CONTEXT_COMPACTION_MARKER, "摘要", "最新的话"),
            history.map { it.text() }
        )
        assertEquals("", history.first().id)
    }

    @Test
    fun outOfRangeBoundaryIsClampedToLatestNormalTimestamp() = runTest {
        val dao = db.agentMessageDao()
        dao.insertAll(
            listOf(
                marker("m1", 100),
                summary("s1", 101, "摘要", foldsUpTo = 999),
                user("u1", 200, "最新的话")
            )
        )

        val history = useCase.buildHistory(SESSION, NO_PENDING_MARKER)

        assertEquals(
            listOf(CONTEXT_COMPACTION_MARKER, "摘要", "最新的话"),
            history.map { it.text() }
        )
    }

    private fun AgentMessage.text(): String = when (this) {
        is AgentMessage.UserMessage -> content
        is AgentMessage.AssistantMessage -> content
        is AgentMessage.ToolResultMessage -> result
    }

    private fun user(id: String, timestamp: Long, content: String) = AgentMessageEntity(
        id = id, sessionId = SESSION, role = "USER", content = content, timestamp = timestamp
    )

    private fun marker(id: String, timestamp: Long, compacted: Boolean = false) = AgentMessageEntity(
        id = id, sessionId = SESSION, role = "USER", content = CONTEXT_COMPACTION_MARKER,
        timestamp = timestamp, isCompactionMarker = true, isCompacted = compacted
    )

    private fun summary(id: String, timestamp: Long, content: String, foldsUpTo: Long) = AgentMessageEntity(
        id = id, sessionId = SESSION, role = "ASSISTANT", content = content,
        timestamp = timestamp, isContextSummary = true, foldsUpToTimestamp = foldsUpTo
    )

    private companion object {
        const val SESSION = "session-chain"
        const val NO_PENDING_MARKER = "__no_pending_tool__"
    }
}
