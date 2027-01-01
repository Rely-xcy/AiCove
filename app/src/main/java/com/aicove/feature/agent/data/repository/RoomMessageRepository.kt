package com.aicove.feature.agent.data.repository

import androidx.room.InvalidationTracker
import com.aicove.feature.agent.data.local.dao.AgentMessageDao
import com.aicove.feature.agent.data.local.database.AgentDatabase
import com.aicove.feature.agent.data.local.entity.AgentMessageEntity
import com.aicove.feature.agent.data.local.entity.toEntity
import com.aicove.feature.agent.domain.model.ChatSearchMatch
import com.aicove.feature.agent.domain.model.SessionMessageCount
import com.aicove.feature.agent.domain.model.AgentMessageRecord
import com.aicove.feature.agent.domain.model.AgentMessageUiRow
import com.aicove.feature.agent.domain.model.ScopedChatSearchMatch
import com.aicove.feature.agent.domain.model.SessionStorageUsage
import com.aicove.feature.agent.domain.model.UserMessageAnchor
import com.aicove.feature.agent.domain.repository.MessageRepository
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.callbackFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomMessageRepository @Inject constructor(
    private val dao: AgentMessageDao,
    private val database: AgentDatabase
) : MessageRepository {

    override val messageTableInvalidations: Flow<Unit> = callbackFlow {
        val observer = object : InvalidationTracker.Observer(arrayOf("agent_messages")) {
            override fun onInvalidated(tables: Set<String>) {
                trySend(Unit)
            }
        }
        database.invalidationTracker.addObserver(observer)
        awaitClose { database.invalidationTracker.removeObserver(observer) }
    }

    override suspend fun insert(record: AgentMessageRecord) = dao.insert(record.toEntity())

    override suspend fun insertAll(records: List<AgentMessageRecord>) = dao.insertAll(records.map { it.toEntity() })

    override fun getMessagesBySessionPaged(sessionId: String, limit: Int): Flow<List<AgentMessageUiRow>> =
        dao.getMessagesBySessionPaged(sessionId, limit)

    override suspend fun getMessagesBySessionOnce(sessionId: String): List<AgentMessageRecord> =
        dao.getMessagesBySessionOnce(sessionId).toDomainList()

    override suspend fun getMessageById(id: String): AgentMessageRecord? = dao.getMessageById(id)?.toDomain()

    override suspend fun hasMessages(sessionId: String): Boolean = dao.hasMessages(sessionId)

    override suspend fun getCompactionCandidates(sessionId: String): List<AgentMessageRecord> =
        dao.getCompactionCandidates(sessionId).toDomainList()

    override suspend fun getActiveSummaryContents(): List<String> = dao.getActiveSummaryContents()

    override suspend fun commitCompaction(
        sessionId: String,
        messages: List<AgentMessageRecord>,
        expectedHistory: List<AgentMessageRecord>
    ) = dao.commitCompaction(
        sessionId = sessionId,
        messages = messages.map { it.toEntity() },
        expectedHistory = expectedHistory.map { it.toEntity() }
    )

    override suspend fun rewindConversation(sessionId: String, cutoff: Long) =
        dao.rewindConversation(sessionId, cutoff)

    override suspend fun updateMessageContent(id: String, content: String) = dao.updateMessageContent(id, content)

    override suspend fun clearThinkingSnapshots(ids: List<String>) = dao.clearThinkingSnapshots(ids)

    override suspend fun deleteBySession(sessionId: String) = dao.deleteBySession(sessionId)

    override suspend fun deleteMessageById(id: String) = dao.deleteMessageById(id)

    override suspend fun deleteMessagesAfterTimestamp(sessionId: String, cutoffTimestamp: Long) =
        dao.deleteMessagesAfterTimestamp(sessionId, cutoffTimestamp)

    override suspend fun getMessageIdsAfterTimestamp(sessionId: String, cutoffTimestamp: Long): List<String> =
        dao.getMessageIdsAfterTimestamp(sessionId, cutoffTimestamp)

    override suspend fun markPendingToolsInterrupted(
        toolRole: String,
        pendingPrefix: String,
        interruptedContent: String
    ): Int = dao.markPendingToolsInterrupted(toolRole, pendingPrefix, interruptedContent)

    override suspend fun searchInBackendWorkspaces(
        backendInstanceId: String,
        workspaceIds: List<String>,
        legacyPaths: List<String>,
        escapedQuery: String,
        limit: Int
    ): List<ScopedChatSearchMatch> =
        dao.searchInBackendWorkspaces(backendInstanceId, workspaceIds, legacyPaths, escapedQuery, limit)

    override fun getUserMessageAnchors(sessionId: String): Flow<List<UserMessageAnchor>> =
        dao.getUserMessageAnchors(sessionId)

    override suspend fun countMessagesFromTimestamp(sessionId: String, timestamp: Long): Int =
        dao.countMessagesFromTimestamp(sessionId, timestamp)

    override suspend fun getMessagesPageDescending(
        sessionId: String,
        before: Long?,
        after: Long?,
        limit: Int
    ): List<AgentMessageRecord> = dao.getMessagesPageDescending(sessionId, before, after, limit).toDomainList()

    override suspend fun sessionStorageUsage(limit: Int): List<SessionStorageUsage> =
        dao.sessionStorageUsage(limit)

    override fun getSessionMessageCountsFlow(): Flow<List<SessionMessageCount>> = dao.getSessionMessageCountsFlow()

    override suspend fun searchAllWorkspaces(escapedQuery: String, limit: Int): List<ChatSearchMatch> =
        dao.searchAllWorkspaces(escapedQuery, limit)

    override fun getMessagesBySession(sessionId: String): Flow<List<AgentMessageRecord>> =
        dao.getMessagesBySession(sessionId).map { it.toDomainList() }

    private fun List<AgentMessageEntity>.toDomainList(): List<AgentMessageRecord> =
        map { it.toDomain() }
}
