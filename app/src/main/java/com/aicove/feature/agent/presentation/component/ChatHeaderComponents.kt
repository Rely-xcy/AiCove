package com.aicove.feature.agent.presentation.component

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.aicove.core.theme.semanticColors
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aicove.R
import com.aicove.core.theme.Radius
import com.aicove.core.theme.Spacing
import com.aicove.core.theme.ThemeIcon
import com.aicove.core.theme.ThemeIconRole
import com.aicove.core.ui.BetaBuildBadge
import com.aicove.feature.agent.domain.model.AgentMode
import com.aicove.feature.onboarding.domain.OnboardingStep
import com.aicove.feature.onboarding.presentation.onboardingTarget
import com.aicove.feature.plugin.domain.PluginUiEntry
import com.aicove.feature.plugin.domain.PluginUiEntryKind
import com.aicove.feature.plugin.presentation.pluginPageIcon
import com.aicove.feature.settings.presentation.component.ModelLogoIcon
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Folder
import compose.icons.feathericons.GitBranch
import compose.icons.feathericons.Lock
import compose.icons.feathericons.Menu
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.MoreVertical
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Terminal

@Composable
internal fun ChatHeader(
    sessionTitle: String,
    modelName: String?,
    inputTokens: Int,
    outputTokens: Int,
    onOpenDrawer: () -> Unit,
    onNewChat: () -> Unit,
    onNavigateToTerminal: () -> Unit,
    onNavigateToGit: () -> Unit,
    onEnterTouchLock: () -> Unit = {},
    onSwitchWorkspace: () -> Unit = {},
    currentMode: AgentMode,
    onToggleMode: (AgentMode) -> Unit,
    connectionState: com.aicove.feature.agent.domain.container.ConnectionState? = null,
    onReconnect: (() -> Unit)? = null,
    showMenuButton: Boolean = true,
    terminalActive: Boolean = false,
    gitActive: Boolean = false,
    pluginEntries: List<PluginUiEntry> = emptyList(),
    pluginLanguageTag: String = "zh-CN",
    onPluginEntry: (PluginUiEntry) -> Unit = {}
) {
    Surface(
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 大屏常驻侧栏时这个按钮不再隐藏，而是切换侧栏展开 / 收起——平板用户也需要一屏纯对话。
                if (showMenuButton) {
                    IconButton(
                        onClick = onOpenDrawer,
                        modifier = Modifier.onboardingTarget(OnboardingStep.OPEN_SIDEBAR)
                    ) {
                        ThemeIcon(
                            key = "chat.menu",
                            imageVector = FeatherIcons.Menu,
                            contentDescription = stringResource(R.string.chat_open_sidebar),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(Spacing.sm))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = sessionTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        BetaBuildBadge(modifier = Modifier.padding(start = Spacing.sm))
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        if (!modelName.isNullOrBlank()) {
                            ModelLogoIcon(modelName = modelName, size = 14.dp)
                        }
                        Text(
                            text = modelName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.chat_no_model_selected),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(onClick = onNewChat) {
                    ThemeIcon(
                        key = "chat.new",
                        imageVector = FeatherIcons.Plus,
                        contentDescription = stringResource(R.string.chat_new_session),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                WorkbenchMenuButton(
                    terminalActive = terminalActive,
                    gitActive = gitActive,
                    onNavigateToTerminal = onNavigateToTerminal,
                    onNavigateToGit = onNavigateToGit,
                    onEnterTouchLock = onEnterTouchLock,
                    onSwitchWorkspace = onSwitchWorkspace,
                    pluginEntries = pluginEntries,
                    pluginLanguageTag = pluginLanguageTag,
                    onPluginEntry = onPluginEntry
                )
            }
            // 远程模式：左边 SSH 连接状态，右边 token 累计统计
            if (connectionState != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.md, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    ConnectionIndicator(state = connectionState, onReconnect = onReconnect)
                    TokenStats(
                        inputTokens = inputTokens,
                        outputTokens = outputTokens
                    )
                }
            }
        }
    }
}

/**
 * 顶栏工作台菜单：AiCove 的右上角浮层样式。切换工作区 / 终端 / Git / 防误触与插件槽位共用同一个入口，
 * 展开时从右上角缩放淡入，按压有回弹，菜单项高亮当前右栏。
 */
@Composable
private fun WorkbenchMenuButton(
    terminalActive: Boolean,
    gitActive: Boolean,
    onNavigateToTerminal: () -> Unit,
    onNavigateToGit: () -> Unit,
    onEnterTouchLock: () -> Unit,
    onSwitchWorkspace: () -> Unit,
    pluginEntries: List<PluginUiEntry>,
    pluginLanguageTag: String,
    onPluginEntry: (PluginUiEntry) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val shelfVisibility = remember { MutableTransitionState(false) }
    shelfVisibility.targetState = expanded
    val shelfTransition = updateTransition(shelfVisibility, label = "workbench")
    val shelfProgress = shelfTransition.animateFloat(
        transitionSpec = {
            if (targetState) keyframes {
                durationMillis = 260
                1.2f at 213
                1f at 260
            } else tween(180, easing = FastOutLinearInEasing)
        },
        label = "workbench-progress"
    ) { if (it) 1f else 0f }
    val density = LocalDensity.current
    Box {
        val moreBtnInteraction = remember { MutableInteractionSource() }
        val moreBtnPressed by moreBtnInteraction.collectIsPressedAsState()
        val moreBtnScale by animateFloatAsState(
            targetValue = if (moreBtnPressed) 0.92f else 1f,
            animationSpec = if (moreBtnPressed) {
                tween(durationMillis = 70, easing = FastOutLinearInEasing)
            } else {
                spring(dampingRatio = 0.76f, stiffness = 520f)
            },
            label = "more-btn-scale"
        )
        IconButton(
            onClick = { expanded = !expanded },
            modifier = Modifier
                .size(36.dp)
                .graphicsLayer { scaleX = moreBtnScale; scaleY = moreBtnScale },
            interactionSource = moreBtnInteraction
        ) {
            ThemeIcon(
                key = "chat.overflow",
                imageVector = FeatherIcons.MoreHorizontal,
                contentDescription = stringResource(R.string.common_more),
                tint = if (terminalActive || gitActive) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(20.dp),
                role = if (terminalActive || gitActive) {
                    ThemeIconRole.SELECTED
                } else {
                    ThemeIconRole.NORMAL
                }
            )
        }
        if (shelfVisibility.currentState || shelfVisibility.targetState) {
            Popup(
                alignment = Alignment.TopEnd,
                offset = IntOffset(
                    with(density) { (-8).dp.roundToPx() },
                    with(density) { 42.dp.roundToPx() }
                ),
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true)
            ) {
                Box(
                    modifier = Modifier
                        .graphicsLayer {
                            val progress = shelfProgress.value
                            alpha = (progress * 1.3f).coerceIn(0f, 1f)
                            scaleX = 0.96f + 0.04f * progress
                            scaleY = scaleX
                            transformOrigin = TransformOrigin(1f, 0f)
                        }
                        .drawWithContent {
                            clipRect(bottom = size.height * shelfProgress.value.coerceIn(0f, 1f)) {
                                this@drawWithContent.drawContent()
                            }
                        }
                ) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.semanticColors.cardSurface,
                        border = BorderStroke(1.dp, MaterialTheme.semanticColors.subtleBorder),
                        shadowElevation = 0.dp,
                        tonalElevation = 0.dp
                    ) {
                        Column(modifier = Modifier.width(168.dp).padding(vertical = 4.dp)) {
                            WorkbenchMenuItem(
                                iconKey = "chat.touchLock",
                                icon = FeatherIcons.Lock,
                                label = stringResource(R.string.chat_touch_lock),
                                enabled = expanded
                            ) {
                                expanded = false
                                onEnterTouchLock()
                            }
                            pluginEntries.forEach { entry ->
                                WorkbenchMenuItem(
                                    icon = pluginPageIcon(entry.icon),
                                    label = entry.title.resolve(pluginLanguageTag),
                                    enabled = expanded
                                ) {
                                    expanded = false
                                    onPluginEntry(entry)
                                }
                            }
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 40.dp, end = 12.dp),
                                thickness = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                            WorkbenchMenuItem(
                                icon = FeatherIcons.Folder,
                                label = stringResource(R.string.workspace_switch),
                                enabled = expanded
                            ) {
                                expanded = false
                                onSwitchWorkspace()
                            }
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 40.dp, end = 12.dp),
                                thickness = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                            WorkbenchMenuItem(
                                iconKey = "navigation.terminal",
                                icon = FeatherIcons.Terminal,
                                label = stringResource(R.string.chat_open_terminal),
                                active = terminalActive,
                                enabled = expanded
                            ) {
                                expanded = false
                                onNavigateToTerminal()
                            }
                            WorkbenchMenuItem(
                                iconKey = "navigation.git",
                                icon = FeatherIcons.GitBranch,
                                label = stringResource(R.string.chat_open_git),
                                active = gitActive,
                                enabled = expanded
                            ) {
                                expanded = false
                                onNavigateToGit()
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 菜单项：图标 + 文本，按压有回弹与底色，开启中时右侧打勾。 */
@Composable
private fun WorkbenchMenuItem(
    iconKey: String = "",
    icon: ImageVector,
    label: String,
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.97f else 1f,
        animationSpec = if (isPressed) {
            tween(durationMillis = 70, easing = FastOutLinearInEasing)
        } else {
            spring(dampingRatio = 0.8f, stiffness = 520f)
        },
        label = "menu-item-scale"
    )
    val pressedBackground by animateColorAsState(
        targetValue = if (isPressed) {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 100, easing = LinearOutSlowInEasing),
        label = "menu-item-background"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.sm))
            .background(pressedBackground)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick
            )
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ThemeIcon(
            key = iconKey,
            imageVector = icon,
            contentDescription = null,
            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (active) {
            Icon(
                FeatherIcons.Check,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun ConnectionIndicator(
    state: com.aicove.feature.agent.domain.container.ConnectionState,
    onReconnect: (() -> Unit)?
) {
    val (dotColor, text) = when (state) {
        com.aicove.feature.agent.domain.container.ConnectionState.CONNECTED ->
            MaterialTheme.colorScheme.primary to stringResource(R.string.chat_ssh_connected)
        com.aicove.feature.agent.domain.container.ConnectionState.CONNECTING ->
            MaterialTheme.colorScheme.tertiary to stringResource(R.string.chat_ssh_connecting)
        com.aicove.feature.agent.domain.container.ConnectionState.FAILED ->
            MaterialTheme.colorScheme.error to stringResource(R.string.chat_ssh_failed)
        com.aicove.feature.agent.domain.container.ConnectionState.DISCONNECTED ->
            MaterialTheme.colorScheme.outline to stringResource(R.string.chat_ssh_disconnected)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (state == com.aicove.feature.agent.domain.container.ConnectionState.FAILED && onReconnect != null) {
            TextButton(
                onClick = onReconnect,
                modifier = Modifier.height(24.dp),
                contentPadding = PaddingValues(horizontal = Spacing.xs)
            ) {
                Text(
                    text = stringResource(R.string.chat_ssh_reconnect),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun TokenStats(inputTokens: Int, outputTokens: Int) {
    val inStr = formatTokenCount(inputTokens.toLong())
    val outStr = formatTokenCount(outputTokens.toLong())
    Text(
        text = "↑$inStr ↓$outStr",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
internal fun RemoteConnectingPlaceholder(
    state: com.aicove.feature.agent.domain.container.ConnectionState
) {
    val text = when (state) {
        com.aicove.feature.agent.domain.container.ConnectionState.CONNECTING -> stringResource(R.string.chat_connecting_remote)
        com.aicove.feature.agent.domain.container.ConnectionState.FAILED -> stringResource(R.string.chat_remote_connect_failed)
        com.aicove.feature.agent.domain.container.ConnectionState.DISCONNECTED -> stringResource(R.string.chat_no_remote_connection)
        com.aicove.feature.agent.domain.container.ConnectionState.CONNECTED -> ""
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            if (state == com.aicove.feature.agent.domain.container.ConnectionState.CONNECTING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun WelcomeState(
    bottomReserve: Dp,
    pluginEntries: List<PluginUiEntry> = emptyList(),
    languageTag: String = "zh-CN",
    onPluginEntry: (PluginUiEntry) -> Unit = {},
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(
        modifier = modifier.padding(Spacing.xl),
        contentAlignment = Alignment.Center
    ) {
        val targetOffset = minOf(-(maxHeight * 0.13f), -(bottomReserve / 2))
        val animatedOffset by animateDpAsState(
            targetValue = targetOffset,
            animationSpec = if (Build.VERSION.SDK_INT >= 30) snap() else tween(durationMillis = 220),
            label = "welcome-offset"
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            modifier = Modifier.offset(y = animatedOffset)
        ) {
            Text(
                text = stringResource(R.string.chat_placeholder),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(Spacing.sm))
            Text(
                text = stringResource(R.string.chat_input_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (pluginEntries.isNotEmpty()) {
                Spacer(Modifier.height(Spacing.lg))
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    pluginEntries.take(3).forEach { entry ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            shape = RoundedCornerShape(Radius.sm),
                            modifier = Modifier.widthIn(max = 360.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .clickable { onPluginEntry(entry) }
                                    .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                            ) {
                                Icon(
                                    pluginPageIcon(entry.icon),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = entry.title.resolve(languageTag),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (entry.kind == PluginUiEntryKind.ACTION) {
                                    Text(
                                        text = stringResource(R.string.plugins_entry_action),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}