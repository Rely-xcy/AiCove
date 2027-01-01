package com.aicove.feature.settings.di

import com.aicove.feature.agent.domain.provider.ModelMetadataSource
import com.aicove.feature.settings.data.remote.ModelMetadataService
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** 把 settings 侧的模型元数据目录服务按 agent 端口暴露；消费方只依赖接口。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ModelMetadataSourceModule {

    @Binds
    @Singleton
    abstract fun bindModelMetadataSource(impl: ModelMetadataService): ModelMetadataSource
}
