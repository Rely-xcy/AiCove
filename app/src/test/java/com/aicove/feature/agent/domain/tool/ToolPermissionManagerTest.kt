package com.aicove.feature.agent.domain.tool

import com.aicove.feature.agent.domain.permission.PermissionChoice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多会话并行授权语义：不同会话可同时挂起各自的授权请求（互不阻塞），
 * 侧边栏据 [ToolPermissionManager.awaitingSessionIds] 点亮，弹窗按插入顺序逐个展示，
 * resolve 按请求 id 精确唤醒对应会话。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ToolPermissionManagerTest {

    private fun req(
        id: String,
        sessionId: String,
        toolName: String = "Bash",
        summary: String = "",
        origin: String = PendingToolPermission.ORIGIN_CHAT
    ) = PendingToolPermission(
        id = id,
        toolName = toolName,
        title = "确认执行工具",
        summary = summary,
        details = "",
        argsPreview = "",
        sessionId = sessionId,
        origin = origin
    )

    @Test
    fun twoSessionsPendSimultaneously_resolveByIdTargetsCorrectSession() = runBlocking {
        val mgr = ToolPermissionManager()

        val d1 = async { mgr.awaitApproval(req("id1", "s1")) }
        val d2 = async { mgr.awaitApproval(req("id2", "s2")) }

        withTimeout(1000) { while (mgr.awaitingSessionIds.value.size < 2) yield() }

        // 两个会话都点亮，互不阻塞
        assertEquals(setOf("s1", "s2"), mgr.awaitingSessionIds.value)
        // 弹窗展示最早进入的请求
        assertEquals("id1", mgr.pendingRequest.value?.id)
        // 按会话查询待决请求
        assertEquals("id2", mgr.pendingForSession("s2")?.id)

        // 先解决 s2（乱序），只唤醒 s2
        mgr.resolve("id2", PermissionChoice.ONCE)
        assertEquals(PermissionChoice.ONCE, d2.await())

        withTimeout(1000) { while (mgr.awaitingSessionIds.value != setOf("s1")) yield() }
        assertEquals("id1", mgr.pendingRequest.value?.id)
        assertNull(mgr.pendingForSession("s2"))

        mgr.resolve("id1", PermissionChoice.ALWAYS)
        assertEquals(PermissionChoice.ALWAYS, d1.await())

        assertNull(mgr.pendingRequest.value)
        assertTrue(mgr.awaitingSessionIds.value.isEmpty())
    }

    @Test
    fun cancelledRequest_oldIdDoesNotApproveSameSessionReplacement() = runTest {
        val mgr = ToolPermissionManager()
        val oldRequest = req("old-id", "s1")
        val old = async { mgr.awaitApproval(oldRequest) }
        runCurrent()
        assertEquals(oldRequest, mgr.pendingRequest.value)

        old.cancelAndJoin()
        assertNull(mgr.pendingRequest.value)
        assertTrue(mgr.awaitingSessionIds.value.isEmpty())

        val replacementRequest = req("new-id", "s1")
        val replacement = async { mgr.awaitApproval(replacementRequest) }
        runCurrent()
        assertEquals(oldRequest.toolName, replacementRequest.toolName)

        mgr.resolve(oldRequest.id, PermissionChoice.ONCE)
        runCurrent()

        assertTrue(replacement.isActive)
        assertEquals(replacementRequest, mgr.pendingRequest.value)
        assertEquals(replacementRequest, mgr.pendingForSession("s1"))
        assertEquals(setOf("s1"), mgr.awaitingSessionIds.value)

        mgr.resolve(replacementRequest.id, PermissionChoice.ONCE)
        assertEquals(PermissionChoice.ONCE, replacement.await())
        assertNull(mgr.pendingRequest.value)
        assertTrue(mgr.awaitingSessionIds.value.isEmpty())
    }

    @Test
    fun resolveUnknownId_isNoop() = runBlocking {
        val mgr = ToolPermissionManager()
        val d1 = async { mgr.awaitApproval(req("id1", "s1")) }
        withTimeout(1000) { while (mgr.pendingRequest.value == null) yield() }

        mgr.resolve("nonexistent", PermissionChoice.REJECT)
        // 原请求仍挂起
        assertTrue(d1.isActive)
        assertEquals("id1", mgr.pendingRequest.value?.id)

        mgr.resolve("id1", PermissionChoice.REJECT)
        assertEquals(PermissionChoice.REJECT, d1.await())
    }

    @Test
    fun userCanResolveChatRequestAndRootAlwaysChoiceIsRejectedWithoutCompleting() = runTest {
        val mgr = ToolPermissionManager()
        val normal = req("chat-call", "chat-session")
        val normalWaiter = async { mgr.awaitApproval(normal) }
        runCurrent()

        assertTrue(mgr.resolveByUser(normal.id, PermissionChoice.ALWAYS))
        assertEquals(PermissionChoice.ALWAYS, normalWaiter.await())

        val root = req(
            id = "root-always",
            sessionId = "host-session",
            toolName = "Root",
            summary = "am force-stop com.example.app",
            origin = PendingToolPermission.ORIGIN_HOST_APPROVAL
        )
        val rootWaiter = async { mgr.awaitApproval(root) }
        runCurrent()

        assertFalse(mgr.resolveByUser(root.id, PermissionChoice.ALWAYS))
        assertTrue(rootWaiter.isActive)
        assertEquals(root, mgr.pendingRequest.value)
        assertTrue(mgr.resolveByUser(root.id, PermissionChoice.REJECT))
        assertEquals(PermissionChoice.REJECT, rootWaiter.await())
        assertFalse(mgr.consumeRootWriteApproval(root.id, root.sessionId, root.summary))
    }

    @Test
    fun pluginActorsOnlyResolveTheirOwnOriginAndCannotResolveRoot() = runTest {
        val mgr = ToolPermissionManager()
        val chat = req("chat", "s-chat")
        val chatWaiter = async { mgr.awaitApproval(chat) }
        val plugin = req("plugin", "s-plugin", origin = PendingToolPermission.ORIGIN_PLUGIN)
        val pluginWaiter = async { mgr.awaitApproval(plugin) }
        val rootPlugin = req(
            id = "plugin-root",
            sessionId = "s-plugin-root",
            toolName = "Root",
            summary = "am force-stop com.example.app",
            origin = PendingToolPermission.ORIGIN_PLUGIN
        )
        val rootPluginWaiter = async { mgr.awaitApproval(rootPlugin) }
        val rootChat = req(
            id = "chat-root",
            sessionId = "s-chat-root",
            toolName = "Root",
            summary = "input tap 10 20",
            origin = PendingToolPermission.ORIGIN_CHAT
        )
        val rootChatWaiter = async { mgr.awaitApproval(rootChat) }
        runCurrent()

        assertFalse(mgr.resolveByUser("plugin", PermissionChoice.ONCE))
        assertFalse(mgr.resolveByUser("plugin-root", PermissionChoice.ONCE))
        assertFalse(mgr.resolveByPlugin("chat", PermissionChoice.ONCE))
        assertFalse(mgr.resolveByPluginChat("plugin", PermissionChoice.ONCE))
        assertFalse(mgr.resolveByPlugin("plugin-root", PermissionChoice.ONCE))
        assertFalse(mgr.resolveByPluginChat("chat-root", PermissionChoice.ONCE))
        assertTrue(chatWaiter.isActive)
        assertTrue(pluginWaiter.isActive)
        assertTrue(rootPluginWaiter.isActive)
        assertTrue(rootChatWaiter.isActive)

        assertEquals(plugin, mgr.pendingForPluginSession("s-plugin"))
        assertEquals(rootPlugin, mgr.pendingForPluginSession("s-plugin-root"))
        assertNull(mgr.pendingForPluginSession("s-chat"))
        assertFalse("plugin-only approval must not appear in chat UI", mgr.awaitingSessionIds.value.contains("s-plugin"))

        assertTrue(mgr.resolveByPluginChat("chat", PermissionChoice.ONCE))
        assertTrue(mgr.resolveByPlugin("plugin", PermissionChoice.ONCE))
        assertEquals(PermissionChoice.ONCE, chatWaiter.await())
        assertEquals(PermissionChoice.ONCE, pluginWaiter.await())

        assertTrue(mgr.resolveByUser("chat-root", PermissionChoice.REJECT))
        assertEquals(PermissionChoice.REJECT, rootChatWaiter.await())
        // Root plugin request has no permitted plugin resolver; cancel the test waiter after verifying refusal.
        rootPluginWaiter.cancelAndJoin()
    }

    @Test
    fun pluginCannotApproveRootOrVirtualScreenStart() = runTest {
        val manager = ToolPermissionManager()
        val root = req(
            id = "plugin-root",
            sessionId = "plugin-session",
            toolName = "Root",
            summary = "input tap 1 2",
            origin = PendingToolPermission.ORIGIN_PLUGIN
        )
        val screen = req(
            id = "plugin-vscreen",
            sessionId = "plugin-session",
            toolName = "vscreen_start",
            origin = PendingToolPermission.ORIGIN_PLUGIN
        )
        val rootWaiter = async { manager.awaitApproval(root) }
        val screenWaiter = async { manager.awaitApproval(screen) }
        runCurrent()

        assertFalse(manager.resolveByPlugin(root.id, PermissionChoice.ONCE))
        assertFalse(manager.resolveByPlugin(screen.id, PermissionChoice.ONCE))
        assertFalse(manager.resolveByPlugin(root.id, PermissionChoice.ALWAYS))
        assertFalse(manager.resolveByPlugin(screen.id, PermissionChoice.ALWAYS))
        assertTrue(rootWaiter.isActive)
        assertTrue(screenWaiter.isActive)

        rootWaiter.cancelAndJoin()
        screenWaiter.cancelAndJoin()
    }

    @Test
    fun hostRoutedVirtualScreenStartIsVisibleAndRequiresUserOnceApproval() = runTest {
        val mgr = ToolPermissionManager()
        val request = req(
            id = "host-vscreen-start",
            sessionId = "plugin:example",
            toolName = "vscreen_start",
            origin = PendingToolPermission.ORIGIN_HOST_APPROVAL
        )
        val waiter = async { mgr.awaitApproval(request) }
        runCurrent()

        assertEquals(request, mgr.pendingRequest.value)
        assertEquals(setOf(request.sessionId), mgr.awaitingSessionIds.value)
        assertFalse(mgr.resolveByPlugin(request.id, PermissionChoice.ONCE))
        assertFalse(mgr.resolveByPluginChat(request.id, PermissionChoice.ONCE))
        assertTrue(waiter.isActive)
        assertTrue(mgr.resolveByUser(request.id, PermissionChoice.ONCE))
        assertEquals(PermissionChoice.ONCE, waiter.await())
        assertFalse(mgr.consumeRootWriteApproval(request.id, request.sessionId, request.summary))
    }

    @Test
    fun hostApprovalIsVisibleAndRootOnceCredentialIsExactSingleUse() = runTest {
        val mgr = ToolPermissionManager()
        val request = req(
            id = "host-root",
            sessionId = "device-session",
            toolName = "Root",
            summary = "am force-stop com.example.app",
            origin = PendingToolPermission.ORIGIN_HOST_APPROVAL
        )
        val waiter = async { mgr.awaitApproval(request) }
        runCurrent()

        assertEquals(request, mgr.pendingRequest.value)
        assertEquals(setOf("device-session"), mgr.awaitingSessionIds.value)
        assertFalse(mgr.resolveByPlugin(request.id, PermissionChoice.ONCE))
        assertFalse(mgr.resolveByPluginChat(request.id, PermissionChoice.ONCE))
        assertTrue(waiter.isActive)
        assertTrue(mgr.resolveByUser(request.id, PermissionChoice.ONCE))
        assertEquals(PermissionChoice.ONCE, waiter.await())

        assertFalse(mgr.consumeRootWriteApproval("wrong-id", request.sessionId, request.summary))
        assertFalse(mgr.consumeRootWriteApproval(request.id, "wrong-session", request.summary))
        assertFalse(mgr.consumeRootWriteApproval(request.id, request.sessionId, "am force-stop com.other.app"))
        // 同一 request id 的会话/命令失配会删除其凭证，后续即使参数正确也不能重放。
        assertFalse(mgr.consumeRootWriteApproval(request.id, request.sessionId, request.summary))

        val second = req(
            id = "host-root-once",
            sessionId = "device-session",
            toolName = "Root",
            summary = "input tap 10 20",
            origin = PendingToolPermission.ORIGIN_CHAT
        )
        val secondWaiter = async { mgr.awaitApproval(second) }
        runCurrent()
        assertTrue(mgr.resolveByUser(second.id, PermissionChoice.ONCE))
        assertEquals(PermissionChoice.ONCE, secondWaiter.await())
        assertTrue(mgr.consumeRootWriteApproval(second.id, second.sessionId, second.summary))
        assertFalse(mgr.consumeRootWriteApproval(second.id, second.sessionId, second.summary))

        val commandBound = req(
            id = "host-root-command-bound",
            sessionId = "device-session",
            toolName = "Root",
            summary = "am force-stop com.example.app",
            origin = PendingToolPermission.ORIGIN_HOST_APPROVAL
        )
        val commandBoundWaiter = async { mgr.awaitApproval(commandBound) }
        runCurrent()
        assertTrue(mgr.resolveByUser(commandBound.id, PermissionChoice.ONCE))
        assertEquals(PermissionChoice.ONCE, commandBoundWaiter.await())
        assertFalse(
            mgr.consumeRootWriteApproval(commandBound.id, commandBound.sessionId, "am force-stop com.other.app")
        )
        assertFalse(mgr.consumeRootWriteApproval(commandBound.id, commandBound.sessionId, commandBound.summary))
    }
}
