package com.aicove.core.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aicove.core.theme.Radius
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collectLatest
import java.util.concurrent.atomic.AtomicLong

/** 一次应用内提示的内容。id 用来让重复文案也能触发重新计时。 */
internal data class AppToastEvent(
    val id: Long,
    val text: String,
    val long: Boolean
)

/**
 * 应用内提示（替代系统 Toast）。
 *
 * 系统 Toast 的底色、圆角与字体不受 App 主题控制，暗色/换肤下与界面割裂；
 * 这里走 Compose 自绘的 [AppToastHost]（在 MainActivity 根部常驻一层）。
 * API 与 `Toast.makeText(context, text, duration).show()` 保持一致，
 * 调用点只把 `Toast` 换成 `AppToast` 即可。
 *
 * 没有活跃宿主（纯后台/服务里）时静默丢弃——那些场景本来也不该弹应用内提示。
 */
object AppToast {
    const val LENGTH_SHORT = Toast.LENGTH_SHORT
    const val LENGTH_LONG = Toast.LENGTH_LONG

    private val _events = MutableSharedFlow<AppToastEvent>(extraBufferCapacity = 16)
    internal val events: SharedFlow<AppToastEvent> = _events
    private val sequence = AtomicLong(0)

    fun show(context: Context, text: CharSequence?, duration: Int = LENGTH_SHORT) {
        emit(text?.toString().orEmpty(), duration)
    }

    fun show(context: Context, resId: Int, duration: Int = LENGTH_SHORT) {
        emit(context.getString(resId), duration)
    }

    private fun emit(text: String, duration: Int) {
        if (text.isBlank()) return
        _events.tryEmit(
            AppToastEvent(
                id = sequence.incrementAndGet(),
                text = text,
                long = duration == LENGTH_LONG
            )
        )
    }
}

/**
 * 应用内提示宿主：贴底居中显示一个胶囊提示条，短消息 2s、长消息 3.5s 自动消失。
 * 盖在所有内容之上，但不拦截触摸（没有挂任何点击/手势处理）。
 */
@Composable
fun AppToastHost(modifier: Modifier = Modifier) {
    var text by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var long by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        AppToast.events.collectLatest { event ->
            text = event.text
            long = event.long
            visible = true
            delay(if (event.long) 3_500L else 2_000L)
            visible = false
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = smoothFadeEnter(),
            exit = smoothFadeExit()
        ) {
            Surface(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 96.dp).widthIn(max = 360.dp),
                shape = RoundedCornerShape(Radius.pill),
                color = MaterialTheme.colorScheme.inverseSurface,
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                shadowElevation = 6.dp,
                tonalElevation = 0.dp
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = if (long) 3 else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }
        }
    }
}
