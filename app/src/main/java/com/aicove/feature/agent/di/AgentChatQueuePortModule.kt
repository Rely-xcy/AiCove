package com.aicove.feature.agent.di

import com.aicove.feature.agent.domain.session.ChatQueuePort
import com.aicove.feature.agent.presentation.run.AgentChatQueuePortImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 把运行器的会话队列实现绑定到 agent domain 端口。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AgentChatQueuePortModule {
    @Binds
    abstract fun bindChatQueuePort(impl: AgentChatQueuePortImpl): ChatQueuePort
}
