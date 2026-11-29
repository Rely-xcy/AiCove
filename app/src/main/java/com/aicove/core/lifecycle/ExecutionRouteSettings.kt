package com.aicove.core.lifecycle

interface ExecutionRouteSettings {
    val runtimeProfileId: String?
    fun clearReadyProfile()
    suspend fun requestedRemoteConnectionId(): String?
    suspend fun resolve(allowRemote: Boolean): PlannedExecutionRoute
}

interface PlannedExecutionRoute {
    val profileId: String?
    val matchesRuntime: Boolean
    val reconnectKey: List<String>?
    suspend fun apply(): Boolean

    /** 后端已准备不代表工作区可执行；由 owner 在核实物理根之后发布。 */
    fun publishReadyProfile()
}

interface RemoteExecutionLifecycle {
    suspend fun reconnectRemote(expectedGeneration: Long): Boolean
    suspend fun pauseRemoteExecution()
}
