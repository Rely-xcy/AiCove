package com.aicove.feature.settings.di

import com.aicove.core.net.GitHubMirrorLookup
import com.aicove.feature.agent.domain.preferences.AgentNotificationPreferences
import com.aicove.feature.agent.domain.preferences.AgentRuntimeSettings
import com.aicove.feature.agent.domain.preferences.AppLanguageSettings
import com.aicove.feature.agent.domain.preferences.SessionModeMemory
import com.aicove.feature.agent.domain.preferences.ToolSafetyPreferences
import com.aicove.feature.settings.data.repository.GeneralSettingsRepository
import com.aicove.feature.settings.data.repository.GitHubMirrorSettingsRepository
import com.aicove.feature.settings.data.repository.ToolSafetySettingsRepository
import com.aicove.feature.terminal.domain.KeepalivePreferences
import com.aicove.feature.workspace.domain.WorkspaceRemovalSettings
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 把「偏好设置」仓储绑定到 core / agent / terminal / workspace 侧定义的只读端口。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SettingsPortsModule {

    @Binds
    abstract fun bindGitHubMirrorLookup(impl: GitHubMirrorSettingsRepository): GitHubMirrorLookup

    @Binds
    abstract fun bindAgentRuntimeSettings(impl: GeneralSettingsRepository): AgentRuntimeSettings

    @Binds
    abstract fun bindSessionModeMemory(impl: GeneralSettingsRepository): SessionModeMemory

    @Binds
    abstract fun bindWorkspaceRemovalSettings(impl: GeneralSettingsRepository): WorkspaceRemovalSettings

    @Binds
    abstract fun bindToolSafetyPreferences(impl: ToolSafetySettingsRepository): ToolSafetyPreferences

    @Binds
    abstract fun bindAgentNotificationPreferences(
        impl: PreferenceAgentNotificationPreferences
    ): AgentNotificationPreferences

    @Binds
    abstract fun bindKeepalivePreferences(impl: PreferenceKeepalivePreferences): KeepalivePreferences

    @Binds
    abstract fun bindAppLanguageSettings(impl: PreferenceAppLanguageSettings): AppLanguageSettings
}
