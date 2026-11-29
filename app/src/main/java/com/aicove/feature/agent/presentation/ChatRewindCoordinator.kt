package com.aicove.feature.agent.presentation

import androidx.room.withTransaction
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.util.FileLogger
import com.aicove.feature.agent.data.local.dao.AgentMessageDao
import com.aicove.feature.agent.data.local.dao.ChatSessionDao
import com.aicove.feature.agent.data.local.dao.CheckpointDao
import com.aicove.feature.agent.data.local.database.AgentDatabase
import com.aicove.feature.agent.domain.checkpoint.CheckpointManager
import com.aicove.feature.agent.domain.checkpoint.CodeRestorePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal class ChatRewindCoordinator(
    private val database: AgentDatabase,
    private val messages: AgentMessageDao,
    private val sessions: ChatSessionDao,
    private val checkpoints: CheckpointDao,
    private val manager: CheckpointManager,
    private val environment: ExecutionEnvironment
) {
    fun observePreview(sessionId: String, messageId: String): Flow<CodeRestorePreview> =
        environment.activeTarget.map { target -> preview(sessionId, messageId, target) }

    suspend fun preview(sessionId: String, messageId: String, target: ActiveExecutionTarget?): CodeRestorePreview =
        manager.previewCodeRestore(sessionId, checkpoints.getCheckpointBySessionAndMessage(sessionId, messageId)?.id, target)

    suspend fun restoreCode(sessionId: String, messageId: String, target: ActiveExecutionTarget?) =
        manager.restoreCodeToCheckpoint(sessionId, checkpoints.getCheckpointBySessionAndMessage(sessionId, messageId)?.id, target)

    // 删除摘要与恢复被它折叠的原文不能拆开，否则模型会永久看不到剩下的原文。
    suspend fun trimHistory(sessionId: String, mutate: suspend () -> Unit): Boolean = try {
        database.withTransaction {
            mutate()
            messages.restoreCompactedRowsAfterRewind(sessionId)
            sessions.updateLastInputTokens(sessionId, 0)
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.w("ChatRewind", "回退未生效，删除与恢复已整体回滚（会话 $sessionId）", e)
        false
    }
}
