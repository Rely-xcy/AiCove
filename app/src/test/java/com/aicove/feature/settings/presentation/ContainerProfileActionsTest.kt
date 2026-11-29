package com.aicove.feature.settings.presentation

import android.content.Context
import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionRouteSettings
import com.aicove.core.lifecycle.ExecutionTargetIdentity
import com.aicove.feature.agent.domain.container.ContainerInstaller
import com.aicove.feature.agent.domain.container.ContainerProfile
import com.aicove.feature.agent.domain.container.LinuxContainerEngine
import com.aicove.feature.agent.domain.container.RootfsSource
import com.aicove.feature.settings.data.repository.ContainerSettingsRepository
import com.aicove.feature.settings.data.repository.ExecutionMode
import com.aicove.feature.settings.data.repository.ExecutionModeRepository
import com.aicove.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ContainerProfileActionsTest {
    @get:Rule val temp = TemporaryFolder()

    private val settings = mockk<ContainerSettingsRepository>()
    private val modes = mockk<ExecutionModeRepository>()
    private val environment = ExecutionEnvironment()
    private val routes = mockk<ExecutionRouteSettings>(relaxUnitFun = true)
    private val engine = mockk<LinuxContainerEngine>()

    private fun actions(active: ContainerProfile): ContainerProfileActions {
        every { settings.customProfilesFlow } returns flowOf(listOf(active))
        every { settings.activeProfileIdFlow } returns flowOf(active.id)
        every { settings.defaultContainerIdFlow } returns flowOf(ContainerProfile.BUILTIN_ID)
        every { settings.runtimeProfile } returns active
        every { modes.executionModeFlow } returns flowOf(active.mode)
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.filesDir } answers { storeDirectory }
        every { context.noBackupFilesDir } answers { File(storeDirectory, "no-backup") }
        val workspace = WorkspaceRepository(
            context = context, executionModeHolder = mockk(), remoteSshConnection = mockk { every { config } returns null },
            pathHomeResolver = mockk(), sessionUseCase = mockk(),
            generalSettingsRepository = mockk { every { deleteExternalWorkspaceSessionsFlow } returns flowOf(false) },
            credentialInjectSettings = mockk(), credentialRepository = mockk(), agentHolder = mockk(),
            environment = environment, routeSettings = routes
        )
        return ContainerProfileActions(settings, modes, workspace::reconfigureExecutionEnvironmentIf, engine, mockk(), context)
    }

    @Test
    fun selectingAndSavingUnchangedHealthySshProfileKeepsWorkAndSkipsReconnect() = runBlocking {
        val profile = ContainerProfile("remote", "Server", RootfsSource.RemoteSsh("connection", "/projects"),
            shellPath = null, isBuiltin = false, mode = ExecutionMode.REMOTE_SSH, createdAt = 42L)
        val actions = actions(profile)
        val target = checkNotNull(environment.transition { ExecutionTargetIdentity(profile.id, "/projects/a", ExecutionBackend.SSH) })
        val stopped = CompletableDeferred<Unit>()
        val lease = checkNotNull(environment.register(target) { stopped.complete(Unit) })
        try {
            actions.select(profile.id)
            actions.save(profile.copy(createdAt = 0L))
            assertFalse(stopped.isCompleted)
            assertEquals(target, environment.current())
            coVerify(exactly = 0) { routes.resolve(any()) }
            coVerify(exactly = 0) { settings.setActiveProfile(any()) }
            coVerify(exactly = 0) { settings.upsertCustomProfile(any()) }
            coVerify(exactly = 0) { modes.setExecutionMode(any()) }
        } finally {
            lease.close()
        }
    }

    @Test
    fun replacingActiveImageWaitsForExitAndRejectedSaveKeepsOldRootfs() = runBlocking {
        val old = ContainerProfile("local", "Linux", RootfsSource.LocalFile("file:///old.gz"), shellPath = null, isBuiltin = false)
        val replacement = old.copy(rootfsSource = RootfsSource.LocalFile("file:///new.gz"))
        val actions = actions(old)
        coEvery { settings.upsertCustomProfile(replacement) } returns false
        val installer = mockk<ContainerInstaller>(relaxUnitFun = true)
        coEvery { engine.withRootfsMaintenance(any()) } coAnswers { firstArg<suspend (ContainerInstaller) -> Unit>()(installer) }
        val target = checkNotNull(environment.transition { ExecutionTargetIdentity(old.id, "/projects/a", ExecutionBackend.LOCAL) })
        val stopped = CompletableDeferred<Unit>()
        val lease = checkNotNull(environment.register(target) { stopped.complete(Unit) })
        val result = async { runCatching { actions.save(replacement, setDefault = true) } }
        try {
            withTimeout(5_000) { stopped.await() }
            assertFalse(result.isCompleted)
            coVerify(exactly = 0) { settings.upsertCustomProfile(any()) }
            coVerify(exactly = 0) { installer.deleteCustomRootfs(any(), any()) }
        } finally {
            lease.close()
        }
        assertTrue(result.await().exceptionOrNull() is IllegalStateException)
        coVerify(exactly = 1) { settings.upsertCustomProfile(replacement) }
        coVerify(exactly = 0) { installer.deleteCustomRootfs(any(), any()) }
        coVerify(exactly = 0) { settings.setDefaultContainerId(any()) }
        coVerify(exactly = 0) { modes.setExecutionMode(any()) }
    }

    @Test
    fun sharedPrivateCopyIsKeptUntilItsLastReferenceIsGone() {
        val directory = temp.newFolder("rootfs_images")
        val copy = File(directory, "import_one.gz").apply { writeText("image") }
        val alias = File(directory, "./${copy.name}")
        deleteUnusedImportCopy(directory, copy.toURI().toString(), listOf(alias.toURI().toString()))
        assertEquals("image", copy.readText())
        deleteUnusedImportCopy(directory, copy.toURI().toString(), emptyList())
        assertFalse(copy.exists())
    }

    @Test
    fun symlinkedImageAndSymlinkedDirectoryCannotDeleteTheTarget() {
        val directory = temp.newFolder("rootfs_images")
        val outside = temp.newFolder("outside")
        val target = File(outside, "import_external.gz").apply { writeText("keep") }
        val linkedImage = Files.createSymbolicLink(File(directory, target.name).toPath(), target.toPath())
        deleteUnusedImportCopy(directory, linkedImage.toUri().toString(), emptyList())
        assertTrue(Files.isSymbolicLink(linkedImage))
        val linkedDir = Files.createSymbolicLink(File(temp.root, "linked_dir").toPath(), outside.toPath())
        deleteUnusedImportCopy(linkedDir.toFile(), linkedDir.resolve(target.name).toUri().toString(), emptyList())
        assertTrue(Files.isSymbolicLink(linkedDir))
        assertEquals("keep", target.readText())
    }

    private companion object {
        val storeDirectory: File by lazy { Files.createTempDirectory("profile-actions-store").toFile() }
    }
}
