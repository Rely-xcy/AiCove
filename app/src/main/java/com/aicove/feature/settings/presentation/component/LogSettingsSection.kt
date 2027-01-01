package com.aicove.feature.settings.presentation.component

import androidx.compose.runtime.Composable
import com.aicove.core.util.LogLevel
import com.aicove.feature.settings.presentation.LogLevelFilter
import com.aicove.feature.settings.presentation.LogSourceTab
import com.aicove.feature.settings.presentation.LogViewerUiState

@Composable
internal fun LogSection(
    current: LogLevel,
    onOpenLevelSheet: () -> Unit,
    state: LogViewerUiState,
    onSelectSource: (LogSourceTab) -> Unit,
    onSelectFile: (String) -> Unit,
    onDeleteFile: (String) -> Unit,
    onSelectLevelFilter: (LogLevelFilter) -> Unit,
    onSelectTagFilter: (String?) -> Unit,
        onClearSourceFilter: () -> Unit,
    onLoadEarlier: () -> Unit,
    onLoadAiDetail: (Int) -> Unit,
    onRefresh: () -> Unit
) {
    LogViewerSection(
        current = current,
        onOpenLevelSheet = onOpenLevelSheet,
        state = state,
        onSelectSource = onSelectSource,
        onSelectFile = onSelectFile,
        onDeleteFile = onDeleteFile,
        onSelectLevelFilter = onSelectLevelFilter,
        onSelectTagFilter = onSelectTagFilter,
            onClearSourceFilter =     onClearSourceFilter,
        onLoadEarlier = onLoadEarlier,
        onLoadAiDetail = onLoadAiDetail,
        onRefresh = onRefresh
    )
}
