package com.aicove.feature.workspace.presentation

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.feature.settings.data.repository.ExecutionMode
import com.aicove.feature.settings.data.repository.ExecutionModeHolder
import com.aicove.feature.workspace.data.repository.WorkspaceRepository
import com.aicove.feature.workspace.domain.model.Workspace
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class WorkspaceViewModel @Inject constructor(
    private val repository: WorkspaceRepository,
    private val executionModeHolder: ExecutionModeHolder,
    private val executionEnvironment: ExecutionEnvironment
) : ViewModel() {

    val workspaces: StateFlow<List<Workspace>> = repository.workspaces
    val current: StateFlow<Workspace?> = repository.current
    val activeExecutionTarget = executionEnvironment.activeTarget

    suspend fun <T> withExecutionTarget(target: ActiveExecutionTarget, block: suspend () -> T): T =
        executionEnvironment.withTarget(target, block)

    /** 本地执行模式（非远程 SSH）：本地模式下才可添加外部本地目录工作区。 */
    val isLocalMode: StateFlow<Boolean> = executionModeHolder.mode
        .map { it != ExecutionMode.REMOTE_SSH }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    private val changeError = MutableStateFlow<String?>(null)
    val workspaceError = combine(changeError, repository.initError) { change, init -> change ?: init }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 添加外部本地工作区失败提示（目录不可写/无法解析等）。 */
    val addError: StateFlow<String?> = repository.addError
    val externalWarningDismissed: StateFlow<Boolean> = repository.externalWarningDismissed
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 移除外部本地工作区时是否一并删除其聊天记录（用于删除确认文案）。 */
    val deleteExternalWorkspaceSessions: StateFlow<Boolean> = repository.deleteExternalWorkspaceSessionsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun consumeWorkspaceError(message: String) {
        changeError.compareAndSet(message, null)
        if (repository.initError.value == message) repository.consumeInitError()
    }

    fun hasExecutionWork(): Boolean = executionEnvironment.hasWork()

    fun isSelected(name: String): Boolean {
        val workspace = current.value ?: return false
        return workspace.name == name && workspace.path == executionEnvironment.current()?.identity?.workspacePath
    }

    private suspend fun reportFailure(action: suspend () -> Unit) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            changeError.value = e.localizedMessage ?: repository.notReadyMessage()
        }
    }

    /** 消费添加外部工作区失败提示，避免重复弹 Toast。 */
    fun consumeAddError() {
        repository.consumeAddError()
    }

    init {
        viewModelScope.launch { reportFailure { repository.initialize() } }
        // 模式切换后重新加载工作区列表（本地 File.listFiles ↔ 远程 SFTP ls）。
        // drop(1) 跳过首帧（init 已调 initialize），仅响应后续切换。
        viewModelScope.launch {
            executionModeHolder.mode.drop(1).distinctUntilChanged().collect {
                reportFailure { repository.initialize() }
            }
        }
    }

    fun selectWorkspace(name: String) = viewModelScope.launch {
        reportFailure {
            repository.selectWorkspace(name)
            if (!isSelected(name) && repository.initError.value == null) changeError.value = repository.notReadyMessage()
        }
    }

    fun createWorkspace(name: String, onResult: (Workspace?) -> Unit = {}) = viewModelScope.launch {
        reportFailure { onResult(repository.createWorkspace(name)) }
    }

    /** 打开面板前刷新外部工作区可用性（存储卡拔插后列表与当前选中及时更新）。 */
    fun refreshAvailability() = viewModelScope.launch {
        reportFailure { repository.refreshAvailability() }
    }

    fun setExternalWarningDismissed(dismissed: Boolean) = viewModelScope.launch {
        runCatching { repository.setExternalWarningDismissed(dismissed) }
    }

    /** 注册用户所选设备目录为外部本地工作区，不自动切换；切换由调用方走确认流程。 */
    fun addExternalWorkspace(uri: Uri, onResult: (Workspace?) -> Unit = {}) = viewModelScope.launch {
        reportFailure { onResult(repository.addExternalWorkspace(uri)) }
    }

    fun deleteWorkspace(name: String) = viewModelScope.launch {
        reportFailure { repository.deleteWorkspace(name) }
    }
}
