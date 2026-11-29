package com.aicove.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicove.R
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.BackgroundTaskLifecycleBus
import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionTargetIdentity
import com.aicove.feature.agent.data.local.database.AgentDatabase
import com.aicove.feature.agent.data.local.entity.ChatSessionEntity
import com.aicove.feature.agent.domain.checkpoint.CheckpointManager
import com.aicove.feature.agent.domain.container.ContainerProfile
import com.aicove.feature.agent.domain.container.RootfsSource
import com.aicove.feature.agent.domain.model.AgentContext
import com.aicove.feature.agent.domain.session.AgentRunStateStore
import com.aicove.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicove.feature.agent.domain.session.SessionUseCase
import com.aicove.feature.agent.domain.subagent.SubAgentEventBus
import com.aicove.feature.agent.domain.workflow.AgentWorkflow
import com.aicove.feature.agent.presentation.component.RewindOption
import com.aicove.feature.settings.data.repository.StartupSessionMode
import com.aicove.feature.terminal.domain.TerminalSessionManager
import com.aicove.feature.terminal.domain.TerminalSessionProvider
import com.aicove.feature.workspace.domain.FileAccessProvider
import com.aicove.feature.workspace.domain.WorkspacePathMapper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** 选择历史决定续写哪段对话；手动消息的执行根由当前工作区提供。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class AIAgentViewModelCrossWorkspaceExecutionTest {

    companion object {
        private const val WORKSPACE_A = "/ws/a"
        private const val WORKSPACE_B = "/ws/b"
        private const val SESSION_A = "session-a"
        private const val SESSION_B = "session-b"
        private const val OLD_MESSAGE = "old-message-a"
        private const val NEW_MESSAGE = "new-manual-message"
        private const val TIMEOUT_MS = 10_000L

        @JvmStatic
        @BeforeClass
        fun guardEnvironment() {
            val androidContainer = File("/system").exists() ||
                System.getProperty("java.library.path")?.contains("/data/app") == true
            assumeTrue("Robolectric SQLite 需要标准 Linux/CI 环境", !androidContainer)
        }
    }

    private lateinit var context: Context
    private lateinit var database: AgentDatabase
    private lateinit var messages: MessagePersistenceUseCase
    private lateinit var viewModel: AIAgentViewModel
    private val workflow = mockk<AgentWorkflow>()
    private val runStateStore = AgentRunStateStore()
    private val environment = ExecutionEnvironment()
    private val identityA = ExecutionTargetIdentity("key-a", WORKSPACE_A, ExecutionBackend.LOCAL)
    private val identityB = ExecutionTargetIdentity("key-b", WORKSPACE_B, ExecutionBackend.SSH)
    private lateinit var checkpoints: CheckpointManager

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).build()
        runBlocking(Dispatchers.IO) {
            messages = MessagePersistenceUseCase(database.agentMessageDao(), database)
            val a = ChatSessionEntity(
                id = SESSION_A, title = "A", createdAt = 1L, updatedAt = 1L, workspacePath = WORKSPACE_A
            )
            database.chatSessionDao().upsert(a)
            database.chatSessionDao().upsert(a.copy(id = SESSION_B, title = "B", workspacePath = WORKSPACE_B))
            messages.persist(SESSION_A, MessageRole.USER, "previous turn in A", id = OLD_MESSAGE)
        }
        every { workflow.executeEvents(any(), any(), any()) } returns emptyFlow()
    }

    @After
    fun tearDown() {
        try {
            if (::viewModel.isInitialized) runBlocking {
                withTimeout(TIMEOUT_MS) { checkNotNull(viewModel.viewModelScope.coroutineContext[Job]).cancelAndJoin() }
            }
        } finally {
            if (::database.isInitialized) database.close()
            Dispatchers.resetMain()
        }
    }

    private suspend fun newViewModel(identity: ExecutionTargetIdentity? = identityA, dirExists: Boolean = true): AIAgentViewModel {
        environment.transition { identity }
        val fileAccess = mockk<FileAccessProvider>(relaxed = true) {
            every { exists(WorkspacePathMapper.CONTAINER_ROOT) } returns dirExists
            every { isDirectory(WorkspacePathMapper.CONTAINER_ROOT) } returns dirExists
        }
        checkpoints = CheckpointManager(context, database.checkpointDao(), fileAccess, mockk(), mockk(), environment)
        return AIAgentViewModel(
            executionEnvironment = environment,
            agentWorkflow = workflow,
            toolRegistry = mockk(relaxed = true) { every { getAvailableTools() } returns emptyList() },
            agentEngine = mockk(relaxed = true) { every { tools(any()) } returns emptyList() },
            agentMessageDao = database.agentMessageDao(),
            agentDatabase = database,
            chatSessionDao = database.chatSessionDao(),
            llmCallRecordDao = mockk(relaxed = true),
            modelCostCalculator = mockk(relaxed = true),
            aiProviderRepository = mockk(relaxed = true),
            defaultModelSettingsRepository = mockk(relaxed = true),
            modelReasoningEffortRepository = mockk(relaxed = true),
            toolPermissionManager = mockk(relaxed = true) {
                every { pendingRequest } returns MutableStateFlow(null)
                every { awaitingSessionIds } returns MutableStateFlow(emptySet())
            },
            askUserQuestionManager = mockk(relaxed = true) {
                every { pendingQuestion } returns MutableStateFlow(null)
            },
            containerEngine = mockk(relaxed = true),
            sessionUseCase = SessionUseCase(
                database.chatSessionDao(), database.agentMessageDao(), database.sessionBriefDao(), messages, mockk()
            ),
            messagePersistenceUseCase = messages,
            agentChatRequestBus = mockk(relaxed = true) {
                coEvery { receiveOrNull(any()) } coAnswers { awaitCancellation() }
            },
            agentRunStateStore = runStateStore,
            planApprovalManager = mockk(relaxed = true) {
                every { pendingApproval } returns MutableStateFlow(null)
            },
            terminalSessionManager = mockk<TerminalSessionManager>(relaxed = true) {
                every { tabFinishedEvents } returns MutableSharedFlow()
            },
            remoteTerminalSessionManager = mockk(relaxed = true),
            terminalSessionProvider = mockk<TerminalSessionProvider>(relaxed = true) {
                every { tabFinishedEvents } returns MutableSharedFlow()
            },
            slashCommandRegistry = mockk {
                coEvery { refresh() } just runs
                every { resolve(any()) } returns null
                every { findTriggered(any(), any()) } returns emptyList()
                every { commands } returns MutableStateFlow(emptyList())
            },
            fileMentionRepository = mockk(relaxed = true),
            checkpointManager = checkpoints,
            checkpointDao = database.checkpointDao(),
            backupManager = mockk(relaxed = true),
            mcpManager = mockk(relaxed = true),
            agentSoundSettings = mockk(relaxed = true),
            generalSettingsRepository = mockk(relaxed = true) {
                coEvery { startupSessionMode() } returns StartupSessionMode.RECENT_SESSION
            },
            keepaliveSettings = mockk(relaxed = true),
            subAgentEventBus = SubAgentEventBus(),
            backgroundTaskLifecycleBus = BackgroundTaskLifecycleBus(),
            agentNotificationCenter = mockk(relaxed = true),
            agentDefinitionRepository = mockk(relaxed = true),
            todoItemDao = mockk(relaxed = true),
            fileAccess = fileAccess,
            fileChangeHub = mockk(relaxed = true),
            workspaceWriteSignal = mockk(relaxed = true) {
                every { writes } returns MutableSharedFlow()
            },
            contextUsageHolder = mockk(relaxed = true),
            containerSettingsRepository = mockk(relaxed = true) {
                every { activeProfileFlow } returns MutableStateFlow(
                    ContainerProfile(
                        id = "builtin",
                        name = "Alpine",
                        rootfsSource = RootfsSource.Asset("alpine-rootfs.bin"),
                        shellPath = null,
                        isBuiltin = true
                    )
                )
            },
            containerOsDetector = mockk(relaxed = true) {
                every { osMap } returns MutableStateFlow(emptyMap())
            },
            liveNotificationSettings = mockk(relaxed = true) {
                every { enabledFlow } returns MutableStateFlow(false)
            },
            agentLiveNotificationManager = mockk(relaxed = true),
            approvalNotificationSettings = mockk(relaxed = true) {
                every { enabledFlow } returns MutableStateFlow(false)
            },
            agentApprovalNotificationManager = mockk(relaxed = true),
            context = context
        )
    }

    private suspend fun enterWorkspace(path: String, initialSession: String) {
        viewModel.setWorkspace(path)
        // 切工作区异步恢复最近会话；等恢复结束才模拟用户点击，避免后台恢复覆盖点击。
        withTimeout(TIMEOUT_MS) { viewModel.currentSessionId.first { it == initialSession } }
    }

    @Test
    fun selectingHistoryFromAInB_sendsInBWithoutMovingTheSession() = runBlocking(Dispatchers.Main) {
        viewModel = newViewModel(identityB)
        enterWorkspace(WORKSPACE_B, SESSION_B)
        viewModel.selectSession(SESSION_A)
        viewModel.enqueueAgentRequest(request = "continue", projectRoot = WORKSPACE_B, clientMessageId = NEW_MESSAGE)

        val finished = withTimeout(TIMEOUT_MS) { runStateStore.states.first { it[SESSION_A]?.running == false } }
        assertEquals(finished[SESSION_A]?.error, "success", finished[SESSION_A]?.status)
        val execution = slot<AgentContext>()
        verify(exactly = 1) { workflow.executeEvents("continue", capture(execution), any()) }
        assertEquals(WORKSPACE_B, execution.captured.projectRoot)
        assertEquals(checkNotNull(environment.current()), execution.captured.executionTarget)
        assertEquals(SESSION_A, execution.captured.sessionId)
        assertEquals(listOf(OLD_MESSAGE), execution.captured.history.map { it.id })
        assertEquals(NEW_MESSAGE, execution.captured.userMessageId)
        assertEquals(SESSION_A, viewModel.currentSessionId.value)
        assertEquals(WORKSPACE_A, database.chatSessionDao().getById(SESSION_A)?.workspacePath)
        val saved = database.agentMessageDao().getMessagesBySessionOnce(SESSION_A)
        assertEquals(listOf(OLD_MESSAGE, NEW_MESSAGE), saved.map { it.id })
        assertEquals(emptyList<String>(), database.agentMessageDao().getMessagesBySessionOnce(SESSION_B).map { it.id })
        assertEquals(identityB.key, database.checkpointDao().getCheckpointBySessionAndMessage(SESSION_A, NEW_MESSAGE)?.executionTargetKey)
        val visibleInCurrentWorkspace = withTimeout(TIMEOUT_MS) { viewModel.sessions.first { it.isNotEmpty() } }
        assertEquals(listOf(SESSION_B), visibleInCurrentWorkspace.map { it.id })
    }

    @Test
    fun sameWorkspace_sendsToWorkflowInA() = runBlocking(Dispatchers.Main) {
        viewModel = newViewModel()
        enterWorkspace(WORKSPACE_A, SESSION_A)
        val job = viewModel.executeAgentRequestStream(request = "continue", projectRoot = WORKSPACE_A)
        withTimeout(TIMEOUT_MS) { job.join() }
        val execution = slot<AgentContext>()
        verify(exactly = 1) { workflow.executeEvents("continue", capture(execution), any()) }
        assertEquals(WORKSPACE_A, execution.captured.projectRoot)
        assertEquals(SESSION_A, execution.captured.sessionId)
    }

    private suspend fun assertRejected(
        projectRoot: String,
        expectedMessage: String,
        target: ActiveExecutionTarget? = environment.current()
    ) {
        val job = viewModel.executeAgentRequestStream(
            request = "continue", projectRoot = projectRoot, clientMessageId = NEW_MESSAGE, executionTarget = target
        )
        withTimeout(TIMEOUT_MS) { job.join() }
        assertEquals(expectedMessage, (viewModel.agentStates.value[SESSION_A] as? AgentUIState.Error)?.message)
        verify(exactly = 0) { workflow.executeEvents(any(), any(), any()) }
        assertNull(database.agentMessageDao().getMessageById(NEW_MESSAGE))
    }

    @Test
    fun missingWorkspaceDirectory_rejectsBeforePersistingOrExecuting() = runBlocking(Dispatchers.Main) {
        viewModel = newViewModel(dirExists = false)
        enterWorkspace(WORKSPACE_A, SESSION_A)
        assertRejected(WORKSPACE_A, context.getString(R.string.cross_workspace_dir_missing, "a"))
    }

    @Test
    fun emptyTargetWithCurrentWorkspaceB_doesNotFallBackToHistoryOrCurrentWorkspace() = runBlocking(Dispatchers.Main) {
        viewModel = newViewModel(identityB)
        enterWorkspace(WORKSPACE_B, SESSION_B)
        viewModel.selectSession(SESSION_A)
        assertRejected("", context.getString(R.string.cross_workspace_no_workspace))
    }

    @Test
    fun targetWithNoCurrentWorkspace_doesNotFallBackToHistory() = runBlocking(Dispatchers.Main) {
        viewModel = newViewModel(null)
        viewModel.selectSession(SESSION_A)
        assertRejected(WORKSPACE_B, context.getString(R.string.cross_workspace_no_workspace))
    }

    @Test
    fun previousLeaseForSameIdentity_rejectsBeforePersistingOrExecuting() = runBlocking(Dispatchers.Main) {
        viewModel = newViewModel(identityB)
        enterWorkspace(WORKSPACE_B, SESSION_B)
        viewModel.selectSession(SESSION_A)
        val oldTarget = checkNotNull(environment.current())
        environment.transition { identityB }
        assertRejected(WORKSPACE_B, context.getString(R.string.cross_workspace_no_workspace), oldTarget)
    }

    @Test
    fun codeAndConversationRewindInB_keepsHistoryWhenCheckpointBelongsToA() = runBlocking(Dispatchers.Main) {
        viewModel = newViewModel()
        checkpoints.createCheckpoint(SESSION_A, OLD_MESSAGE, "previous turn in A", checkNotNull(environment.current()))
        messages.persist(SESSION_A, MessageRole.USER, "later turn", id = NEW_MESSAGE)
        val targetB = checkNotNull(environment.transition { identityB })
        enterWorkspace(WORKSPACE_B, SESSION_B)
        viewModel.selectSession(SESSION_A)
        val before = database.agentMessageDao().getMessagesBySessionOnce(SESSION_A)
        assertEquals(setOf(OLD_MESSAGE, NEW_MESSAGE), before.map { it.id }.toSet())
        var filled = false
        val job = viewModel.executeRewindOption(OLD_MESSAGE, RewindOption.RESTORE_CODE_AND_CONVERSATION, targetB) { _, _ ->
            filled = true
        }
        withTimeout(TIMEOUT_MS) { job.join() }
        assertEquals(
            context.getString(R.string.checkpoint_restore_refused),
            (viewModel.agentStates.value[SESSION_A] as? AgentUIState.Error)?.message
        )
        assertEquals(before, database.agentMessageDao().getMessagesBySessionOnce(SESSION_A))
        assertFalse(filled)
    }
}
