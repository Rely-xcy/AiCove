package com.aicove.feature.agent.presentation

import android.content.Context
import com.aicove.R

/**
 * 失败文案：服务端给了类型码（如拒答/上下文超限）时用本地化说明，
 * 并附上服务端的具体理由（如果有）；无类型码时直接展示原错误文本。
 *
 * 独立成文件而不是留在 ViewModel 里：AIAgentViewModel 已超单文件行数上限，
 * 架构门禁要求存量文件只许变短，新增逻辑不能继续堆在那一个类里。
 */
internal fun Context.agentFailureText(error: String, reasonCode: String?): String {
    val localized = when (reasonCode) {
        // Gemini 的 finishReason 全大写，这几种与 Anthropic 的 refusal 同义（内容策略拦截）。
        "refusal", "SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII" ->
            getString(R.string.agent_stop_refusal)
        "model_context_window_exceeded" -> getString(R.string.agent_stop_context_exceeded)
        // 服务端过载：服务商原文（含 CPU 占比）会拼在下面，这里只补一句人能看懂的结论与出路。
        "server_overloaded" -> getString(R.string.agent_stop_server_overloaded)
        else -> null
    } ?: return error
    return if (error.isBlank()) localized else "$localized\n$error"
}
