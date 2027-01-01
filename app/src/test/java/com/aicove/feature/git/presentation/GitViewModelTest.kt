package com.aicove.feature.git.presentation

import android.content.Context
import com.aicove.feature.git.domain.GitCommandFailureException
import com.aicove.feature.git.domain.GitRepository
import com.aicove.feature.git.domain.model.GitBranch
import com.aicove.feature.git.domain.model.GitGraph
import com.aicove.feature.git.domain.model.GitStash
import com.aicove.feature.git.domain.model.GitStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GitViewModelTest {
    private val repo = mockk<GitRepository>()
    private val context = mockk<Context>()
    private val root = "/workspace"
    private val other = "$root/other"
    private var selected: String? = null
    private var repos = listOf(root, other)
    private var unreadable: String? = null
    private val denied = "error: unable to open loose object abc: Permission denied"

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        every { context.getString(any()) } returns "Git"
        every { context.getString(any(), *anyVararg()) } answers { secondArg<Array<*>>().joinToString() }
        every { repo.notReadyHint() } returns null
        every { repo.currentRepoPath } answers { selected }
        every { repo.setRepoPath(any()) } answers { selected = firstArg<String?>() }
        every { repo.workspaceRoot() } returns root
        every { repo.listSubdirectories() } returns listOf(other)
        coEvery { repo.discoverRepos() } answers { repos }
        coEvery { repo.isGitRepo(any()) } answers { firstArg<String>() in repos }
        coEvery { repo.status() } answers {
            if (selected == unreadable) throw GitCommandFailureException("$denied\n$denied\nfatal: bad object HEAD")
            GitStatus("main", 0, 0, emptyList(), emptyList(), listOf("dir/"))
        }
        coEvery { repo.localRefsOnly() } returns emptyMap()
        coEvery { repo.hasRemote() } returns true
        coEvery { repo.getUserName() } returns "test"
        coEvery { repo.graph(any(), any()) } returns GitGraph.EMPTY
        coEvery { repo.loadAllRefs() } returns GitRepository.AllRefs(emptyList(), emptyList(), emptyMap())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun create() = GitViewModel(repo, context, mockk(), mockk())

    @Test
    fun unreadableOnEntry_keepsPickerAndDiagnosticsWithoutDuplicateToast_thenRetries() = runTest {
        unreadable = root
        val vm = create()
        vm.stageAll()
        advanceUntilIdle()
        val state = vm.state.value
        assertEquals(root, state.currentRepo)
        assertEquals(repos, state.repos)
        assertFalse(state.notARepo)
        assertNull(state.status)
        assertNull(state.toast)
        assertEquals("$denied\nfatal: bad object HEAD", state.repoError)
        vm.showRepoPicker()
        assertTrue(vm.state.value.repoPickerVisible)
        vm.stageAll()
        vm.initRepo()
        vm.checkoutBranch("topic")
        advanceUntilIdle()
        coVerify(exactly = 0) { repo.stageAll() }
        coVerify(exactly = 0) { repo.initRepo() }
        coVerify(exactly = 0) { repo.checkout(any(), any()) }

        unreadable = null
        vm.refresh()
        advanceUntilIdle()
        assertTrue(vm.state.value.ready)
        assertTrue(vm.state.value.branchesLoaded)
        assertFalse(vm.state.value.repoPickerVisible)
    }

    @Test
    fun switchLocksBeforeValidation_andNeverShowsOldSnapshotOnFailure() = runTest {
        val validation = CompletableDeferred<Boolean>()
        coEvery { repo.isGitRepo(other) } coAnswers { validation.await() }
        val vm = create()
        advanceUntilIdle()
        unreadable = other
        vm.switchRepo(other)
        vm.stage("old")
        runCurrent()
        assertTrue(vm.state.value.loading)
        assertEquals(root, selected)
        vm.checkoutBranch("topic")
        vm.refresh()
        vm.switchRepo(root)
        validation.complete(true)
        advanceUntilIdle()
        coVerify(exactly = 0) { repo.stage(any()) }
        coVerify(exactly = 0) { repo.checkout(any(), any()) }
        coVerify(exactly = 0) { repo.isGitRepo(root) }
        assertEquals(other, selected)
        assertEquals(other, vm.state.value.currentRepo)
        assertNull(vm.state.value.status)
        assertTrue(vm.state.value.repoError.orEmpty().contains(denied))
        assertFalse(vm.state.value.hasRemote)
        vm.switchRepo(root)
        advanceUntilIdle()
        assertTrue(vm.state.value.ready)
        assertEquals(root, selected)
    }

    @Test
    fun invalidSwitchLeavesCurrentPathAndUnlocks() = runTest {
        val vm = create()
        advanceUntilIdle()
        vm.switchRepo("$root/missing")
        advanceUntilIdle()
        assertEquals(root, selected)
        assertTrue(vm.state.value.ready)
        assertTrue(vm.state.value.toast != null)
    }

    @Test
    fun refreshOnlyReloadsExpandedDirectoriesInSameRepo() = runTest {
        coEvery { repo.untrackedFilesIn("dir/") } returnsMany listOf(listOf("dir/old"), listOf("dir/new"))
        val vm = create()
        advanceUntilIdle()
        vm.toggleUntrackedDir("dir/")
        advanceUntilIdle()
        vm.refresh()
        advanceUntilIdle()
        assertEquals(listOf("dir/new"), vm.state.value.untrackedDirFiles["dir/"])
        vm.switchRepo(other)
        advanceUntilIdle()
        assertTrue(vm.state.value.untrackedDirFiles.isEmpty())
        coVerify(exactly = 2) { repo.untrackedFilesIn("dir/") }
    }

    @Test
    fun delayedReadsCannotWriteIntoNextRepo() = runTest {
        val gate = CompletableDeferred<Unit>()
        suspend fun waitForOldRead() = withContext(NonCancellable) { gate.await() }
        coEvery { repo.graph(any(), any()) } answers { GitGraph.EMPTY.copy(hasMore = selected == root) }
        coEvery { repo.graphAppend(any(), any(), any()) } coAnswers {
            waitForOldRead()
            GitGraph.EMPTY.copy(maxLane = 9)
        }
        coEvery { repo.loadAllRefs() } coAnswers {
            val old = selected == root
            if (old) waitForOldRead()
            val name = if (old) "old" else "new"
            GitRepository.AllRefs(listOf(GitBranch(name, true, false)), emptyList(), emptyMap())
        }
        coEvery { repo.stashList() } coAnswers { waitForOldRead(); listOf(GitStash("0", "old", "")) }
        coEvery { repo.untrackedFilesIn(any()) } coAnswers { waitForOldRead(); listOf("dir/old") }
        coEvery { repo.isFirstPushOfMaster() } coAnswers { waitForOldRead(); false }
        val vm = create()
        runCurrent()
        vm.loadMoreCommits()
        vm.toggleUntrackedDir("dir/")
        vm.loadStashes()
        vm.push()
        runCurrent()
        assertTrue(vm.state.value.graphLoadingMore && vm.state.value.branchesLoading && vm.state.value.stashesLoading)
        vm.switchRepo(other)
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        val state = vm.state.value
        assertEquals(other, state.currentRepo)
        assertEquals("new", state.branches.single().name)
        assertEquals(GitGraph.EMPTY, state.graph)
        assertTrue(state.stashes.isEmpty() && state.untrackedDirFiles.isEmpty())
        assertFalse(state.graphLoadingMore || state.branchesLoading || state.stashesLoading)
        assertNull(state.untrackedDirLoading)
        coVerify(exactly = 0) { repo.push() }
    }

    @Test
    fun writeAndCheckoutAreExclusiveAndClearSnapshotIfRefreshFails() = runTest {
        coEvery { repo.stageAll() } returns ""
        coEvery { repo.checkout("topic", false) } returns ""
        val vm = create()
        advanceUntilIdle()
        unreadable = root
        vm.stageAll()
        vm.checkoutBranch("topic")
        advanceUntilIdle()
        assertNull(vm.state.value.status)
        assertTrue(vm.state.value.repoError.orEmpty().contains(denied))
        unreadable = null
        vm.refresh()
        advanceUntilIdle()
        unreadable = root
        vm.checkoutBranch("topic")
        vm.stageAll()
        vm.switchRepo(other)
        advanceUntilIdle()
        assertEquals(root, selected)
        assertNull(vm.state.value.status)
        assertNull(vm.state.value.checkoutLoading)
        assertTrue(vm.state.value.idle)
        assertTrue(vm.state.value.repoError.orEmpty().contains(denied))
        coVerify(exactly = 1) { repo.stageAll() }
        coVerify(exactly = 1) { repo.checkout("topic", false) }
    }

    @Test
    fun initAndCloneDiscoverRepoAndLoadBranchesAndIdentity() = runTest {
        coEvery { repo.initRepo() } answers { repos = listOf(root); "" }
        coEvery { repo.cloneRepo(any()) } answers { repos = listOf(root); "" }
        for (clone in listOf(false, true)) {
            repos = emptyList()
            val vm = create()
            advanceUntilIdle()
            assertTrue(vm.state.value.notARepo)
            if (clone) vm.cloneRepo("example") else vm.initRepo()
            advanceUntilIdle()
            val state = vm.state.value
            assertTrue(state.ready && state.hasIdentity && state.branchesLoaded)
            assertEquals(root, state.currentRepo)
        }
    }
}
