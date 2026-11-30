package com.aicove.feature.agent.presentation

import android.content.Context
import com.aicove.R
import com.aicove.feature.agent.domain.model.ChatSession
import com.aicove.feature.agent.domain.tool.PendingToolPermission
import com.aicove.feature.agent.domain.tool.mode.PlanApprovalRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted

internal fun observePendingToolPermissionSessionTitle(
    pending: StateFlow<PendingToolPermission?>,
    roots: StateFlow<List<ChatSession>>,
    subSessions: StateFlow<Map<String, List<ChatSession>>>,
    context: Context,
    scope: CoroutineScope
): StateFlow<String> = combine(pending, roots, subSessions) { request, rootSessions, childSessions ->
    val sessionId = request?.sessionId.orEmpty()
    if (sessionId.isBlank()) return@combine ""
    val title = rootSessions.firstOrNull { it.id == sessionId }?.title
        ?: childSessions.values.asSequence().flatten().firstOrNull { it.id == sessionId }?.title
    title?.takeIf { it.isNotBlank() }
        ?: if (request?.origin == PendingToolPermission.ORIGIN_HOST_APPROVAL) {
            context.getString(R.string.permission_plugin_device_operation)
        } else {
            ""
        }
}.stateIn(scope, SharingStarted.Eagerly, "")

internal fun observePendingPlanApprovalSessionTitle(
    pending: StateFlow<PlanApprovalRequest?>,
    roots: StateFlow<List<ChatSession>>,
    subSessions: StateFlow<Map<String, List<ChatSession>>>,
    scope: CoroutineScope
): StateFlow<String> = combine(pending, roots, subSessions) { request, rootSessions, childSessions ->
    val sessionId = request?.sessionId.orEmpty()
    if (sessionId.isBlank()) return@combine ""
    (rootSessions.firstOrNull { it.id == sessionId }?.title
        ?: childSessions.values.asSequence().flatten().firstOrNull { it.id == sessionId }?.title).orEmpty()
}.stateIn(scope, SharingStarted.Eagerly, "")

internal fun observeApprovalSessionIds(
    awaitingPermission: StateFlow<Set<String>>,
    pendingQuestion: StateFlow<com.aicove.feature.agent.domain.tool.question.PendingUserQuestion?>,
    pendingPlan: StateFlow<PlanApprovalRequest?>,
    scope: CoroutineScope
): StateFlow<Set<String>> = combine(awaitingPermission, pendingQuestion, pendingPlan) { awaiting, question, plan ->
    buildSet {
        addAll(awaiting)
        question?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
        plan?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
}.stateIn(scope, SharingStarted.Eagerly, emptySet())
