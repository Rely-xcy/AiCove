package com.aicove.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.feature.agent.data.local.entity.ChatSessionEntity
import com.aicove.feature.agent.data.local.entity.SubagentExecutionLease
import com.aicove.feature.agent.data.local.entity.SubagentRunEntity
import com.aicove.feature.agent.data.local.entity.SubagentRunStatus
import com.aicove.feature.agent.data.local.entity.SubagentRunTerminationReason

@Dao
abstract class SubagentRunDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertSession(session: ChatSessionEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertRun(run: SubagentRunEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertRun(run: SubagentRunEntity)

    @Update
    protected abstract suspend fun updateRun(run: SubagentRunEntity)

    @Query("SELECT * FROM subagent_runs WHERE subSessionId = :subSessionId")
    abstract suspend fun getBySubSessionId(subSessionId: String): SubagentRunEntity?

    @Query("SELECT * FROM subagent_runs WHERE parentSessionId = :parentSessionId")
    abstract suspend fun getByParentSessionId(parentSessionId: String): List<SubagentRunEntity>

    @Query("SELECT * FROM subagent_runs WHERE status = 'QUEUED' ORDER BY startedAt")
    abstract suspend fun getQueuedRuns(): List<SubagentRunEntity>

    @Query("SELECT * FROM subagent_runs WHERE status = 'RUNNING'")
    abstract suspend fun getRunningRuns(): List<SubagentRunEntity>

    @Transaction
    open suspend fun createQueuedRun(session: ChatSessionEntity, run: SubagentRunEntity) {
        require(session.id == run.subSessionId && session.parentId == run.parentSessionId)
        require(run.status == SubagentRunStatus.QUEUED.name)
        require(!run.pendingExecutionTargetKey.isNullOrBlank() && !run.pendingExecutionLease.isNullOrBlank())
        insertSession(session)
        insertRun(run)
    }

    @Query("""UPDATE subagent_runs SET pendingExecutionLease = :lease
        WHERE subSessionId = :id AND status = 'QUEUED' AND pendingExecutionTargetKey = :key
        AND pendingExecutionLease = :previousLease""")
    protected abstract suspend fun rebindQueuedRow(id: String, key: String, previousLease: String, lease: String): Int

    @Transaction
    open suspend fun recoverQueuedLease(id: String, target: ActiveExecutionTarget, previousLease: String): Boolean =
        SubagentExecutionLease.fromPreviousProcess(previousLease) &&
            rebindQueuedRow(id, target.identity.key, previousLease, SubagentExecutionLease.of(target)) == 1

    @Query("""UPDATE subagent_runs SET status = 'RUNNING', startedAt = :updatedAt, updatedAt = :updatedAt,
        terminationReason = NULL, claimedPrompt = initialPrompt, initialPrompt = NULL,
        executionTargetKey = pendingExecutionTargetKey, executionLease = pendingExecutionLease,
        pendingExecutionTargetKey = NULL, pendingExecutionLease = NULL
        WHERE subSessionId = :id AND parentSessionId = :parent AND status = 'QUEUED'
        AND pendingExecutionTargetKey = :key AND pendingExecutionLease = :lease
        AND initialPrompt IS NOT NULL AND trim(initialPrompt) != ''""")
    protected abstract suspend fun claimQueuedRow(id: String, parent: String, key: String, lease: String, updatedAt: Long): Int

    @Transaction
    open suspend fun claimQueuedPrompt(target: ActiveExecutionTarget, parent: String, id: String, updatedAt: Long): String? {
        if (claimQueuedRow(id, parent, target.identity.key, SubagentExecutionLease.of(target), updatedAt) != 1) return null
        return getBySubSessionId(id)?.claimedPrompt
    }

    @Query("""UPDATE subagent_runs SET claimedPrompt = NULL, updatedAt = :updatedAt
        WHERE subSessionId = :id AND status = 'RUNNING' AND claimedPrompt = :prompt
        AND executionTargetKey = :key AND executionLease = :lease""")
    abstract suspend fun clearClaimedPrompt(key: String, lease: String, id: String, prompt: String, updatedAt: Long = System.currentTimeMillis()): Int

    @Transaction
    open suspend fun resumeFailedRunWithExplicitMessage(
        target: ActiveExecutionTarget, subSessionId: String, parentSessionId: String, prompt: String, now: Long
    ): String? {
        val row = getBySubSessionId(subSessionId) ?: return null
        if (row.parentSessionId != parentSessionId || !row.acceptsCommandFrom(target)) return null
        val lease = SubagentExecutionLease.of(target)
        val running = row.status == SubagentRunStatus.RUNNING.name
        val pending = row.initialPrompt?.takeIf { it.isNotBlank() }
        if (pending != null) {
            if (row.pendingExecutionTargetKey != target.identity.key) return null
            val explicitRecovery = row.status in setOf(SubagentRunStatus.FAILED.name, SubagentRunStatus.INTERRUPTED.name) &&
                SubagentExecutionLease.fromPreviousProcess(row.pendingExecutionLease)
            if (row.pendingExecutionLease != lease && !explicitRecovery) return null
        }
        val status = if (running) SubagentRunStatus.RUNNING.name else SubagentRunStatus.QUEUED.name
        updateRun(row.copy(
            status = status,
            startedAt = if (running) row.startedAt else 0L,
            updatedAt = now,
            terminationReason = null,
            claimedPrompt = if (running) row.claimedPrompt else null,
            initialPrompt = if (pending == null) prompt else "$pending\n\n[Additional message]\n$prompt",
            pendingExecutionTargetKey = target.identity.key,
            pendingExecutionLease = lease
        ))
        return status
    }

    @Query("""UPDATE subagent_runs SET status = 'FAILED', updatedAt = :updatedAt,
        terminationReason = :reason, claimedPrompt = NULL WHERE subSessionId = :id AND status = 'RUNNING'
        AND executionTargetKey = :key AND executionLease = :lease""")
    abstract suspend fun markFailedPreservingFollowup(key: String, lease: String, id: String, reason: String?, updatedAt: Long = System.currentTimeMillis()): Int

    @Query("""UPDATE subagent_runs SET status = CASE WHEN initialPrompt IS NULL OR trim(initialPrompt) = ''
        THEN 'COMPLETED' ELSE 'QUEUED' END, updatedAt = :updatedAt, terminationReason = NULL,
        startedAt = CASE WHEN initialPrompt IS NULL OR trim(initialPrompt) = '' THEN startedAt ELSE 0 END,
        claimedPrompt = NULL WHERE subSessionId = :id AND status = 'RUNNING' AND executionTargetKey = :key AND executionLease = :lease""")
    protected abstract suspend fun finishRunningRow(key: String, lease: String, id: String, updatedAt: Long): Int

    @Transaction
    open suspend fun finishRun(target: ActiveExecutionTarget, id: String, updatedAt: Long = System.currentTimeMillis()): String? {
        if (finishRunningRow(target.identity.key, SubagentExecutionLease.of(target), id, updatedAt) != 1) return null
        return getBySubSessionId(id)?.status
    }

    @Query("""UPDATE subagent_runs SET status = 'CANCELLED', updatedAt = :updatedAt, terminationReason = :reason,
        claimedPrompt = NULL, initialPrompt = NULL WHERE subSessionId = :subSessionId
        AND status IN ('QUEUED', 'RUNNING', 'FAILED', 'INTERRUPTED')""")
    abstract suspend fun markCancelled(subSessionId: String, reason: String = SubagentRunTerminationReason.STOPPED, updatedAt: Long = System.currentTimeMillis()): Int

    @Query("""UPDATE subagent_runs SET status = 'CANCELLED', updatedAt = :updatedAt, terminationReason = '${SubagentRunTerminationReason.STOPPED}',
        claimedPrompt = NULL, initialPrompt = NULL WHERE subSessionId = :id AND status = 'RUNNING'
        AND executionTargetKey = :key AND executionLease = :lease""")
    abstract suspend fun markCancelledIfRunning(id: String, key: String, lease: String, updatedAt: Long = System.currentTimeMillis()): Int

    @Query("""UPDATE subagent_runs SET status = 'CANCELLED', updatedAt = :updatedAt, claimedPrompt = NULL, initialPrompt = NULL,
        terminationReason = '${SubagentRunTerminationReason.STOPPED}' WHERE status IN ('QUEUED', 'RUNNING', 'FAILED', 'INTERRUPTED')""")
    abstract suspend fun markAllPendingCancelled(updatedAt: Long = System.currentTimeMillis()): Int

    @Query("""UPDATE subagent_runs SET status = 'INTERRUPTED', updatedAt = :updatedAt,
        terminationReason = '${SubagentRunTerminationReason.RECOVERY_REQUIRED}' WHERE subSessionId = :subSessionId
        AND status = 'RUNNING' AND executionLease IS :observedLease""")
    abstract suspend fun interruptRunningRun(subSessionId: String, observedLease: String?, updatedAt: Long = System.currentTimeMillis()): Int

    @Query("""UPDATE subagent_runs SET status = 'INTERRUPTED', updatedAt = :updatedAt,
        terminationReason = '${SubagentRunTerminationReason.RECOVERY_REQUIRED}' WHERE subSessionId = :id
        AND status = 'QUEUED' AND pendingExecutionLease IS :observedLease""")
    abstract suspend fun interruptQueuedLease(id: String, observedLease: String?, updatedAt: Long = System.currentTimeMillis()): Int

    @Query("""UPDATE subagent_runs SET status = 'INTERRUPTED', updatedAt = :updatedAt,
        terminationReason = '${SubagentRunTerminationReason.MISSING_INITIAL_PROMPT}'
        WHERE status = 'QUEUED' AND (initialPrompt IS NULL OR trim(initialPrompt) = '')""")
    abstract suspend fun interruptQueuedRunsWithoutPrompt(updatedAt: Long = System.currentTimeMillis()): Int

    @Query("""UPDATE subagent_runs SET status = 'INTERRUPTED', updatedAt = :updatedAt,
        terminationReason = '${SubagentRunTerminationReason.PARENT_SESSION_MISSING}'
        WHERE status = 'QUEUED' AND NOT EXISTS (SELECT 1 FROM chat_sessions WHERE chat_sessions.id = subagent_runs.parentSessionId)""")
    abstract suspend fun interruptQueuedRunsWithoutParent(updatedAt: Long = System.currentTimeMillis()): Int
}
