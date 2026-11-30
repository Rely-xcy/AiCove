package com.aicove.feature.agent.domain.tool

import com.aicove.feature.agent.domain.permission.PermissionChoice
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object HostDeviceApprovalPolicy {
    const val ROOT_TOOL_NAME = "Root"
    const val VSCREEN_START_TOOL_NAME = "vscreen_start"

    fun requiresUserApproval(toolName: String): Boolean =
        toolName == ROOT_TOOL_NAME || toolName == VSCREEN_START_TOOL_NAME
}

@Singleton
class ToolPermissionManager @Inject constructor() {
    /**
     * 所有待决授权请求，按插入顺序保存（key = 请求 id）。多会话并行时每个会话可各自挂起一个请求，
     * 互不阻塞——这样侧边栏才能同时点亮所有等待授权的会话。同一会话内的权限请求由 workflow 串行处理，
     * 故一个会话在此表中至多出现一次。
     */
    private val pending = LinkedHashMap<String, Entry>()
    private val rootWriteApprovals = HashMap<String, RootWriteApproval>()
    private val lock = Any()

    /** 弹窗展示用：当前应展示的单个用户可见请求（取最早进入的），解决后自动切到下一个。 */
    private val _pendingRequest = MutableStateFlow<PendingToolPermission?>(null)
    val pendingRequest: StateFlow<PendingToolPermission?> = _pendingRequest.asStateFlow()

    private val _allPending = MutableStateFlow<List<PendingToolPermission>>(emptyList())
    val allPending: StateFlow<List<PendingToolPermission>> = _allPending.asStateFlow()

    /** 侧边栏用：当前正在等待授权的聊天/宿主确认会话 id 集合。 */
    private val _awaitingSessionIds = MutableStateFlow<Set<String>>(emptySet())
    val awaitingSessionIds: StateFlow<Set<String>> = _awaitingSessionIds.asStateFlow()

    /** 挂起等待授权选择（拒绝/本次/始终）。不同会话可并行挂起，互不阻塞。 */
    suspend fun awaitApproval(request: PendingToolPermission): PermissionChoice {
        val decision = CompletableDeferred<PermissionChoice>()
        synchronized(lock) {
            rootWriteApprovals.remove(request.id)
            pending[request.id] = Entry(request, decision)
            publish()
        }
        try {
            return decision.await()
        } finally {
            synchronized(lock) {
                // 只移除本次等待对应的 Entry，避免相同 id 的后续请求被旧 waiter 清掉。
                if (pending[request.id]?.decision === decision) pending.remove(request.id)
                publish()
            }
        }
    }

    /**
     * 用户本人回传选择。只有聊天 UI 与宿主审批来源可使用；Root 与虚拟屏启动仅能拒绝或单次放行。
     * Root 的单次放行同时签发短时凭证，按请求 id、会话 id、原始命令精确绑定。
     */
    fun resolveByUser(id: String, choice: PermissionChoice): Boolean = synchronized(lock) {
        val entry = pending[id] ?: return@synchronized false
        val request = entry.request
        if (!isUserVisibleOrigin(request.origin)) return@synchronized false
        val requiresUser = requestRequiresUserApproval(entry.request)
        if (requiresUser && choice != PermissionChoice.ONCE && choice != PermissionChoice.REJECT) {
            return@synchronized false
        }
        if (entry.decision.isCompleted) return@synchronized false

        val now = System.nanoTime()
        rootWriteApprovals.entries.removeAll { !it.value.isValidAt(now) }
        rootWriteApprovals.remove(id)
        if (request.toolName == HostDeviceApprovalPolicy.ROOT_TOOL_NAME && choice == PermissionChoice.ONCE) {
            rootWriteApprovals[id] = RootWriteApproval(
                sessionId = request.sessionId,
                command = request.summary,
                issuedAtNanos = now
            )
        }
        if (!entry.decision.complete(choice)) {
            rootWriteApprovals.remove(id)
            return@synchronized false
        }
        true
    }

    /** 插件回传选择：只接受 PLUGIN 来源，且插件永远不能批准 Root 或启动虚拟屏。 */
    fun resolveByPlugin(id: String, choice: PermissionChoice): Boolean =
        resolveFromActor(id, choice, PendingToolPermission.ORIGIN_PLUGIN)

    /** 插件聊天 UI 回传选择：只接受 CHAT 来源，且插件聊天永远不能批准 Root 或启动虚拟屏。 */
    fun resolveByPluginChat(id: String, choice: PermissionChoice): Boolean =
        resolveFromActor(id, choice, PendingToolPermission.ORIGIN_CHAT)

    /**
     * 原子消费 Root 写授权。任何失配或过期尝试都会烧毁该 request id 的凭证，避免改命令/改会话后重试；
     * 只有完全匹配的首次消费返回 true。
     */
    fun consumeRootWriteApproval(id: String, sessionId: String, command: String): Boolean = synchronized(lock) {
        val now = System.nanoTime()
        rootWriteApprovals.entries.removeAll { !it.value.isValidAt(now) }
        val approval = rootWriteApprovals.remove(id) ?: return@synchronized false
        approval.isValidAt(now) && approval.sessionId == sessionId && approval.command == command
    }

    /** 兼容现有聊天 UI/通知调用点；新调用方应显式使用 [resolveByUser]。 */
    fun resolve(id: String, choice: PermissionChoice) {
        resolveByUser(id, choice)
    }

    private fun resolveFromActor(
        id: String,
        choice: PermissionChoice,
        expectedOrigin: String
    ): Boolean = synchronized(lock) {
        val entry = pending[id] ?: return@synchronized false
        if (entry.request.origin != expectedOrigin) return@synchronized false
        if (requestRequiresUserApproval(entry.request)) return@synchronized false
        entry.decision.complete(choice)
    }

    /** 取某会话当前的用户可见待决请求（stopAgent 停止单个会话时用，避免误取其它会话的弹窗）。 */
    fun pendingForSession(sessionId: String): PendingToolPermission? =
        synchronized(lock) {
            pending.values.firstOrNull {
                it.request.sessionId == sessionId && isUserVisibleOrigin(it.request.origin)
            }?.request
        }

    fun pendingForPluginSession(sessionId: String): PendingToolPermission? =
        synchronized(lock) {
            pending.values.firstOrNull {
                it.request.sessionId == sessionId && it.request.origin == PendingToolPermission.ORIGIN_PLUGIN
            }?.request
        }

    /** 在持锁区内调用：把内部表投影到对外 StateFlow。 */
    private fun publish() {
        val all = pending.values.map { it.request }
        val userVisible = all.filter { isUserVisibleOrigin(it.origin) }
        _allPending.value = all
        _pendingRequest.value = userVisible.firstOrNull()
        _awaitingSessionIds.value = userVisible.mapNotNull { it.sessionId.ifBlank { null } }.toSet()
    }

    private fun requestRequiresUserApproval(request: PendingToolPermission): Boolean =
        HostDeviceApprovalPolicy.requiresUserApproval(request.toolName)

    private fun isUserVisibleOrigin(origin: String): Boolean =
        origin == PendingToolPermission.ORIGIN_CHAT ||
            origin == PendingToolPermission.ORIGIN_HOST_APPROVAL

    private class Entry(
        val request: PendingToolPermission,
        val decision: CompletableDeferred<PermissionChoice>
    )

    private data class RootWriteApproval(
        val sessionId: String,
        val command: String,
        val issuedAtNanos: Long
    ) {
        fun isValidAt(nowNanos: Long): Boolean {
            val ageNanos = nowNanos - issuedAtNanos
            return ageNanos >= 0L && ageNanos < ROOT_WRITE_APPROVAL_TTL_NANOS
        }
    }

    private companion object {
        /** Root/虚拟屏一次性凭证只在审批后短时有效，避免延迟/遗留调用造成授权扩散。 */
        const val ROOT_WRITE_APPROVAL_TTL_NANOS = 2L * 60L * 1_000_000_000L
    }
}
