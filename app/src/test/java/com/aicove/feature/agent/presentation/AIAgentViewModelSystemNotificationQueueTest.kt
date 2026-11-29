package com.aicove.feature.agent.presentation

import com.aicove.feature.agent.data.local.dao.SubagentRunDao
import com.aicove.feature.agent.domain.subagent.SubAgentEventBus
import android.content.Context
import android.os.PowerManager
import androidx.lifecycle.viewModelScope
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.BackgroundTaskLifecycleBus
import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionTargetIdentity
import com.aicove.feature.agent.domain.container.ContainerProfile
import com.aicove.feature.agent.domain.container.RootfsSource
import com.aicove.feature.agent.domain.notification.AgentNotificationCenter
import com.aicove.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicove.feature.agent.domain.notification.AgentNotificationKind
import com.aicove.feature.agent.domain.notification.NotificationOutcome
import com.aicove.feature.agent.domain.notification.PendingNotification
import com.aicove.feature.agent.data.local.dao.AgentMessageDao
import com.aicove.feature.agent.data.local.entity.AgentMessageEntity
import com.aicove.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicove.feature.agent.domain.session.SessionUseCase
import com.aicove.feature.terminal.domain.TabFinishedEvent
import com.aicove.feature.terminal.domain.TerminalSessionManager
import com.aicove.feature.terminal.domain.TerminalSessionProvider
import com.aicove.feature.workspace.domain.FileAccessProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「待发送」面板只承载用户消息。
 *
 * 后台任务完成、子代理结束这类系统通知在会话忙碌时本来由 [AgentNotificationCenter] 排队、靠工具结果
 * 搭车或本轮收尾的 flush 送达；一旦中途经过 [AIAgentViewModel.enqueueAgentRequest] 的入队分支，就会
 * 出现在输入框上方的待发送面板里，冒充用户自己排队的消息（用户报告：系统通知撞到排队中的消息中）。
 *
 * 这里钉住三条入口语义：带 systemNotifications 的调用在忙碌时回投通知中心且不进面板；不带它的调用
 * （用户消息）忙碌时照旧进面板；后台完成事件经 deliverSystemEvent 进到同一条系统通知路径。
 *
 * 忙碌轮次在首次查询会话处挂起，保留真实的任务与目标登记，但不进入 workflow。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AIAgentViewModelSystemNotificationQueueTest {

    private companion object {
        const val SID = "session-1"
        const val WORKSPACE = "/workspace"
    }

    private lateinit var viewModel: AIAgentViewModel
    private lateinit var notificationCenter: AgentNotificationCenter
    private val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
    private val messageDao = mockk<AgentMessageDao>(relaxed = true)
    private val sessions = mockk<SessionUseCase>(relaxed = true) {
        coEvery { getSessionById(any()) } returns null
    }
    private val mainDispatcher = UnconfinedTestDispatcher()
    private val lifecycleBus = BackgroundTaskLifecycleBus()
    private val environment = ExecutionEnvironment()
    private lateinit var target: ActiveExecutionTarget
    /** 后台命令完成事件流：真实的 [TabFinishedEvent] 从这里进 [AIAgentViewModel.handleBackgroundCommandFinished]。 */
    private val tabFinishedEvents = MutableSharedFlow<TabFinishedEvent>(extraBufferCapacity = 1)

    @Before
    fun setUp() {
        // viewModelScope 走 Dispatchers.Main.immediate；Unconfined 让 stateIn 与入队路径同步生效，
        // 断言之间不需要等待。
        Dispatchers.setMain(mainDispatcher)
        target = runBlocking {
            checkNotNull(environment.transition { ExecutionTargetIdentity("local-workspace", WORKSPACE, ExecutionBackend.LOCAL) })
        }
        notificationCenter = AgentNotificationCenter()
        every { messageDao.getMessagesBySessionPaged(any(), any()) } returns flowOf(emptyList())
        every { messageDao.getContextSummaryRows(any()) } returns flowOf(emptyList())
        viewModel = newViewModel()
        // queuedRequests 按 _currentSessionId 取队列，先切到被测会话。
        viewModel.selectSession(SID)
    }

    @After
    fun tearDown() {
        // viewModelScope 不随测试结束：不取消它，init 里的 collect / stateIn(Eagerly) 会挂到后续测试上。
        // 必须在 resetMain 之前等待所有协程退出，否则 DefaultDispatcher 上的轮询循环仍可能访问
        // 已被 reset 的 Dispatchers.Main，导致 UncaughtExceptionsBeforeTest 泄漏到后续测试。
        if (::viewModel.isInitialized) {
            val scope = viewModel.viewModelScope
            runBlocking {
                withTimeout(3_000) {
                    checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
                }
            }
        }
        Dispatchers.resetMain()
    }

    @Test
    fun reopeningSessionResetsOlderPageLimitButSearchHitExpandsIt() = runBlocking {
        val hitTimestamp = 123L
        coEvery { messageDao.getMessageById("old-hit") } returns AgentMessageEntity(
            id = "old-hit",
            sessionId = SID,
            role = MessageRole.USER.name,
            content = "search hit",
            timestamp = hitTimestamp,
        )
        coEvery { messageDao.countMessagesFromTimestamp(SID, hitTimestamp) } returns 100

        viewModel.openChatSearchHit(
            ChatSearchHit(SID, "session", "old-hit", "search hit", hitTimestamp)
        )
        val searchWindow = withTimeout(3_000) {
            viewModel.messagesState.first { it.sessionId == SID && it.limit == 105 }
        }
        assertEquals(105, searchWindow.limit)

        viewModel.selectSession("other-session")
        withTimeout(3_000) {
            viewModel.messagesState.first { it.sessionId == "other-session" && it.limit == 30 }
        }
        viewModel.selectSession(SID)

        val reopened = withTimeout(3_000) {
            viewModel.messagesState.first { it.sessionId == SID && it.limit == 30 }
        }
        assertEquals(30, reopened.limit)
    }

    @Test
    fun `会话忙碌时系统通知回投通知中心，不进待发送面板`() = runBlocking {
        markSessionBusy()
        val item = backgroundTaskNotification("term-1")

        viewModel.enqueueAgentRequest(
            request = AgentNotificationFormatter.buildMessage(listOf(item)),
            projectRoot = WORKSPACE,
            targetSessionId = SID,
            systemNotifications = listOf(item),
            executionTarget = target
        )

        assertTrue("系统通知不能出现在待发送面板", viewModel.queuedRequests.value.isEmpty())
        assertEquals("通知必须留在通知中心等待搭车/flush 送达", 1, notificationCenter.pendingCount(SID))
        assertEquals("term-1", notificationCenter.peek(SID).single().sourceId)
    }

    @Test
    fun `会话忙碌时用户消息照旧进待发送面板`() = runBlocking {
        markSessionBusy()

        viewModel.enqueueAgentRequest(
            request = "帮我改一下这个函数",
            projectRoot = WORKSPACE,
            targetSessionId = SID
        )

        val queued = viewModel.queuedRequests.value
        assertEquals("用户消息在忙碌时必须进待发送面板", 1, queued.size)
        assertEquals("帮我改一下这个函数", queued.single().request)
        assertEquals("用户消息不该占用通知中心", 0, notificationCenter.pendingCount(SID))
    }

    @Test
    fun `后台命令完成通知在会话忙碌时进通知中心，不进待发送面板`() = runBlocking {
        markSessionBusy()

        tabFinishedEvents.tryEmit(
            TabFinishedEvent(
                tabId = "term-9",
                title = "后台构建",
                command = "./gradlew :app:assembleUniversalDebug",
                exitCode = 0,
                sourceSessionId = SID,
                executionTarget = target
            )
        )
        mainDispatcher.scheduler.runCurrent()

        assertTrue("系统通知不能出现在待发送面板", viewModel.queuedRequests.value.isEmpty())
        assertEquals(1, notificationCenter.pendingCount(SID))
        assertEquals("term-9", notificationCenter.peek(SID).single().sourceId)
    }

    @Test
    fun preparingIsVisibleBeforeSessionValidationFinishes() = runBlocking {
        val validationStarted = CompletableDeferred<Unit>()
        coEvery { sessions.getSessionById(SID) } coAnswers {
            validationStarted.complete(Unit)
            awaitCancellation()
        }
        viewModel.enqueueAgentRequest("hello", projectRoot = WORKSPACE, targetSessionId = SID, clientMessageId = "new-user")
        withTimeout(3_000) { validationStarted.await() }

        assertTrue(viewModel.agentState.value is AgentUIState.Preparing)
        assertEquals("new-user", viewModel.pendingUserMessages[SID].single().id)
        viewModel.selectSession("other-session")
        assertEquals(AgentUIState.Idle, viewModel.agentState.value)
        assertTrue(viewModel.agentStates.value[SID] is AgentUIState.Preparing)
        viewModel.stopAgentSession(SID)
        assertEquals(AgentUIState.Idle, viewModel.agentStates.value[SID])
        assertTrue(viewModel.pendingUserMessages[SID].isEmpty())
    }

    @Test
    fun stopAllOnInjectedBusCancelsActiveRequest() = runBlocking {
        val validationStarted = CompletableDeferred<Unit>()
        coEvery { sessions.getSessionById(SID) } coAnswers {
            validationStarted.complete(Unit)
            awaitCancellation()
        }
        val request = viewModel.executeAgentRequestStream("hello", projectRoot = WORKSPACE, targetSessionId = SID)
        withTimeout(3_000) { validationStarted.await() }
        assertTrue(request.isActive)

        lifecycleBus.stopAll()

        withTimeout(3_000) { request.join() }
        assertTrue(request.isCancelled)
    }

    @Test
    fun historyFailureReplacesPreparingWithError() = runBlocking {
        coEvery { persistence.buildHistory(any(), any()) } throws IllegalStateException("history failed")
        viewModel.enqueueAgentRequest("hello", projectRoot = WORKSPACE, targetSessionId = SID, clientMessageId = "failed-user")

        withTimeout(3_000) { viewModel.agentStates.first { it[SID] is AgentUIState.Error } }
        assertTrue(viewModel.pendingUserMessages[SID].isEmpty())
    }

    @Test
    fun deletingSessionClearsItsMessageUiStateAndPreservesOtherSessions() {
        val otherSession = "other-session"
        viewModel.turnMessageKeys[SID] = mutableMapOf(
            "user-1" to "turn:user-1",
            "tool-1" to "turn:user-1",
            "assistant-1" to "turn:user-1",
        )
        viewModel.turnMessageKeys[otherSession] = mutableMapOf("other-user" to "turn:other-user")
        viewModel.setToolExpanded("tool-1", true)
        viewModel.setToolExpanded("toolgroup:tool-1", true)
        viewModel.setToolExpanded("other-tool", true)
        viewModel.setTurnExpanded("turn:user-1", true)
        viewModel.setTurnExpanded("turn:other-user", true)
        viewModel.setReasoningExpanded("assistant-1", true)
        viewModel.setReasoningExpanded(viewModel.streamingReasoningKey(SID), true)
        viewModel.setReasoningExpanded("other-assistant", true)
        coEvery { sessions.deleteSession(SID) } returns listOf(SID)

        viewModel.deleteSession(SID)
        mainDispatcher.scheduler.runCurrent()

        assertFalse(viewModel.turnMessageKeys.containsKey(SID))
        assertFalse(viewModel.toolExpansionOverrides.containsKey("tool-1"))
        assertFalse(viewModel.toolExpansionOverrides.containsKey("toolgroup:tool-1"))
        assertFalse(viewModel.turnExpansionOverrides.containsKey("turn:user-1"))
        assertFalse(viewModel.reasoningExpansionOverrides.containsKey("assistant-1"))
        assertFalse(viewModel.reasoningExpansionOverrides.containsKey(viewModel.streamingReasoningKey(SID)))
        assertEquals(mapOf("other-user" to "turn:other-user"), viewModel.turnMessageKeys[otherSession])
        assertEquals(true, viewModel.toolExpansionOverrides["other-tool"])
        assertEquals(true, viewModel.turnExpansionOverrides["turn:other-user"])
        assertEquals(true, viewModel.reasoningExpansionOverrides["other-assistant"])
    }

    @Test
    fun stopEchoesTheEditedQueuedRequestWhileHistoryIsStillLoading() = runBlocking {
        val historyStarted = CompletableDeferred<Unit>()
        coEvery { persistence.buildHistory(any(), any()) } coAnswers {
            historyStarted.complete(Unit)
            awaitCancellation()
        }
        markSessionBusy()
        val attachment = AgentAttachment("note.txt", "/workspace/note.txt", "/local/note.txt", "text/plain", 2L, false)
        viewModel.enqueueAgentRequest(
            request = "original",
            projectRoot = WORKSPACE,
            targetSessionId = SID,
            clientMessageId = "queued-user",
            inputAttachments = listOf(attachment)
        )
        val queued = viewModel.queuedRequests.value.single()
        viewModel.updateQueuedRequest(queued.id, "edited")
        assertTrue(viewModel.pendingUserMessages[SID].isEmpty())

        viewModel.stopAgent()
        withTimeout(3_000) { historyStarted.await() }
        assertTrue(viewModel.agentStates.value[SID] is AgentUIState.Preparing)
        assertTrue(viewModel.queuedRequests.value.isEmpty())
        assertEquals(PendingUserMessage("queued-user", "edited", listOf(attachment)), viewModel.pendingUserMessages[SID].single())
        viewModel.selectSession("other-session")
        assertTrue(viewModel.pendingUserMessages["other-session"].isEmpty())
        assertFalse(viewModel.pendingUserMessages[SID].isEmpty())
    }

    private fun backgroundTaskNotification(tabId: String) = PendingNotification(
        kind = AgentNotificationKind.BACKGROUND_TASK,
        sourceId = tabId,
        title = "后台构建",
        outcome = NotificationOutcome.COMPLETED,
        exitCode = 0
    )

    private suspend fun markSessionBusy() {
        val started = CompletableDeferred<Unit>()
        coEvery { sessions.getSessionById(SID) } coAnswers {
            if (started.complete(Unit)) awaitCancellation()
            null
        }
        val job = viewModel.executeAgentRequestStream("busy", projectRoot = WORKSPACE, targetSessionId = SID, executionTarget = target)
        withTimeout(3_000) { started.await() }
        assertTrue(job.isActive)
    }

    /**
     * 其余构造依赖与本路径无关，一律 relaxed mock；只有依赖的 Flow 需要桩成会发值/能挂住的对象，
     * 否则 init 里的 collect 立刻空转或拿到 null。
     */
    private fun newViewModel(): AIAgentViewModel = AIAgentViewModel(
        executionEnvironment = environment,
        agentWorkflow = mockk(relaxed = true),
        toolRegistry = mockk(relaxed = true),
        agentEngine = mockk(relaxed = true),
        agentMessageDao = messageDao,
        agentDatabase = mockk(relaxed = true) {
            every { subagentRunDao() } returns mockk<SubagentRunDao>(relaxed = true)
        },
        chatSessionDao = mockk(relaxed = true),
        llmCallRecordDao = mockk(relaxed = true),
        modelCostCalculator = mockk(relaxed = true),
        aiProviderRepository = mockk(relaxed = true),
        defaultModelSettingsRepository = mockk(relaxed = true),
        modelReasoningEffortRepository = mockk(relaxed = true),
        toolPermissionManager = mockk(relaxed = true),
        askUserQuestionManager = mockk(relaxed = true),
        containerEngine = mockk(relaxed = true),
        sessionUseCase = sessions,
        messagePersistenceUseCase = persistence,
        agentChatRequestBus = mockk(relaxed = true) {
            coEvery { receiveOrNull(any()) } coAnswers { awaitCancellation() }
        },
        agentRunStateStore = mockk(relaxed = true),
        planApprovalManager = mockk(relaxed = true),
        terminalSessionManager = mockk<TerminalSessionManager>(relaxed = true).also { m ->
            every { m.tabFinishedEvents } returns MutableSharedFlow()
            every { m.tabs } returns MutableStateFlow(emptyList())
        },
        remoteTerminalSessionManager = mockk(relaxed = true) {
            every { tabs } returns MutableStateFlow(emptyList())
        },
        terminalSessionProvider = mockk<TerminalSessionProvider>(relaxed = true).also { m ->
            every { m.tabFinishedEvents } returns tabFinishedEvents
        },
        slashCommandRegistry = mockk(relaxed = true) {
            // init 里 _currentWorkspace.collect 会立刻触发 refresh()：真实实现会扫技能目录。
            coEvery { refresh() } just runs
            every { resolve(any()) } returns null
        },
        fileMentionRepository = mockk(relaxed = true),
        checkpointManager = mockk(relaxed = true),
        checkpointDao = mockk(relaxed = true),
        backupManager = mockk(relaxed = true),
        mcpManager = mockk(relaxed = true),
        agentSoundSettings = mockk(relaxed = true),
        generalSettingsRepository = mockk(relaxed = true),
        keepaliveSettings = mockk(relaxed = true),
        subAgentEventBus = SubAgentEventBus(),
        backgroundTaskLifecycleBus = lifecycleBus,
        agentNotificationCenter = notificationCenter,
        agentDefinitionRepository = mockk(relaxed = true),
        todoItemDao = mockk(relaxed = true),
        fileAccess = mockk<FileAccessProvider>(relaxed = true) {
            every { exists("~/workspace") } returns true
            every { isDirectory("~/workspace") } returns true
        },
        fileChangeHub = mockk(relaxed = true),
        workspaceWriteSignal = mockk(relaxed = true) { every { writes } returns MutableSharedFlow() },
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
        containerOsDetector = mockk(relaxed = true) { every { osMap } returns MutableStateFlow(emptyMap()) },
        liveNotificationSettings = mockk(relaxed = true) { every { enabledFlow } returns MutableStateFlow(false) },
        agentLiveNotificationManager = mockk(relaxed = true),
        approvalNotificationSettings = mockk(relaxed = true) { every { enabledFlow } returns MutableStateFlow(false) },
        agentApprovalNotificationManager = mockk(relaxed = true),
        context = mockk<Context>(relaxed = true) {
            every { getSystemService(Context.POWER_SERVICE) } returns mockk<PowerManager>(relaxed = true)
        }
    )
}
