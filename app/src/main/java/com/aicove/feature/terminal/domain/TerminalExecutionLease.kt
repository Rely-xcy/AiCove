package com.aicove.feature.terminal.domain

import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionLease
import com.aicove.core.lifecycle.ExecutionTargetUnavailableException
import com.aicove.feature.workspace.data.repository.WorkspaceRepository
import kotlinx.coroutines.CancellationException

internal class TerminalExecutionLease(val target: ActiveExecutionTarget) {
    @Volatile var stopping = false
        private set
    private var stopEndpoint: (() -> Unit)? = null
    private var registration: ExecutionLease? = null

    fun checkStarting() {
        if (stopping) throw CancellationException("Terminal start stopped")
    }

    fun requestStop() {
        val stop = synchronized(this) {
            stopping = true
            stopEndpoint
        }
        stop?.invoke()
    }

    fun attach(stop: () -> Unit) {
        val alreadyStopping = synchronized(this) {
            stopEndpoint = stop
            stopping
        }
        if (alreadyStopping) stop()
    }

    // Creation and endpoint exit can finish in either order; neither alone drains a running start.
    @Synchronized fun creationFinished(lease: ExecutionLease) {
        if (stopEndpoint == null) lease.close() else registration = lease
    }

    @Synchronized fun endpointFinished() {
        stopEndpoint = null
        registration?.close()
        registration = null
    }
}

internal suspend fun <T> ExecutionEnvironment.startTerminal(
    backend: ExecutionBackend,
    workspace: WorkspaceRepository,
    start: suspend (TerminalExecutionLease, String) -> T
): T {
    val expected = current()?.takeIf { it.identity.backend == backend } ?: throw ExecutionTargetUnavailableException()
    val terminal = TerminalExecutionLease(expected)
    val lease = register(expected, terminal::requestStop) ?: throw ExecutionTargetUnavailableException()
    try {
        terminal.checkStarting()
        val path = workspace.awaitCurrentPathOrNull()
        if (path == null || path != expected.identity.workspacePath) throw workspace.notReadyException()
        terminal.checkStarting()
        return start(terminal, path)
    } catch (failure: Throwable) {
        if (!terminal.stopping) terminal.requestStop()
        throw failure
    } finally {
        terminal.creationFinished(lease)
    }
}
