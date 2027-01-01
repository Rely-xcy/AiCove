package com.aicove.feature.settings.presentation.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.aicove.core.theme.Radius
import com.aicove.core.theme.Spacing

/**
 * 自定义请求头弹窗里的模板快捷入口：一行一个客户端，点一下把它的头追加进列表，
 * 已存在的同名头不重复添加。放在「添加请求头」上方，让用户不用逐个手敲。
 *
 * 列表滚动时淡化到 40%（与聊天页悬浮层一致），停止滚动后恢复。
 */
@Composable
internal fun HeaderTemplateRow(
    headers: SnapshotStateList<Pair<String, String>>,
    isScrolling: Boolean,
    modifier: Modifier = Modifier,
    templates: List<HeaderTemplate> = HeaderTemplates.ALL
) {
    val contentAlpha by animateFloatAsState(
        targetValue = if (isScrolling) 0.4f else 1f,
        animationSpec = tween(200),
        label = "header-template-alpha"
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = contentAlpha },
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        templates.forEach { template ->
            Surface(
                onClick = {
                    template.headers.forEach { (name, value) ->
                        if (headers.none { it.first.equals(name, ignoreCase = true) }) {
                            headers.add(name to value)
                        }
                    }
                },
                shape = RoundedCornerShape(Radius.md),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = template.label,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontWeight = FontWeight.Medium,
                        fontSize = 12.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.sm)
                )
            }
        }
    }
}
