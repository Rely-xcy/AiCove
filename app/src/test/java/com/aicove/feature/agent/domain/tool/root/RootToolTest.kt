package com.aicove.feature.agent.domain.tool.root

import android.content.Context
import com.aicove.R
import com.aicove.feature.agent.domain.model.AgentContext
import com.aicove.feature.agent.domain.tool.ToolPermissionManager
import com.aicove.feature.agent.domain.tool.ToolResult
import com.aicove.feature.agent.domain.vscreen.RootShell
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Root 的授权闸门测试不依赖宿主 root 或设备。 */
class RootToolTest {

    private val context = mockk<Context>().apply {
        every { getString(R.string.tool_root_permission_title) } returns "确认执行 root 命令"
        every { getString(R.string.tool_root_permission_details, *anyVararg()) } returns "超时：30 秒"
        every { getString(R.string.tool_root_permission_impact_read_only) } returns "只读"
        every { getString(R.string.tool_root_permission_impact_state_change) } returns "改变设备运行状态"
        every { getString(R.string.tool_root_permission_impact_staging_write) } returns "受控暂存写"
        every { getString(R.string.tool_root_permission_impact_hard_deny) } returns "硬拒绝"
    }

    private val rootShell = mockk<RootShell>()
    private val permissionManager = mockk<ToolPermissionManager>()
    private val tool = RootTool(rootShell, context, permissionManager)

    private fun agentContext(sessionId: String? = "session-1", requestId: String? = "request-1") = AgentContext(
        currentFile = null,
        selectedCode = null,
        projectRoot = "",
        language = null,
        sessionId = sessionId,
        toolPermissionRequestId = requestId
    )

    private fun stateChange(command: String = "am force-stop com.example.app") =
        mapOf("command" to JsonPrimitive(command))

    @Test
    fun `工具名与参数契约`() {
        assertEquals("Root", tool.name)
        assertTrue(tool.parameters.containsKey("command"))
        assertTrue(tool.parameters.containsKey("timeout"))
        assertEquals(true, tool.parameters["command"]?.required)
    }

    @Test
    fun `授权弹窗带上命令与超时`() {
        val request = tool.buildPermissionRequest(
            callId = "call-1",
            args = mapOf("command" to JsonPrimitive("dumpsys display"), "timeout" to JsonPrimitive(30)),
            argsPreview = "dumpsys display"
        )
        assertEquals("Root", request.toolName)
        assertEquals("dumpsys display", request.summary)
        assertTrue(request.details.contains("30 秒"))
    }

    @Test
    fun `缺少 command 时直接报参数错误`() = runBlocking {
        val result = tool.execute(emptyMap())
        assertTrue(result is ToolResult.Error)
    }

    @Test
    fun `只读命令无需授权仍可执行`() = runBlocking {
        val command = "getprop ro.build.version.sdk"
        coEvery { rootShell.isAvailable() } returns true
        coEvery { rootShell.run(command, any()) } returns RootShell.Result("35", 0)

        val result = tool.execute(mapOf("command" to JsonPrimitive(command)))

        assertTrue(result is ToolResult.Success)
        io.mockk.verify(exactly = 0) { permissionManager.consumeRootWriteApproval(any(), any(), any()) }
        coVerify(exactly = 1) { rootShell.run(command, any()) }
    }

    @Test
    fun `只读命令 root 不可用时返回 root 错误而非授权错误`() = runBlocking {
        coEvery { rootShell.isAvailable() } returns false
        coEvery { rootShell.unavailableReason() } returns "root unavailable"

        val result = tool.execute(mapOf("command" to JsonPrimitive("dumpsys display"))) as ToolResult.Error

        assertEquals("ROOT_NOT_AVAILABLE", result.code)
        io.mockk.verify(exactly = 0) { permissionManager.consumeRootWriteApproval(any(), any(), any()) }
    }

    @Test
    fun `execute 无凭证拒绝状态变更且不调用 root shell`() = runBlocking {
        val result = tool.execute(stateChange()) as ToolResult.Error

        assertEquals("ROOT_USER_APPROVAL_REQUIRED", result.code)
        coVerify(exactly = 0) { rootShell.isAvailable() }
        coVerify(exactly = 0) { rootShell.run(any(), any()) }
        io.mockk.verify(exactly = 0) { permissionManager.consumeRootWriteApproval(any(), any(), any()) }
    }

    @Test
    fun `executeWithContext 缺少请求凭证拒绝状态变更`() = runBlocking {
        val result = tool.executeWithContext(
            stateChange(),
            agentContext(requestId = null)
        ) as ToolResult.Error

        assertEquals("ROOT_USER_APPROVAL_REQUIRED", result.code)
        io.mockk.verify(exactly = 0) { permissionManager.consumeRootWriteApproval(any(), any(), any()) }
        coVerify(exactly = 0) { rootShell.isAvailable() }
        coVerify(exactly = 0) { rootShell.run(any(), any()) }
    }

    @Test
    fun `executeWithContext 合法精确凭证放行一次 Root 状态变更`() = runBlocking {
        val command = "am force-stop com.example.app"
        every { permissionManager.consumeRootWriteApproval(any(), any(), any()) } returns false
        every { permissionManager.consumeRootWriteApproval("request-1", "session-1", command) } returns true
        coEvery { rootShell.isAvailable() } returns true
        coEvery { rootShell.run(any(), any()) } returns RootShell.Result("ok", 0)

        val result = tool.executeWithContext(stateChange(command), agentContext())

        assertTrue(result is ToolResult.Success)
        io.mockk.verify(exactly = 1) {
            permissionManager.consumeRootWriteApproval("request-1", "session-1", command)
        }
        coVerify(exactly = 1) { rootShell.run(command, any()) }
    }

    @Test
    fun `凭证命令不匹配时拒绝且不调用 root shell`() = runBlocking {
        val approvedCommand = "am force-stop com.example.app"
        every { permissionManager.consumeRootWriteApproval(any(), any(), any()) } returns false
        every {
            permissionManager.consumeRootWriteApproval("request-1", "session-1", approvedCommand)
        } returns true

        val result = tool.executeWithContext(
            stateChange("am force-stop com.other.app"),
            agentContext()
        ) as ToolResult.Error

        assertEquals("ROOT_USER_APPROVAL_REQUIRED", result.code)
        io.mockk.verify(exactly = 1) {
            permissionManager.consumeRootWriteApproval("request-1", "session-1", "am force-stop com.other.app")
        }
        coVerify(exactly = 0) { rootShell.isAvailable() }
        coVerify(exactly = 0) { rootShell.run(any(), any()) }
    }

    @Test
    fun `凭证 session 不匹配时拒绝且不调用 root shell`() = runBlocking {
        val command = "am force-stop com.example.app"
        every { permissionManager.consumeRootWriteApproval(any(), any(), any()) } returns false
        every { permissionManager.consumeRootWriteApproval("request-1", "session-1", command) } returns true

        val result = tool.executeWithContext(
            stateChange(command),
            agentContext(sessionId = "other-session")
        ) as ToolResult.Error

        assertEquals("ROOT_USER_APPROVAL_REQUIRED", result.code)
        io.mockk.verify(exactly = 1) {
            permissionManager.consumeRootWriteApproval("request-1", "other-session", command)
        }
        coVerify(exactly = 0) { rootShell.isAvailable() }
        coVerify(exactly = 0) { rootShell.run(any(), any()) }
    }

    @Test
    fun `子命令越权先于授权判定硬拒绝`() = runBlocking {
        val result = tool.executeWithContext(
            mapOf("command" to JsonPrimitive("service call activity 1")),
            agentContext()
        ) as ToolResult.Error

        assertEquals("ROOT_COMMAND_BLOCKED", result.code)
        io.mockk.verify(exactly = 0) { permissionManager.consumeRootWriteApproval(any(), any(), any()) }
        coVerify(exactly = 0) { rootShell.isAvailable() }
    }

    @Test
    fun `会改运行状态的命令在弹窗里标注`() {
        val request = tool.buildPermissionRequest(
            callId = "call-2",
            args = mapOf("command" to JsonPrimitive("am force-stop com.tencent.mm")),
            argsPreview = "am force-stop com.tencent.mm"
        )
        assertTrue(request.details.contains("改变设备运行状态"))
    }
}
