package com.aicove.feature.agent.domain.tool.vscreen

import com.aicove.feature.agent.domain.model.AgentContext
import com.aicove.feature.agent.domain.tool.AbstractContextualTool
import com.aicove.feature.agent.domain.tool.ParameterType
import com.aicove.feature.agent.domain.tool.ToolCapability
import com.aicove.feature.agent.domain.tool.ToolParameter
import com.aicove.feature.agent.domain.tool.ToolResult
import com.aicove.feature.agent.domain.vscreen.VirtualScreenManager
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject

/**
 * 销毁虚拟屏并收回会话授权。
 *
 * 收尾必须显式调用（设计 §3.3）：屏不销毁会一直占着 displayId 与截图目录；
 * 授权也随 stop 失效，下次要重新确认。
 */
class VsStopTool @Inject constructor(
    private val manager: VirtualScreenManager
) : AbstractContextualTool() {

    override val name = "vscreen_stop"

    override val description =
        "销毁虚拟屏并收回本会话的虚拟屏授权。测试结束后必须调用，否则屏会一直存活。"

    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override val parameters: Map<String, ToolParameter> = emptyMap()

    override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
        val sessionId = context.sessionId
        val result = manager.stop(sessionId)
        return result.fold(
            onSuccess = {
                // manager 成功返回即表示调用者拥有的屏已从本进程状态中释放；不回读全局 current，
                // 避免并发的新会话屏被误报为本会话残留或暴露其存在。
                ToolResult.Success(
                    JsonPrimitive("本会话虚拟屏已销毁（系统侧 display 释放是异步的，未回读），本会话授权已收回。")
                )
            },
            onFailure = { ToolResult.Error(it.message ?: "销毁虚拟屏失败", code = "VSCREEN_STOP_FAILED") }
        )
    }
}
