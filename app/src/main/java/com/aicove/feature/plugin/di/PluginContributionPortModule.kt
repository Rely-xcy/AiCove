package com.aicove.feature.plugin.di

import com.aicove.feature.agent.domain.command.PluginSlashCommandContributions
import com.aicove.feature.agent.domain.mcp.PluginMcpContributions
import com.aicove.feature.agent.domain.skill.SkillContributionSource
import com.aicove.feature.agent.domain.subagent.AgentDefinitionContributionSource
import com.aicove.feature.plugin.domain.PluginAgentSource
import com.aicove.feature.plugin.domain.PluginManager
import com.aicove.feature.plugin.domain.PluginSkillSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * 将 agent 侧依赖的插件贡献端口（技能、子代理定义、斜杠命令与 MCP 的变化通知）绑定到插件域的实现。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class PluginContributionPortModule {

    @Binds
    abstract fun bindSkillContributionSource(impl: PluginSkillSource): SkillContributionSource

    @Binds
    abstract fun bindAgentDefinitionContributionSource(impl: PluginAgentSource): AgentDefinitionContributionSource

    @Binds
    abstract fun bindPluginSlashCommandContributions(impl: PluginManager): PluginSlashCommandContributions

    @Binds
    abstract fun bindPluginMcpContributions(impl: PluginManager): PluginMcpContributions
}
