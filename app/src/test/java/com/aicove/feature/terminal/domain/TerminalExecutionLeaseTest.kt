package com.aicove.feature.terminal.domain

import android.content.Context
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionLease
import com.aicove.core.lifecycle.ExecutionTargetIdentity
import com.aicove.core.lifecycle.ExecutionTargetUnavailableException
import com.aicove.feature.agent.domain.container.LinuxContainerEngine
import com.aicove.feature.agent.domain.container.RemoteSshConnection
import com.aicove.feature.settings.data.repository.ExecutionMode
import com.aicove.feature.settings.data.repository.ExecutionModeHolder
import com.aicove.feature.workspace.data.repository.WorkspaceNotReadyException
import com.aicove.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TerminalExecutionLeaseTest {
    private val local = ExecutionTargetIdentity("local:one", "/work", ExecutionBackend.LOCAL)
    private val remote = ExecutionTargetIdentity("remote:one", "/work", ExecutionBackend.SSH)
    private val environment = ExecutionEnvironment()
    private val workspace = mockk<WorkspaceRepository>().apply {
        coEvery { awaitCurrentPathOrNull() } returns local.workspacePath
        every { notReadyException() } returns WorkspaceNotReadyException("Not ready")
    }

    @Test
    fun allManagerEntriesRejectAnUnavailableTargetBeforeContainerOrConnectionAccess() = runTest {
        val engine = mockk<LinuxContainerEngine>()
        val connection = mockk<RemoteSshConnection>()
        val context = mockk<Context>()
        val localManager = TerminalSessionManager(context, engine, workspace, environment)
        val remoteManager = RemoteTerminalSessionManager(context, connection, mockk(), workspace, environment)
        val starts: List<suspend () -> String> = listOf(
            { localManager.createInteractiveTab() }, { remoteManager.createInteractiveTab() },
            { localManager.startPluginCommand("cmd", null, "plugin") },
            { remoteManager.startPluginCommand("cmd", null, "plugin") },
            { localManager.startBackgroundCommand("cmd", null, false, null) },
            { remoteManager.startBackgroundCommand("cmd", null, false, null) }
        )
        for (start in starts) assertTrue(runCatching { start() }.exceptionOrNull() is ExecutionTargetUnavailableException)
        coVerify(exactly = 0) { engine.ensureInstalled() }
        verify(exactly = 0) { connection.isConnected() }
        verify(exactly = 0) { connection.startShellSession() }
    }

    @Test
    fun switchWhileOpeningStopsLateHandleAndWaitsForItsExitEvenWithoutTab() = runTest {
        val original = environment.transition { local }
        val allowOpen = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val open = async(start = UNDISPATCHED) {
            environment.startTerminal(ExecutionBackend.LOCAL, workspace) { terminal, _ ->
                allowOpen.await()
                terminal.attach { stopped.complete(Unit) }
                terminal
            }
        }
        assertTrue(environment.hasWork())
        val switch = async(start = UNDISPATCHED) { environment.transition { remote } }
        assertFalse(switch.isCompleted)
        allowOpen.complete(Unit)
        val terminal = open.await()
        assertTrue(stopped.isCompleted)
        assertFalse(switch.isCompleted)
        assertTrue(environment.hasWork())
        terminal.endpointFinished()
        assertEquals(remote, switch.await()?.identity)
        assertEquals(original, terminal.target)
        terminal.endpointFinished()
        assertFalse(environment.hasWork())
    }

    @Test
    fun cancellingLocalCreationWhileInstallingStillDrainsInstallerBeforeSwitch() = runTest {
        environment.transition { local }
        val engine = mockk<LinuxContainerEngine>()
        val installing = CompletableDeferred<Unit>()
        val installed = CompletableDeferred<Unit>()
        coEvery { engine.ensureInstalled() } coAnswers { installing.complete(Unit); installed.await() }
        val manager = TerminalSessionManager(mockk(), engine, workspace, environment)
        val start = launch(start = UNDISPATCHED) { manager.createInteractiveTab() }
        installing.await()
        val switch = async(start = UNDISPATCHED) { environment.transition { remote } }
        start.cancel()
        testScheduler.runCurrent()
        assertFalse(switch.isCompleted)
        assertTrue(environment.hasWork())
        installed.complete(Unit)
        start.join()
        assertTrue(start.isCancelled)
        assertEquals(remote, switch.await()?.identity)
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
    }

    @Test
    fun remotePtyFailureBeforeShellWaitsForChannelCleanup() = runBlocking {
        environment.transition { remote }
        val connection = mockk<RemoteSshConnection>()
        val mode = mockk<ExecutionModeHolder>()
        val channel = mockk<Session>()
        val closing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        every { mode.currentMode() } returns ExecutionMode.REMOTE_SSH
        every { connection.isConnected() } returns true
        every { connection.connectionGeneration } returns 7L
        every { connection.startShellSession() } returns channel
        every { channel.allocateDefaultPTY() } throws IllegalStateException("PTY denied")
        every { channel.close() } answers { closing.complete(Unit); check(release.await(5, TimeUnit.SECONDS)) }
        val manager = RemoteTerminalSessionManager(mockk(), connection, mode, workspace, environment)
        try {
            val failure = runCatching { manager.createInteractiveTab() }.exceptionOrNull()
            assertEquals("PTY denied", failure?.message)
            withTimeout(5_000) { closing.await() }
            val switch = async(start = UNDISPATCHED) { environment.transition { local } }
            assertTrue(environment.hasWork())
            assertFalse(switch.isCompleted)
            release.countDown()
            assertEquals(local, switch.await()?.identity)
            verify(exactly = 0) { channel.startShell() }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun failedShellJoinOnLiveConnectionIsNotConfirmationAndDisconnectIsNotAnExitCode() {
        val shell = mockk<Session.Shell>()
        every { shell.join() } throws IllegalStateException("join failed")
        var connected = true
        val backend = SshShellBackend(shell) { connected }
        backend.waitForExit()
        assertFalse(backend.channelEndConfirmed)
        assertFalse(backend.closedByDisconnect)
        connected = false
        backend.waitForExit()
        assertTrue(backend.channelEndConfirmed)
        assertTrue(backend.closedByDisconnect)
    }

    @Test
    fun endpointExitBeforeCreationReturnsDoesNotReleaseEarly() {
        val terminal = TerminalExecutionLease(ActiveExecutionTarget(local, 1))
        var releases = 0
        terminal.attach {}
        terminal.endpointFinished()
        assertEquals(0, releases)
        terminal.creationFinished(ExecutionLease { releases++ })
        terminal.endpointFinished()
        assertEquals(1, releases)
    }

    @Test
    fun failureBeforeEndpointReleasesButWrongBackendAndPathNeverEnterStart() = runTest {
        environment.transition { local }
        var starts = 0
        val failure = runCatching {
            environment.startTerminal(ExecutionBackend.LOCAL, workspace) { _, _ -> starts++; error("open failed") }
        }.exceptionOrNull()
        assertEquals("open failed", failure?.message)
        assertFalse(environment.hasWork())
        val wrongBackend = runCatching {
            environment.startTerminal(ExecutionBackend.SSH, workspace) { _, _ -> starts++ }
        }.exceptionOrNull()
        coEvery { workspace.awaitCurrentPathOrNull() } returns "/other"
        val wrongWorkspace = runCatching {
            environment.startTerminal(ExecutionBackend.LOCAL, workspace) { _, _ -> starts++ }
        }.exceptionOrNull()
        assertTrue(wrongBackend is ExecutionTargetUnavailableException)
        assertTrue(wrongWorkspace is WorkspaceNotReadyException)
        assertEquals(1, starts)
        assertFalse(environment.hasWork())
    }
}
