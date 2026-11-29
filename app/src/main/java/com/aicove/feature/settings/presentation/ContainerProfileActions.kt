package com.aicove.feature.settings.presentation

import android.content.Context
import android.net.Uri
import com.aicove.core.datastore.ListOrderStore
import com.aicove.core.util.FileLogger
import com.aicove.feature.agent.domain.container.ContainerInitState
import com.aicove.feature.agent.domain.container.ContainerProfile
import com.aicove.feature.agent.domain.container.LinuxContainerEngine
import com.aicove.feature.agent.domain.container.RootfsSource
import com.aicove.feature.settings.data.repository.ContainerSettingsRepository
import com.aicove.feature.settings.data.repository.ExecutionMode
import com.aicove.feature.settings.data.repository.ExecutionModeRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files

internal class ContainerProfileActions(
    private val settings: ContainerSettingsRepository,
    private val modes: ExecutionModeRepository,
    private val reconfigure: suspend (affectsActive: suspend () -> Boolean, change: suspend () -> Unit) -> Unit,
    private val engine: LinuxContainerEngine,
    private val order: ListOrderStore,
    private val context: Context
) {
    private val reset = MutableStateFlow<ContainerResetUiState?>(null)
    val containerReset = reset.asStateFlow()
    private val reinstall = MutableStateFlow<ContainerInitState?>(null)
    val containerReinstall = reinstall.asStateFlow()

    private suspend fun find(id: String) = settings.customProfilesFlow.first().firstOrNull { it.id == id }

    private suspend fun affectsRuntime(id: String): Boolean = settings.activeProfileIdFlow.first() == id ||
        (modes.executionModeFlow.first() == ExecutionMode.REMOTE_SSH && settings.defaultContainerIdFlow.first() == id)

    suspend fun select(id: String) {
        var selected: ContainerProfile? = null
        reconfigure({
            selected = find(id)?.takeUnless { it == settings.runtimeProfile }
            selected != null
        }) {
            selected?.let { persistSelection(it) }
        }
    }

    private suspend fun persistSelection(profile: ContainerProfile) {
        settings.setActiveProfile(profile.id)
        modes.setExecutionMode(profile.mode)
    }

    suspend fun selectDefault(id: String) {
        var changed = false
        reconfigure({
            changed = find(id)?.mode == ExecutionMode.LOCAL_PROOT && settings.defaultContainerIdFlow.first() != id
            changed && modes.executionModeFlow.first() == ExecutionMode.REMOTE_SSH
        }) { if (changed) settings.setDefaultContainerId(id) }
    }

    suspend fun importLocalImage(name: String, fileUri: String) = save(ContainerProfile(
        id = "custom-${System.currentTimeMillis()}", name = name, rootfsSource = RootfsSource.LocalFile(fileUri),
        shellPath = null, extraArgs = ContainerProfile.DEFAULT_PROOT_ARGS, isBuiltin = false
    ))

    suspend fun restoreBuiltin() {
        var selectBuiltin = false
        reconfigure({
            selectBuiltin = settings.activeProfileIdFlow.first().isBlank()
            selectBuiltin || affectsRuntime(ContainerProfile.BUILTIN_ID)
        }) {
            check(settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE)) { "Could not update container profiles" }
            if (selectBuiltin) persistSelection(ContainerProfile.BUILTIN_ALPINE)
        }
    }

    suspend fun save(profile: ContainerProfile, setDefault: Boolean? = null) {
        var nextDefault: String? = null
        var previous: ContainerProfile? = null
        var writeProfile = false
        var repairSelection = false
        reconfigure({
            val old = find(profile.id)
            previous = old
            val effective = if (profile.createdAt == 0L && old != null) profile.copy(createdAt = old.createdAt) else profile
            writeProfile = effective != old
            repairSelection = settings.activeProfileIdFlow.first() == profile.id && settings.runtimeProfile != old
            val current = settings.defaultContainerIdFlow.first()
            nextDefault = when {
                setDefault == true && profile.mode == ExecutionMode.LOCAL_PROOT && current != profile.id -> profile.id
                current == profile.id && (setDefault == false || profile.mode != ExecutionMode.LOCAL_PROOT) -> ContainerProfile.BUILTIN_ID
                else -> null
            }?.takeUnless { it == current }
            repairSelection || (writeProfile && affectsRuntime(profile.id)) ||
                (nextDefault != null && modes.executionModeFlow.first() == ExecutionMode.REMOTE_SSH)
        }) {
            if (!writeProfile) {
                if (repairSelection) modes.setExecutionMode(profile.mode)
                nextDefault?.let { settings.setDefaultContainerId(it) }
                return@reconfigure
            }
            val old = previous
            val source = profile.rootfsSource as? RootfsSource.LocalFile
            var copy: File? = null
            try {
                val saved = if (source != null && !source.uri.startsWith("file://")) {
                    val uri = Uri.parse(source.uri)
                    require(uri.scheme == "content") { "Unsupported container image URI" }
                    val file = copyImage(uri)
                    copy = file
                    profile.copy(rootfsSource = RootfsSource.LocalFile(Uri.fromFile(file).toString()))
                } else profile
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    check(settings.upsertCustomProfile(saved)) { "Could not update container profiles" }
                    copy = null
                    if (settings.activeProfileIdFlow.first() == saved.id) modes.setExecutionMode(saved.mode)
                    nextDefault?.let { settings.setDefaultContainerId(it) }
                    if (old?.rootfsSource is RootfsSource.LocalFile && old.rootfsSource != saved.rootfsSource) clean(old)
                }
            } finally {
                copy?.delete()
            }
        }
    }

    private val imageDirectory: File get() = File(context.filesDir, "rootfs_images")

    private suspend fun copyImage(uri: Uri): File {
        val directory = imageDirectory
        check(!Files.isSymbolicLink(directory.toPath()) && (directory.isDirectory || directory.mkdirs()))
        val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open container image")
        var copy: File? = null
        try {
            stream.buffered().use { input ->
                // SAF 的 URI 不一定包含原文件名；后续安装器按副本扩展名选解压器。
                input.mark(6)
                val xz = listOf(0xfd, 0x37, 0x7a, 0x58, 0x5a, 0x00).all { input.read() == it }
                input.reset()
                val file = File.createTempFile("import_", if (xz) ".xz" else ".gz", directory)
                copy = file
                file.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                    }
                }
            }
            return checkNotNull(copy)
        } catch (e: Throwable) {
            copy?.delete()
            throw e
        }
    }

    suspend fun delete(id: String) {
        reconfigure({ affectsRuntime(id) }) {
            val wasSelected = settings.activeProfileIdFlow.first() == id
            val deleted = settings.deleteCustomProfile(id) ?: return@reconfigure
            if (wasSelected) {
                val natural = deleted.remaining.sortedByDescending { it.createdAt }
                val next = order.sort(natural, ListOrderStore.KEY_CONTAINERS) { it.id }.firstOrNull()
                if (next == null) settings.setActiveProfile("") else persistSelection(next)
            }
            if (settings.defaultContainerIdFlow.first() == id) settings.setDefaultContainerId(ContainerProfile.BUILTIN_ID)
            clean(deleted.profile)
            val source = deleted.profile.rootfsSource as? RootfsSource.LocalFile ?: return@reconfigure
            val downloads = deleted.downloaded ?: return@reconfigure
            val references = deleted.remaining.mapNotNull { (it.rootfsSource as? RootfsSource.LocalFile)?.uri }
            deleteUnusedImportCopy(imageDirectory, source.uri, references + downloads.map { it.fileUri })
        }
    }

    private suspend fun clean(profile: ContainerProfile) = engine.withRootfsMaintenance { installer ->
        if (profile.isBuiltin || profile.rootfsSource is RootfsSource.RemoteSsh) installer.deleteCustomRootfs(profile)
        else withResetProgress(profile) { installer.deleteCustomRootfs(profile, it) }
    }

    suspend fun reset(id: String) {
        reconfigure({ affectsRuntime(id) }) {
            val profile = find(id)?.takeIf { it.mode == ExecutionMode.LOCAL_PROOT } ?: return@reconfigure
            engine.withRootfsMaintenance { installer ->
                if (profile.isBuiltin) check(settings.upsertCustomProfile(ContainerProfile.BUILTIN_ALPINE)) { "Could not update container profiles" }
                withResetProgress(profile) { installer.resetRootfs(profile, it) }
            }
        }
    }

    private suspend fun withResetProgress(profile: ContainerProfile, block: suspend ((Int) -> Unit) -> Unit) {
        reset.value = ContainerResetUiState(profile.name, 0)
        try {
            block { deleted -> reset.value = ContainerResetUiState(profile.name, deleted) }
        } finally {
            reset.value = null
        }
    }

    suspend fun reinstall(id: String) {
        if (!reinstall.compareAndSet(null, ContainerInitState.CleaningOldRootfs(0))) return
        try {
            reconfigure({ affectsRuntime(id) }) {
                val profile = find(id) ?: return@reconfigure
                if (profile.isBuiltin || profile.rootfsSource !is RootfsSource.LocalFile) return@reconfigure
                engine.withRootfsMaintenance { installer ->
                    installer.resetRootfs(profile) { reinstall.value = ContainerInitState.CleaningOldRootfs(it) }
                    installer.installRootfsIfNeed(profile) { reinstall.value = it }
                }
            }
            reinstall.value = null
        } catch (e: CancellationException) {
            reinstall.value = null
            throw e
        } catch (e: Exception) {
            FileLogger.w("ContainerProfileActions", "重新安装镜像失败：$id", e)
            reinstall.value = ContainerInitState.Failed(e.message.orEmpty())
        }
    }

    fun dismissReinstall() {
        val state = reinstall.value
        if (state is ContainerInitState.Failed) reinstall.compareAndSet(state, null)
    }
}

internal fun deleteUnusedImportCopy(directory: File, uri: String, references: List<String>) {
    try {
        val file = File(URI(uri))
        if (file.parentFile != directory || !file.name.startsWith("import_") || !file.isFile ||
            Files.isSymbolicLink(directory.toPath()) || Files.isSymbolicLink(file.toPath())) return
        val copy = file.canonicalFile
        if (copy.parentFile != directory.canonicalFile || references.any { File(URI(it)).canonicalFile == copy }) return
        if (!file.delete()) FileLogger.w("ContainerProfileActions", "未能清理私有导入副本")
    } catch (_: Exception) {
        // 无法证明引用指向其它文件时保留副本。
    }
}
