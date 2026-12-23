package com.aicove.core.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import com.aicove.core.theme.Radius

/**
 * 菜单项统一的按压反馈：按下缩放 0.97 + surfaceVariant 浅底，不铺 ripple。
 *
 * 返回的 Modifier 自带圆角裁切、底色与点击手势，调用方只需在前后接上自己的布局修饰。
 */
@Composable
fun Modifier.pressFeedbackClickable(
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.97f else 1f,
        animationSpec = if (isPressed) {
            tween(durationMillis = 70, easing = FastOutLinearInEasing)
        } else {
            spring(dampingRatio = 0.8f, stiffness = 520f)
        },
        label = "press-feedback-scale"
    )
    val pressedBackground by animateColorAsState(
        targetValue = if (isPressed) {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 100, easing = LinearOutSlowInEasing),
        label = "press-feedback-background"
    )
    return this
        .clip(RoundedCornerShape(Radius.sm))
        .background(pressedBackground)
        .clickable(
            interactionSource = interaction,
            indication = null,
            enabled = enabled,
            onClick = onClick
        )
        .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
}
