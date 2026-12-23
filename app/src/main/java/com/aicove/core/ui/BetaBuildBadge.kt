package com.aicove.core.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.aicove.R
import com.aicove.core.ui.AppStatusPill

@Composable
fun BetaBuildBadge(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val isBeta = remember(context) { context.applicationContext.packageName.endsWith(".beta") }
    if (!isBeta) return

    AppStatusPill(
        text = stringResource(R.string.common_beta),
        modifier = modifier,
        textColor = MaterialTheme.colorScheme.onSurface,
        backgroundColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
    )
}
