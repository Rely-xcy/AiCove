package com.aicove.feature.agent.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.aicove.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aicove.R
import com.aicove.core.theme.Spacing
import com.aicove.feature.agent.domain.checkpoint.CodeRestoreBlockReason
import com.aicove.feature.agent.presentation.AIAgentViewModel
import com.aicove.feature.agent.presentation.AgentAttachment
import compose.icons.FeatherIcons
import compose.icons.feathericons.FileText
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.RotateCcw

enum class RewindOption {
    RESTORE_CODE_AND_CONVERSATION,
    RESTORE_CONVERSATION,
    RESTORE_CODE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RewindOptionsBottomSheet(
    viewModel: AIAgentViewModel,
    sessionId: String,
    messageId: String,
    promptSnippet: String,
    onFillPrompt: (String, List<AgentAttachment>) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val preview by key(viewModel, sessionId, messageId) {
        remember { viewModel.observeCodeRestorePreview(sessionId, messageId) }.collectAsStateWithLifecycle(initialValue = null)
    }
    val fileTarget = preview?.takeIf { it.blockedBy == null }?.target

    AdaptiveModalBottomSheet(
        onDismissRequest = viewModel::dismissRewindMenu,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.checkpoint_rewind_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )

            if (promptSnippet.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.checkpoint_target_prompt, promptSnippet),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2
                )
            }

            Spacer(modifier = Modifier.height(Spacing.md))

            if (fileTarget != null) {
                OptionRow(
                    icon = FeatherIcons.RotateCcw,
                    title = stringResource(R.string.checkpoint_restore_code_and_conversation),
                    description = stringResource(R.string.checkpoint_restore_code_and_conversation_desc),
                    onClick = { viewModel.executeRewindOption(messageId, RewindOption.RESTORE_CODE_AND_CONVERSATION, fileTarget, onFillPrompt) }
                )
            } else {
                Text(
                    text = stringResource(preview?.blockedBy?.messageRes() ?: R.string.checkpoint_checking_target),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            OptionRow(
                icon = FeatherIcons.MessageSquare,
                title = stringResource(R.string.checkpoint_restore_conversation),
                description = stringResource(R.string.checkpoint_restore_conversation_desc),
                onClick = { viewModel.executeRewindOption(messageId, RewindOption.RESTORE_CONVERSATION, null, onFillPrompt) }
            )

            if (fileTarget != null) {
                OptionRow(
                    icon = FeatherIcons.FileText,
                    title = stringResource(R.string.checkpoint_restore_code),
                    description = stringResource(R.string.checkpoint_restore_code_desc),
                    onClick = { viewModel.executeRewindOption(messageId, RewindOption.RESTORE_CODE, fileTarget, onFillPrompt) }
                )
            }

            Spacer(modifier = Modifier.height(Spacing.lg))
        }
    }
}

private fun CodeRestoreBlockReason.messageRes(): Int = when (this) {
    CodeRestoreBlockReason.MISSING_CHECKPOINT -> R.string.checkpoint_no_snapshot
    CodeRestoreBlockReason.UNKNOWN_TARGET -> R.string.checkpoint_unknown_target
    CodeRestoreBlockReason.DIFFERENT_TARGET -> R.string.checkpoint_different_target
    CodeRestoreBlockReason.MIXED_TARGETS -> R.string.checkpoint_mixed_targets
    CodeRestoreBlockReason.TARGET_UNAVAILABLE -> R.string.checkpoint_target_unavailable
}

@Composable
private fun OptionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = Spacing.xs, horizontal = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(end = Spacing.sm)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
