package com.aicove.feature.agent.presentation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted

internal fun <T> sessionScopedState(
    currentSessionId: StateFlow<String?>,
    values: Flow<Map<String, T>>,
    scope: CoroutineScope
): StateFlow<T?> = currentSessionId.flatMapLatest { id ->
    if (id == null) flowOf<T?>(null) else values.map { it[id] }
}.stateIn(scope, SharingStarted.Eagerly, null)
