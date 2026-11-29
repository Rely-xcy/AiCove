package com.aicove.feature.agent.domain.workflow

import com.aicove.feature.agent.domain.model.ToolPermissionPolicy
import com.aicove.feature.agent.domain.permission.PermissionReviewDecision
import com.aicove.feature.agent.domain.permission.ToolPermissionPolicyEngine

/**
 * 工具自己声明的自动批准能否跳过引擎 ASK：项目规则快照不完整时不能跳过，
 * 否则可能漏掉未能读取的项目 DENY 规则。
 */
internal fun autoApproveSkipsAsk(
    policy: ToolPermissionPolicy,
    eval: ToolPermissionPolicyEngine.EvalResult
): Boolean = policy == ToolPermissionPolicy.AUTO_APPROVE && !eval.rulesUnconfirmed

/** Root 和首次建立虚拟屏会话的授权必须来自用户本人；插件只能批准普通 ASK 工具。 */
internal fun pluginReviewMaySkipUserApproval(
    toolName: String,
    decision: PermissionReviewDecision
): Boolean = decision == PermissionReviewDecision.ALLOW &&
    toolName != ToolPermissionPolicyEngine.ROOT_TOOL &&
    toolName != ToolPermissionPolicyEngine.VSCREEN_START_TOOL
