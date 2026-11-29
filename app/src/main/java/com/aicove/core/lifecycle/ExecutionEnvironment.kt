package com.aicove.core.lifecycle

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

enum class ExecutionBackend { LOCAL, SSH }

data class ExecutionTargetIdentity(val key: String, val workspacePath: String, val backend: ExecutionBackend)

data class ActiveExecutionTarget(val identity: ExecutionTargetIdentity, val epoch: Long)

class ExecutionTargetUnavailableException : IllegalStateException("Execution target is no longer active")

fun interface ExecutionLease : AutoCloseable {
    override fun close()
}

@Singleton
class ExecutionEnvironment @Inject constructor() {
    private class Work(val requestStop: () -> Unit) {
        val exited = CompletableDeferred<Unit>()
    }

    private val transitions = Mutex()
    private val active = MutableStateFlow<ActiveExecutionTarget?>(null)
    val activeTarget: StateFlow<ActiveExecutionTarget?> = active.asStateFlow()
    private var epoch = 0L
    private val running = mutableSetOf<Work>()

    fun current(): ActiveExecutionTarget? = active.value

    fun hasWork(): Boolean = synchronized(running) { running.isNotEmpty() }

    /** Stop only signals this work; it may be requested again after a failed transition. Close on actual exit. */
    fun register(expected: ActiveExecutionTarget, requestStop: () -> Unit): ExecutionLease? = synchronized(running) {
        if (current() != expected) return null
        val work = Work(requestStop)
        running.add(work)
        ExecutionLease {
            val removed = synchronized(running) { running.remove(work) }
            if (removed) work.exited.complete(Unit)
        }
    }

    suspend fun <T> withTarget(expected: ActiveExecutionTarget, block: suspend () -> T): T {
        var lease: ExecutionLease? = null
        try {
            return coroutineScope {
                val operation = coroutineContext.job
                lease = register(expected) { operation.cancel() } ?: throw ExecutionTargetUnavailableException()
                operation.ensureActive()
                block()
            }
        } finally {
            // A stop request can precede child cleanup and completion handlers; never release from the stop hook.
            lease?.close()
        }
    }

    /** Only a verified backend may be published; null represents an unavailable backend, including at startup. */
    suspend fun transition(prepare: suspend () -> ExecutionTargetIdentity?): ActiveExecutionTarget? = transitions.withLock {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        // Publishing may resume observers inline. Close before taking the registry lock: a registration that
        // already passed its check holds that lock until insertion, so the snapshot cannot miss it.
        active.value = null
        val previous = synchronized(running) { running.toList() }
        var stopFailure: Throwable? = null
        for (work in previous) {
            try {
                work.requestStop()
            } catch (failure: Throwable) {
                if (stopFailure == null) stopFailure = failure
            }
        }
        val drained = previous.isEmpty() || withTimeoutOrNull(EXIT_TIMEOUT_MS) {
            previous.forEach { it.exited.await() }
            true
        } == true
        caller.ensureActive()
        stopFailure?.let { throw it }
        check(drained) { "Timed out waiting for execution work to exit" }
        val identity = coroutineScope { prepare() }
        caller.ensureActive()
        identity?.let { ActiveExecutionTarget(it, ++epoch) }.also { active.value = it }
    }

    private companion object {
        const val EXIT_TIMEOUT_MS = 10_000L
    }
}
