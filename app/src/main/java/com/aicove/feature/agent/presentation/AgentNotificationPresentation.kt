package com.aicove.feature.agent.presentation

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.NotificationCompat
import android.app.PendingIntent
import android.content.Intent
import com.aicove.MainActivity
import com.aicove.R
import com.aicove.feature.agent.domain.tool.PendingToolPermission
import com.aicove.feature.agent.domain.tool.mode.PlanApprovalRequest
import com.aicove.feature.agent.domain.tool.question.PendingUserQuestion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

internal fun observeApprovalSessionIds(
    awaitingPermission: StateFlow<Set<String>>,
    pendingQuestion: StateFlow<PendingUserQuestion?>,
    pendingPlan: StateFlow<PlanApprovalRequest?>,
    scope: CoroutineScope
): StateFlow<Set<String>> = combine(awaitingPermission, pendingQuestion, pendingPlan) { awaiting, question, plan ->
    buildSet {
        addAll(awaiting)
        question?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
        plan?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
}.stateIn(scope, SharingStarted.Eagerly, emptySet())

internal fun Context.agentCompleteNotificationBody(userRequest: String): String {
    if (userRequest.startsWith(BACKGROUND_NOTIFICATION_PREFIX)) {
        val titles = TASK_NOTIFICATION_TITLE_REGEX.findAll(userRequest)
            .map { it.groupValues[1] }
            .filter { it.isNotBlank() }
            .toList()
        return when {
            titles.isEmpty() -> getString(R.string.agent_complete_notification_body)
            titles.size == 1 -> getString(R.string.agent_complete_notification_background_body, titles.first())
            else -> getString(R.string.agent_complete_notification_background_multi_body, titles.size)
        }
    }
    return userRequest.ifBlank { getString(R.string.agent_complete_notification_body) }
}

internal fun Context.showAgentCompletedNotification(userRequest: String) {
    val openAppIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_IMMUTABLE
    )
    val notification = NotificationCompat.Builder(this, AGENT_COMPLETE_CHANNEL)
        .setSmallIcon(android.R.drawable.ic_menu_info_details)
        .setContentTitle(getString(R.string.agent_complete_notification_title))
        .setContentText(agentCompleteNotificationBody(userRequest))
        .setContentIntent(openAppIntent)
        .setAutoCancel(true)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .build()
    runCatching { NotificationManagerCompat.from(this).notify(AGENT_COMPLETE_NOTIFICATION_ID, notification) }
        .onFailure { com.aicove.core.util.FileLogger.e("AIAgentViewModel", "发送 agent 完成通知失败", it) }
}

internal fun isAppInForeground(): Boolean = ProcessLifecycleOwner.get().lifecycle.currentState
    .isAtLeast(Lifecycle.State.STARTED)
