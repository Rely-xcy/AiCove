package com.aicove.feature.workspace.data.repository

import android.content.Context
import com.aicove.R
import com.aicove.core.branding.ConfigMigrationResult
import com.aicove.core.branding.ConfigMigrationStatus
import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.feature.agent.domain.container.ConnectionState
import com.aicove.feature.agent.domain.container.RemoteConnectionConfig
import com.aicove.feature.agent.domain.container.RemoteSshConnection
import com.aicove.feature.credentials.data.CredentialInjectSettingsRepository
import com.aicove.feature.settings.data.repository.ExecutionMode
import com.aicove.feature.settings.data.repository.ExecutionModeHolder
import com.aicove.feature.settings.data.repository.GeneralSettingsRepository
import com.aicove.feature.workspace.domain.PathHomeResolver
import com.aicove.feature.workspace.domain.remote.RemoteAuth
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WorkspaceRepositoryExecutionOwnerTest {
    @get:Rule val server = TemporaryFolder()
    private val ssh = mockk<RemoteSshConnection>()
    private val env = ExecutionEnvironment()
    private lateinit var routes: PreparedWorkspaceRoutes
    private lateinit var repo: WorkspaceRepository
    private lateinit var root: File
    private lateinit var alias: File
    private lateinit var config: RemoteConnectionConfig
    private var fingerprint: String? = FIRST_HOST_FINGERPRINT
    private var generation = 1L

    @Before
    fun setUp() {
        root = server.newFolder("projects")
        alias = File(server.root, "workspace")
        config = RemoteConnectionConfig(host = "owner.example.test", port = 22, username = "deploy",
            auth = RemoteAuth.Password("test-only"), remoteWorkspacePath = root.path,
            profileId = "owner-ssh", connectionId = "9c7445a4-28c9-4180-be0e-f230a0c851a9")
        every { ssh.config } answers { config }
        every { ssh.remoteHome } returns server.root.path
        every { ssh.isConnected() } returns true
        every { ssh.connectionState } returns MutableStateFlow(ConnectionState.CONNECTED)
        every { ssh.authenticatedFingerprint } answers { fingerprint }
        every { ssh.connectionGeneration } answers { generation }
        stubRemoteWorkspaceProof(ssh, root, alias)
        every { ssh.startExecSession(any()) } answers {
            val command = firstArg<String>()
            val names = checkNotNull(root.listFiles { file -> file.isDirectory }).map { it.name }.sorted().joinToString("\n")
            val output = when {
                command.startsWith("mkdir -p '${root.path}';") -> "MK:0\n$names\nLS:done\n"
                command.startsWith("cd '${root.path}' ") -> names
                else -> error("Unexpected server command: $command")
            }
            mockk<Session.Command> {
                every { inputStream } returns output.byteInputStream()
                every { close() } returns Unit
            }
        }
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.filesDir } returns dataStoreDirectory
        every { context.getString(R.string.workspace_not_ready_remote_connected) } returns "remote path not ready"
        val holder = mockk<ExecutionModeHolder> { every { currentMode() } returns ExecutionMode.REMOTE_SSH }
        val home = mockk<PathHomeResolver> { every { expandHome(any()) } answers { firstArg<String>() } }
        val settings = mockk<GeneralSettingsRepository> { every { deleteExternalWorkspaceSessionsFlow } returns MutableStateFlow(false) }
        val inject = mockk<CredentialInjectSettingsRepository> {
            every { serverKey(any(), any()) } answers { "${firstArg<String>()}:${secondArg<Int>()}" }
            every { isAutoInjectEnabled(any()) } returns false
        }
        routes = PreparedWorkspaceRoutes(holder, ssh)
        repo = WorkspaceRepository(context, holder, ssh, home, mockk(), settings, inject, mockk(), mockk(), env, routes)
    }

    @Test
    fun selectWaitsForExitBeforeChangingProjectAndWorkspaceLink() = runBlocking {
        val old = File(root, "alpha").apply { check(mkdir()) }
        repo.initialize()
        val before = checkNotNull(env.current())
        assertEquals(old.canonicalPath, before.identity.workspacePath)
        val next = File(root, "beta").apply { check(mkdir()) }
        repo.refreshAvailability()
        assertTrue(repo.workspaces.value.any { it.name == next.name })

        val stopped = CompletableDeferred<Unit>()
        val lease = checkNotNull(env.register(before) { stopped.complete(Unit) })
        val switch = async { repo.selectWorkspace(next.name) }
        try {
            withTimeout(5_000) { stopped.await() }
            assertFalse(switch.isCompleted)
            assertNull(env.current())
            assertEquals(old.name, repo.current.value?.name)
            assertEquals(old.toPath().toRealPath(), alias.toPath().toRealPath())
            assertFalse(File(next, ".aicove").exists())
        } finally {
            lease.close()
        }
        switch.await()
        assertEquals(next.name, repo.current.value?.name)
        assertEquals(next.toPath().toRealPath(), alias.toPath().toRealPath())
        assertTrue(File(next, ".aicove").isDirectory)
        val after = checkNotNull(env.current())
        assertEquals(next.canonicalPath, after.identity.workspacePath)
        assertTrue(after.epoch > before.epoch)
    }

    @Test
    fun refreshOfVerifiedSameProjectKeepsEpochAndWork() = runBlocking {
        val project = File(root, "alpha").apply { check(mkdir()) }
        repo.initialize()
        val before = checkNotNull(env.current())
        assertEquals(project.canonicalPath, before.identity.workspacePath)
        val stopped = CompletableDeferred<Unit>()
        val lease = checkNotNull(env.register(before) { stopped.complete(Unit) })
        try {
            repo.refreshAvailability()
            repo.initialize()
            assertEquals(before, env.current())
            assertFalse(stopped.isCompleted)
        } finally {
            lease.close()
        }
    }

    @Test
    fun existingWorkspaceDirectoryIsNotProofOfTheSelectedProject() = runBlocking {
        val project = File(root, "same").apply { check(mkdir()) }
        check(alias.mkdir())
        val marker = File(alias, "original").apply { writeText("keep") }

        repo.initialize()

        assertEquals(project.name, repo.workspaces.value.single().name)
        assertNull(env.current())
        assertNull(repo.currentPathOrNull())
        assertNull(routes.runtimeProfileId)
        assertEquals("keep", marker.readText())
        assertFalse(File(project, ".aicove").exists())
    }

    @Test
    fun unknownHostCannotPublishAndVerifiedDifferentHostsDoNotShareKeyForSamePath() = runBlocking {
        val project = File(root, "same").apply { check(mkdir()) }
        fingerprint = null
        repo.initialize()
        assertEquals(project.name, repo.workspaces.value.single().name)
        assertNull(repo.currentPathOrNull())
        assertNull(env.current())
        assertNull(routes.runtimeProfileId)

        repo.reconfigureExecutionEnvironment { fingerprint = FIRST_HOST_FINGERPRINT }
        val first = checkNotNull(env.current()).identity
        assertEquals(ExecutionBackend.SSH, first.backend)
        assertEquals(project.canonicalPath, first.workspacePath)
        assertEquals(config.profileId, routes.runtimeProfileId)

        repo.reconfigureExecutionEnvironment {
            config = config.copy(host = "second.example.test")
            fingerprint = "SHA256:EZviFM0Z6Ni23tgPIpI/117snHvbLKi3aHEruYNkWQA"
            generation++
        }
        val second = checkNotNull(env.current()).identity
        assertEquals(first.workspacePath, second.workspacePath)
        assertNotEquals(first.key, second.key)
    }

    private companion object {
        val dataStoreDirectory: File by lazy { Files.createTempDirectory("workspace-owner-store").toFile() }
    }
}

internal const val FIRST_HOST_FINGERPRINT = "SHA256:CiQZyNIVFeGH+0S/1GJGASu3rXHrr5E18WeFgy4u60A"

internal fun stubRemoteWorkspaceProof(ssh: RemoteSshConnection, root: File, alias: File) {
    coEvery { ssh.workspacePhysicalPath(any(), any()) } answers {
        val project = File(firstArg<String>())
        if (project.parentFile != root || !project.isDirectory) return@answers null
        val physical = project.toPath().toRealPath()
        if (alias.exists() && !Files.isSymbolicLink(alias.toPath())) {
            if (!Files.isSameFile(alias.toPath(), physical)) return@answers null
        } else if (secondArg<Boolean>()) {
            if (Files.isSymbolicLink(alias.toPath())) Files.delete(alias.toPath())
            Files.createSymbolicLink(alias.toPath(), physical)
        }
        physical.toString().takeIf { alias.exists() && Files.isSameFile(alias.toPath(), physical) }
    }
    coEvery { ssh.prepareProjectConfig(any(), any()) } answers {
        val project = File(firstArg<String>())
        check(project.parentFile == root.canonicalFile && project.isDirectory)
        val configDir = File(project, ".aicove")
        check(configDir.mkdir() || configDir.isDirectory)
        ConfigMigrationResult(ConfigMigrationStatus.ALREADY_MIGRATED, configDir.canonicalPath)
    }
}
