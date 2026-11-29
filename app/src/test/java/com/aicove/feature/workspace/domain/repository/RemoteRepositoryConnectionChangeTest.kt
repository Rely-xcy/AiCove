package com.aicove.feature.workspace.domain.repository

import android.content.Context
import com.aicove.R
import com.aicove.feature.workspace.data.local.dao.RemoteConnectionDao
import com.aicove.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.aicove.feature.workspace.data.repository.WorkspaceRepository
import com.aicove.feature.workspace.domain.model.RemoteConnection
import com.aicove.feature.workspace.domain.model.RemoteProtocol
import com.aicove.feature.workspace.domain.remote.RemoteAuth
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class RemoteRepositoryConnectionChangeTest {
    private val dao = mockk<RemoteConnectionDao>(relaxUnitFun = true)
    private val owner = mockk<WorkspaceRepository>()
    private val old = RemoteConnectionEntity(id = "saved", name = "Original", host = "old.invalid", port = 22,
        protocol = RemoteProtocol.SFTP, username = "user", authType = "PASSWORD", authData = "", sortOrder = 3)
    private val draft = RemoteConnection(old.id, old.name, old.protocol, old.host, old.port, old.username)
    private val auth = RemoteAuth.Password("")
    private var requested: String? = old.id
    private var inCheck = false
    private var stops = 0
    private var beforeCheck: () -> Unit = {}
    private var drain: suspend () -> Unit = {}
    private lateinit var repo: RemoteRepository

    @Before fun setUp() {
        every { owner.current } returns MutableStateFlow(null)
        coEvery { dao.getAllMountsOnce() } throws CancellationException("No mount watcher in this fixture")
        coEvery { dao.getConnectionById(old.id) } returns old
        every { dao.getMountsByConnectionId(old.id) } returns flowOf(emptyList())
        coEvery { owner.requestedRemoteConnectionId() } answers { check(inCheck); requested }
        coEvery { owner.reconfigureExecutionEnvironmentIf(any(), any()) } coAnswers {
            beforeCheck()
            inCheck = true
            val affects = try { firstArg<suspend () -> Boolean>().invoke() } finally { inCheck = false }
            if (affects) { stops++; drain() }
            secondArg<suspend () -> Unit>().invoke()
        }
        val context = mockk<Context> { every { getString(R.string.remote_connection_changed_retry) } returns "Reopen" }
        repo = RemoteRepository(dao, mockk(), owner, mockk(), mockk(), mockk(), mockk(), mockk(),
            mockk { every { aicodeDir } returns File(".") }, mockk(), context)
    }

    @Test fun selectedSaveWaitsForDrainEvenWithoutALiveConnection() = runTest {
        requested = null
        beforeCheck = { requested = old.id }
        val drained = CompletableDeferred<Unit>()
        drain = { drained.await() }
        val saving = launch(start = UNDISPATCHED) {
            repo.saveConnection(draft.copy(host = "new.invalid"), auth, editing = true, pauseConfirmed = true)
        }
        try {
            assertEquals(1, stops)
            assertFalse(saving.isCompleted)
            coVerify(exactly = 0) { dao.updateConnection(any()) }
            verify(exactly = 0) { dao.getMountsByConnectionId(any()) }
        } finally { drained.complete(Unit) }
        saving.join()
        verify(exactly = 1) { dao.getMountsByConnectionId(old.id) }
        coVerify(exactly = 1) { dao.updateConnection(old.copy(host = "new.invalid")) }
        coVerify(exactly = 0) { dao.insertConnection(any()) }
    }

    @Test fun selectedDeleteWaitsForDrainBeforeClosingMountsOrDeleting() = runTest {
        val drained = CompletableDeferred<Unit>()
        drain = { drained.await() }
        val deleting = launch(start = UNDISPATCHED) { repo.deleteConnection(old.id, pauseConfirmed = true) }
        try {
            assertEquals(1, stops)
            coVerify(exactly = 0) { dao.deleteConnection(any()) }
            verify(exactly = 0) { dao.getMountsByConnectionId(any()) }
        } finally { drained.complete(Unit) }
        deleting.join()
        verify(exactly = 1) { dao.getMountsByConnectionId(old.id) }
        coVerify(exactly = 1) { dao.deleteConnection(old) }
    }

    @Test fun drainFailurePreservesOldConnectionAndMounts() = runTest {
        drain = { error("drain failed") }
        val failure = runCatching { repo.deleteConnection(old.id, pauseConfirmed = true) }.exceptionOrNull()
        assertEquals("drain failed", failure?.message)
        verify(exactly = 0) { dao.getMountsByConnectionId(any()) }
        coVerify(exactly = 0) { dao.deleteConnection(any()) }
    }

    @Test fun inactiveEditAndNewConnectionDoNotRequestAStop() = runTest {
        beforeCheck = { requested = "other" }
        repo.saveConnection(draft.copy(port = 2222), auth, editing = true, pauseConfirmed = false)
        coEvery { dao.getConnectionById("new") } returns null
        coEvery { dao.getMaxSortOrder() } returns 3
        repo.saveConnection(draft.copy(id = "new"), auth, editing = false, pauseConfirmed = false)
        repo.deleteConnection(old.id, pauseConfirmed = false)
        assertEquals(0, stops)
        coVerify(exactly = 1) { dao.updateConnection(old.copy(port = 2222)) }
        coVerify(exactly = 1) { dao.insertConnection(match { it.id == "new" && it.sortOrder == 4 }) }
        coVerify(exactly = 1) { dao.deleteConnection(old) }
    }

    @Test fun renamingSelectedConnectionKeepsMappingsAndDoesNotRequestAStop() = runTest {
        repo.saveConnection(draft.copy(name = "Alias", sortOrder = 99), auth, editing = true, pauseConfirmed = false)
        assertEquals(0, stops)
        verify(exactly = 0) { dao.getMountsByConnectionId(any()) }
        coVerify(exactly = 1) { dao.updateConnection(old.copy(name = "Alias")) }
        coVerify(exactly = 0) { dao.insertConnection(any()) }
    }

    @Test fun newlySelectedConnectionCannotBeChangedWithoutThePauseNotice() = runTest {
        val failure = runCatching {
            repo.saveConnection(draft.copy(port = 2222), auth, editing = true, pauseConfirmed = false)
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("Reopen", failure?.message)
        assertEquals(0, stops)
        verify(exactly = 0) { dao.getMountsByConnectionId(any()) }
        coVerify(exactly = 0) { dao.updateConnection(any()) }
    }
}
