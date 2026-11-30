package com.aicove.feature.agent.presentation

import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionLease
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AgentExecutionRouting(private val environment: ExecutionEnvironment) {
    private val jobs = mutableMapOf<Job, String?>()
    private val streamJobs = mutableMapOf<String, Job>()
    private val leases = mutableMapOf<String, ExecutionLease>()
    private val queue = MutableStateFlow<Map<String, List<QueuedRequest>>>(emptyMap())
    val queued = queue.asStateFlow()

    /** A lazy job cannot reach even its preparation step until both registries know about it. */
    @Synchronized
    fun register(
        job: Job,
        sessionId: String?,
        target: ActiveExecutionTarget,
        exclusiveSession: Boolean = false
    ): Boolean {
        if (exclusiveSession && sessionId != null && streamJobs[sessionId]?.isCompleted == false) return false
        val lease = environment.register(target) { job.cancel() } ?: return false
        jobs[job] = sessionId
        if (exclusiveSession && sessionId != null) streamJobs[sessionId] = job
        job.invokeOnCompletion {
            synchronized(this) {
                jobs.remove(job)
                if (sessionId != null && streamJobs[sessionId] === job) streamJobs.remove(sessionId)
            }
            lease.close()
        }
        return true
    }

    @Synchronized
    fun jobsFor(sessionId: String): List<Job> = jobs.filterValues { it == sessionId }.keys.toList()

    @Synchronized
    fun allJobs(): List<Job> = jobs.keys.toList()

    @Synchronized
    fun enqueue(sessionId: String, request: QueuedRequest): Boolean {
        val lease = environment.register(request.executionTarget) { remove(sessionId, request.id) } ?: return false
        leases[request.id] = lease
        queue.value = queue.value + (sessionId to (queue.value[sessionId].orEmpty() + request))
        return true
    }

    @Synchronized
    fun remove(sessionId: String, id: String): QueuedRequest? {
        val list = queue.value[sessionId] ?: return null
        val request = list.firstOrNull { it.id == id } ?: return null
        val remaining = list.filterNot { it.id == id }
        queue.value = if (remaining.isEmpty()) queue.value - sessionId else queue.value + (sessionId to remaining)
        leases.remove(id)?.close()
        return request
    }

    @Synchronized
    fun edit(sessionId: String, transform: (List<QueuedRequest>) -> List<QueuedRequest>) {
        val list = queue.value[sessionId] ?: return
        queue.value = queue.value + (sessionId to transform(list))
    }

    @Synchronized
    fun clear(sessionId: String) {
        queue.value[sessionId]?.forEach { remove(sessionId, it.id) }
    }

    @Synchronized
    fun clearAll() {
        queue.value.keys.forEach(::clear)
    }
}
