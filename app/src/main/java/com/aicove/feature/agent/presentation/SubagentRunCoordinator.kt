package com.aicove.feature.agent.presentation

import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionTargetUnavailableException
import com.aicove.feature.agent.data.local.dao.ChatSessionDao
import com.aicove.feature.agent.data.local.dao.SubagentRunDao
import com.aicove.feature.agent.data.local.entity.ChatSessionEntity
import com.aicove.feature.agent.data.local.entity.SubagentExecutionLease
import com.aicove.feature.agent.data.local.entity.SubagentRunStatus
import com.aicove.feature.agent.domain.subagent.SubAgentEvent
import com.aicove.feature.agent.domain.subagent.SubAgentEventBus
import com.aicove.feature.agent.domain.subagent.SubAgentEventType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SubagentRunCoordinator(
    runDaoProvider: Lazy<SubagentRunDao>,
    private val chatSessionDao: ChatSessionDao,
    private val eventBus: SubAgentEventBus,
    private val environment: ExecutionEnvironment
) {
    private val runDao by runDaoProvider

    class StartRequest(
        val parent: ChatSessionEntity,
        val prompt: String,
        val onMessagePersisted: suspend () -> Unit
    )

    val events: Flow<SubAgentEvent> = channelFlow<SubAgentEvent> {
        launch(start = CoroutineStart.UNDISPATCHED) { eventBus.events.collect { send(it) } }
        environment.activeTarget.collectLatest { target ->
            if (target == null) return@collectLatest
            whileTargetActive(target) {
                eventBus.releaseOtherTargets(target)
                withContext(Dispatchers.IO) {
                    runDao.getRunningRuns().filterNot { it.acceptsCommandFrom(target) }.forEach { run ->
                        runDao.interruptRunningRun(run.subSessionId, run.executionLease)
                    }
                    runDao.interruptQueuedRunsWithoutPrompt()
                    runDao.interruptQueuedRunsWithoutParent()
                    drainQueued(target, recover = true)
                }
            }
        }
    }.filter { it.executionTarget != null && it.executionTarget == environment.current() }

    suspend fun claimForStart(event: SubAgentEvent, expected: ActiveExecutionTarget): StartRequest? {
        if (event.type != SubAgentEventType.SPAWNED || event.executionTarget != expected || environment.current() != expected) return null
        val parent = chatSessionDao.getById(event.parentSessionId)
        val child = chatSessionDao.getById(event.subSessionId)
        val prompt = if (parent != null && child?.parentId == parent.id) {
            runDao.claimQueuedPrompt(expected, parent.id, event.subSessionId, System.currentTimeMillis())
        } else null
        if (parent == null || prompt == null) {
            val run = runDao.getBySubSessionId(event.subSessionId)
            if (run?.status != SubagentRunStatus.RUNNING.name || !run.acceptsCommandFrom(expected)) {
                eventBus.release(event.subSessionId, expected)
            }
            return null
        }
        return StartRequest(parent, prompt) {
            withContext(Dispatchers.IO) {
                runDao.clearClaimedPrompt(expected.identity.key, SubagentExecutionLease.of(expected), event.subSessionId, prompt)
            }
        }
    }

    private suspend fun whileTargetActive(expected: ActiveExecutionTarget, block: suspend () -> Unit) {
        try {
            environment.withTarget(expected, block)
        } catch (_: ExecutionTargetUnavailableException) {
            // Closure before registration is not a failure of the long-lived listener.
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (environment.current() == expected) throw cancelled
        }
    }

    private suspend fun drainQueued(expected: ActiveExecutionTarget, recover: Boolean, preferred: String? = null) {
        val lease = SubagentExecutionLease.of(expected)
        var slotsAvailable = true
        for (run in runDao.getQueuedRuns().sortedBy { it.subSessionId != preferred }) {
            val observed = run.pendingExecutionLease
            if (recover && (run.pendingExecutionTargetKey.isNullOrBlank() ||
                    observed != lease && !SubagentExecutionLease.fromPreviousProcess(observed))) {
                runDao.interruptQueuedLease(run.subSessionId, observed)
                continue
            }
            if (observed == null || run.initialPrompt.isNullOrBlank() || run.pendingExecutionTargetKey != expected.identity.key) continue
            if (observed != lease && !(recover && runDao.recoverQueuedLease(run.subSessionId, expected, observed))) continue
            if (environment.current() != expected) return
            if (slotsAvailable) {
                slotsAvailable = eventBus.emitWakeDurably(
                    SubAgentEvent(run.subSessionId, run.parentSessionId, SubAgentEventType.SPAWNED, executionTarget = expected)
                )
                if (!slotsAvailable && !recover) return
            }
        }
    }

    suspend fun wakeQueuedRun(subSessionId: String, expected: ActiveExecutionTarget) {
        whileTargetActive(expected) { drainQueued(expected, recover = false, preferred = subSessionId) }
    }

    suspend fun finishRun(subSessionId: String, target: ActiveExecutionTarget) {
        if (runDao.finishRun(target, subSessionId) != SubagentRunStatus.COMPLETED.name) return
        val parentId = chatSessionDao.getById(subSessionId)?.parentId ?: return
        eventBus.emitDurably(SubAgentEvent(subSessionId, parentId, SubAgentEventType.COMPLETED, executionTarget = target))
        drainQueued(target, recover = false)
    }

    suspend fun failRun(subSessionId: String, target: ActiveExecutionTarget, reason: () -> String) {
        val detail = reason()
        if (runDao.markFailedPreservingFollowup(target.identity.key, SubagentExecutionLease.of(target), subSessionId, detail) != 1) return
        val parentId = chatSessionDao.getById(subSessionId)?.parentId ?: return
        eventBus.emitDurably(SubAgentEvent(subSessionId, parentId, SubAgentEventType.FAILED, detail, target))
        drainQueued(target, recover = false)
    }

    suspend fun markCancelled(subSessionId: String, target: ActiveExecutionTarget) {
        runDao.markCancelledIfRunning(subSessionId, target.identity.key, SubagentExecutionLease.of(target))
    }

    suspend fun markAllCancelled() {
        runDao.markAllPendingCancelled()
    }
}
