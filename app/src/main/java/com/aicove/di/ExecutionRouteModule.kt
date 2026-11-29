package com.aicove.di

import com.aicove.core.lifecycle.ExecutionRouteSettings
import com.aicove.core.lifecycle.PlannedExecutionRoute
import com.aicove.core.lifecycle.RemoteExecutionLifecycle
import com.aicove.feature.agent.domain.container.ActiveRemoteConnectionResolver
import com.aicove.feature.agent.domain.container.ContainerProfile
import com.aicove.feature.agent.domain.container.RemoteSshConnection
import com.aicove.feature.agent.domain.container.RootfsSource
import com.aicove.feature.settings.data.repository.ContainerSettingsRepository
import com.aicove.feature.settings.data.repository.ExecutionMode
import com.aicove.feature.settings.data.repository.ExecutionModeHolder
import com.aicove.feature.settings.data.repository.ExecutionModeRepository
import com.aicove.feature.workspace.data.repository.WorkspaceRepository
import com.aicove.feature.workspace.domain.PathHomeResolver
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ConfiguredExecutionRouteSettings @Inject constructor(
    private val containerSettings: ContainerSettingsRepository,
    private val modeRepository: ExecutionModeRepository,
    private val holder: ExecutionModeHolder,
    private val remoteResolver: ActiveRemoteConnectionResolver,
    private val ssh: RemoteSshConnection,
    private val pathHomeResolver: PathHomeResolver
) : ExecutionRouteSettings {
    override val runtimeProfileId: String? get() = containerSettings.runtimeProfile?.id

    override fun clearReadyProfile() {
        containerSettings.publishRuntimeProfile(null)
        pathHomeResolver.containerHome = null
    }

    private suspend fun requestedProfile(mode: ExecutionMode): ContainerProfile? {
        val id = containerSettings.activeProfileIdFlow.first()
        val profiles = containerSettings.customProfilesFlow.first()
        return (profiles.firstOrNull { it.id == id }
            ?: ContainerProfile.BUILTIN_ALPINE.takeIf { id == ContainerProfile.BUILTIN_ID })
            ?.takeIf { profile ->
                profile.mode == mode && when (profile.rootfsSource) {
                    is RootfsSource.Asset, is RootfsSource.LocalFile -> mode == ExecutionMode.LOCAL_PROOT
                    is RootfsSource.RemoteSsh -> mode == ExecutionMode.REMOTE_SSH
                }
            }
    }

    override suspend fun requestedRemoteConnectionId(): String? {
        val mode = modeRepository.executionModeFlow.first()
        if (mode != ExecutionMode.REMOTE_SSH) return null
        return (requestedProfile(mode)?.rootfsSource as? RootfsSource.RemoteSsh)?.connectionId
    }

    override suspend fun resolve(allowRemote: Boolean): PlannedExecutionRoute {
        val mode = modeRepository.executionModeFlow.first()
        val profile = requestedProfile(mode)
        val config = if (mode == ExecutionMode.REMOTE_SSH && allowRemote && profile != null) {
            remoteResolver.currentConfig(profile)
        } else null

        return object : PlannedExecutionRoute {
            override val profileId = profile?.id
            override val reconnectKey = config?.let {
                listOf(it.profileId, it.connectionId, it.host, it.port.toString(), it.username, it.remoteWorkspacePath)
            }

            private fun backendReady(): Boolean = profile != null && holder.currentMode() == mode && when (mode) {
                ExecutionMode.LOCAL_PROOT -> ssh.config == null && !ssh.isConnected()
                ExecutionMode.REMOTE_SSH -> config != null && ssh.config == config && ssh.isConnected()
            }

            override val matchesRuntime: Boolean
                get() = backendReady() && containerSettings.runtimeProfile == profile

            override suspend fun apply(): Boolean {
                clearReadyProfile()
                holder.setMode(mode)
                ssh.configure(config)
                return backendReady()
            }

            override fun publishReadyProfile() {
                check(backendReady()) { "Execution backend is no longer ready" }
                val ready = checkNotNull(profile)
                pathHomeResolver.containerHome = if (mode == ExecutionMode.LOCAL_PROOT) ready.homePath else null
                containerSettings.publishRuntimeProfile(ready)
            }
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class ExecutionRouteModule {
    @Binds
    abstract fun bindExecutionRouteSettings(settings: ConfiguredExecutionRouteSettings): ExecutionRouteSettings

    @Binds
    abstract fun bindRemoteExecutionLifecycle(owner: WorkspaceRepository): RemoteExecutionLifecycle
}
