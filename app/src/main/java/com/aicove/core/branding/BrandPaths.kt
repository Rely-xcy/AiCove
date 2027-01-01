package com.aicove.core.branding

import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * 品牌标识的单一真源。
 *
 * 之前这些标识散落在各处字面量里：容器内路径 `/root/.aicode` 出现在
 * [com.aicove.feature.workspace.domain.WorkspacePathMapper]、
 * [com.aicove.core.watch.FileChangeHub]、[com.aicove.feature.terminal.domain.TerminalSessionManager]
 * 等多个文件，宿主目录名 `.aicode` 出现在 ProjectAicodeRoot 与 McpConfigRepository，
 * assets 目录 `aicode/` 与环境变量前缀 `AICODE_` 又是另外几处。
 *
 * 改包名时要同时改这些位置，漏一处就会出现「容器里找不到配置」这类难查的问题。
 * 收拢到这里后，改品牌只改这一处字面量，其余代码引用常量。
 *
 * 注意：这些是**用户可见且可迁移**的标识，改动时必须配合迁移逻辑
 * （旧数据优先、新冲突先备份、旧入口保留链接），不能直接替换了事。
 */
object BrandPaths {
    /** AiCove 配置目录在容器内的主路径。 */
    const val CONFIG_ROOT = "/root/.aicove"

    /** AiCove 配置目录在宿主/服务器上的目录名。 */
    const val CONFIG_DIR_NAME = ".aicove"

    /** 宿主 filesDir 下的 AiCove 数据目录名。 */
    const val HOST_DIR_NAME = "aicove"

    /** APK 内置资源目录；暂保留稳定路径，避免资源索引和第三方工具断裂。 */
    const val ASSETS_DIR_NAME = "aicode"

    /** 新命令向容器子进程传递的环境变量前缀。 */
    const val ENV_PREFIX = "AICOVE_"

    /**
     * 旧标识，仅供迁移读取使用。
     *
     * 迁移期必须还能认出旧路径——否则用户升级后配置目录「凭空消失」。
     * 迁移完成后这些常量可以保留一个版本，别急着删。
     */
    object Legacy {
        const val CONFIG_ROOT = "/root/.aicode"
        const val CONFIG_DIR_NAME = ".aicode"
        const val HOST_DIR_NAME = "aicode"
        const val ASSETS_DIR_NAME = "aicode"
        const val ENV_PREFIX = "AICODE_"
        const val CONFLICT_DIR_NAME = ".aicove-migration-conflicts"
    }

    const val CONFLICT_DIR_NAME = ".aicove-migration-conflicts"

    private val localRoots = ConfigRootSelection(LocalConfigMigrationFileSystem())

    @Synchronized
    fun prepareHostDirectory(filesDir: File, migrate: Boolean = true): ConfigMigrationResult {
        val base = filesDir.canonicalFile
        val old = File(base, Legacy.HOST_DIR_NAME)
        val new = File(base, HOST_DIR_NAME)
        for ((entry, counterpart) in listOf(old to new, new to old)) {
            if (Files.isSymbolicLink(entry.toPath()) && entry.toPath().toRealPath() != counterpart.toPath()) {
                throw IOException("Configuration root link does not point to its companion directory")
            }
        }
        if (migrate && new.isDirectory && !existsNoFollow(old)) {
            // 旧名已不存在、新目录就位：迁移早已完成且兼容链接已被清掉，直接复用新目录。
            // 再走一次迁移只会把 alias 重新装回去，目录里就永远多出一个名字。
            return ConfigMigrationResult(ConfigMigrationStatus.ALREADY_MIGRATED, new.canonicalPath)
        }
        val result = if (migrate) localRoots.select(old.path, new.path) else localRoots.existing(old.path, new.path)
        if (migrate && result.completed) removeLegacyAlias(old, new)
        return result
    }

    fun hostDirectory(filesDir: File): File = File(prepareHostDirectory(filesDir).physicalRoot)

    private val containerConfigPaths = listOf(CONFIG_ROOT, Legacy.CONFIG_ROOT)

    fun containerBindings(hostDirectory: File): List<String> =
        containerConfigPaths.map { "${hostDirectory.absolutePath}:$it" }

    fun containerConfigRelativePath(path: String): String? {
        val root = containerConfigPaths.firstOrNull { path == it || path.startsWith("$it/") } ?: return null
        return path.removePrefix(root).removePrefix("/")
    }

    fun prepareProjectDirectory(workspacePath: String): ConfigMigrationResult {
        val legacy = File(workspacePath, Legacy.CONFIG_DIR_NAME)
        val current = File(workspacePath, CONFIG_DIR_NAME)
        if (current.isDirectory && !existsNoFollow(legacy)) {
            // 同 [prepareHostDirectory]：旧名已清掉就别再让迁移把链接装回来。
            return ConfigMigrationResult(ConfigMigrationStatus.ALREADY_MIGRATED, current.canonicalPath)
        }
        val result = localRoots.select(legacy.absolutePath, current.absolutePath)
        if (result.completed) removeLegacyAlias(legacy, current)
        return result
    }

    /** 判断路径本身是否存在（不跟随符号链接：悬空链接也算存在，交给迁移去校验）。 */
    private fun existsNoFollow(file: File): Boolean =
        Files.exists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    /**
     * 迁移完成后清掉旧品牌名指向新目录的兼容软链接。
     *
     * 迁移已把旧目录内容合进新目录（冲突以新目录为准，旧内容另留 `.aicove-legacy-*` 归档），
     * 这一层 alias 只是给旧代码路径兜底；本版本所有读取都走 [hostDirectory] / [projectDirectory]
     * 的物理根，留着它只会让数据目录多出一个名字、工作区里多一个符号链接。
     *
     * 只删「符号链接且指向新目录」的那一个：真实目录（不支持 symlink 的平台产出的兼容副本）
     * 一律不动，避免误删用户数据。
     */
    private fun removeLegacyAlias(legacy: File, current: File) {
        val legacyPath = legacy.toPath()
        if (!Files.isSymbolicLink(legacyPath)) return
        val resolved = runCatching { legacyPath.toRealPath() }.getOrNull() ?: return
        val target = runCatching { current.toPath().toRealPath() }.getOrNull() ?: return
        if (resolved != target) return
        runCatching { Files.deleteIfExists(legacyPath) }
    }

    fun projectDirectory(workspacePath: String): File = File(prepareProjectDirectory(workspacePath).physicalRoot)
}
