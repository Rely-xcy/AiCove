package com.aicove.core.branding

import com.aicove.core.util.FileLogger
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 宿主侧数据目录的分类与归档。
 *
 * 只整理**宿主私有**的内容：容器可见的那一批（`prompts/ agents/ scripts/ bin/ lib/ docs/`、
 * `provision.sh`、`git-credential-aicode`、`git-credentials`、`mcp.json`、`agents.json`、
 * `skills.json`、`update-info.json`、`plugins/`、`plugin-dev/`）被 provision.sh、git helper、
 * 插件与提示词写死了路径，一律留在原地。
 *
 * 分类：
 * - [CONFIG_DIR]：只给 App 读写、容器里没人依赖的文件（当前是全局权限规则）；
 * - [LOGS_DIR]：容器初始化脚本的诊断日志；
 * - [ARCHIVE_DIR]：迁移留下的旧目录归档。
 *
 * 迁移一律「目标存在就不动」，绝不覆盖用户数据；失败只记日志，不影响启动。
 */
object HostDataLayout {
    const val CONFIG_DIR = "config"
    const val LOGS_DIR = "logs"
    const val ARCHIVE_DIR = "archive"

    private const val TAG = "HostDataLayout"

    /** 整理只做一次：标记写在宿主数据根下，之后每次启动直接跳过。 */
    private const val LAYOUT_MARKER = ".layout-v1"

    /** 扁平时期的位置 → 新分类目录。只列宿主私有项。 */
    private val legacyPlacements = listOf(
        "permissions.json" to CONFIG_DIR,
        "provision.log" to LOGS_DIR
    )

    /** 配置文件的落点（目录不存在则创建）。 */
    fun configFile(hostDirectory: File, name: String): File =
        File(File(hostDirectory, CONFIG_DIR).apply { mkdirs() }, name)

    /** 日志目录（不存在则创建）。 */
    fun logsDirectory(hostDirectory: File): File =
        File(hostDirectory, LOGS_DIR).apply { mkdirs() }

    /**
     * 把扁平时期的宿主私有文件挪进分类目录，并在归档目录里收拢迁移残留。
     *
     * 这是一次性迁移：第一次跑完写 `.layout-v1` 标记，之后每次启动直接跳过，
     * 不再每次开机都去列目录、判文件。没必要为一次布局调整长期付启动开销。
     *
     * @return 实际移动的条数（0 表示没有可整理项，或之前已经整理过）。
     */
    fun migrateOnce(hostDirectory: File): Int {
        if (!hostDirectory.isDirectory) return 0
        if (File(hostDirectory, LAYOUT_MARKER).isFile) return 0
        var moved = 0
        legacyPlacements.forEach { (name, dirName) ->
            val source = File(hostDirectory, name)
            if (!source.isFile) return@forEach
            val target = File(File(hostDirectory, dirName).apply { mkdirs() }, name)
            if (target.exists()) {
                // 两边都有：新位置为准，旧文件原样留着让用户自己处理，不删不覆盖。
                FileLogger.w(TAG, "旧位置与新位置同名文件并存，保留两份: ${source.absolutePath}")
                return@forEach
            }
            runCatching { Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                .recoverCatching { Files.move(source.toPath(), target.toPath()) }
                .onSuccess { moved++ }
                .onFailure { FileLogger.w(TAG, "旧文件归位失败: ${source.absolutePath}", it) }
        }
        moved += archiveLegacyDirs(hostDirectory)
        // 不论这次有没有搬东西都写标记：新装用户本来就没有旧文件，之后也不必再检查。
        runCatching { File(hostDirectory, LAYOUT_MARKER).writeText("1") }
            .onFailure { FileLogger.w(TAG, "写目录整理标记失败", it) }
        return moved
    }

    /** 迁移事务留下的 `.aicove-legacy-*` 目录收进 `archive/`（这些是只读的历史副本，不再被读写）。 */
    private fun archiveLegacyDirs(hostDirectory: File): Int {
        val parent = hostDirectory.parentFile ?: return 0
        val archive = File(hostDirectory, ARCHIVE_DIR).apply { mkdirs() }
        var moved = 0
        parent.listFiles()?.filter { it.isDirectory && it.name.startsWith(".aicove-legacy-") }
            ?.forEach { legacy ->
                val target = File(archive, legacy.name)
                if (target.exists()) return@forEach
                runCatching {
                    Files.move(legacy.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                }.recoverCatching {
                    Files.move(legacy.toPath(), target.toPath())
                }.onSuccess { moved++ }
                    .onFailure { FileLogger.w(TAG, "迁移归档移动失败: ${legacy.absolutePath}", it) }
            }
        return moved
    }
}