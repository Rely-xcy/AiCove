package com.aicove.feature.agent.domain.workflow

import com.aicove.core.branding.BrandPaths
import com.aicove.core.util.FileLogger
import com.aicove.feature.agent.domain.container.ContainerInstaller
import com.aicove.feature.agent.domain.model.AgentMessage
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/** 归档目录名（宿主与容器共用同一个名字）。 */
internal const val COMPACTED_HISTORY_DIR_NAME = "compacted-history"

/** 归档文件的容器内目录；摘要正文里的路径与 prune 的引用解析共用它，避免两处漂移。 */
internal const val COMPACTED_HISTORY_CONTAINER_DIR = "${BrandPaths.CONFIG_ROOT}/$COMPACTED_HISTORY_DIR_NAME"

internal val COMPACTED_HISTORY_PATH_REGEX =
    Regex(
        "(?:" + Regex.escape(COMPACTED_HISTORY_CONTAINER_DIR) + "|" +
            Regex.escape(BrandPaths.Legacy.CONFIG_ROOT + "/" + COMPACTED_HISTORY_DIR_NAME) +
            ")" + """"/([A-Za-z0-9._-]+\.md)""""
    )

/**
 * 从若干份活跃摘要正文里解析归档文件名。
 *
 * 摘要正文是归档路径的唯一权威来源：归档把路径附在摘要末尾，链式摘要又要求逐条保留，
 * 所以直接解析正文即可，不需要额外的引用索引文件。
 */
internal fun referencedArchiveFileNames(summaries: List<String>): Set<String> =
    summaries.flatMap { summary ->
        COMPACTED_HISTORY_PATH_REGEX.findAll(summary).map { it.groupValues[1] }.toList()
    }.toSet()

/**
 * 压缩前把被折叠的历史原文存档，并在摘要里附上路径。
 *
 * 压缩会把 head 标成已压缩、不再回放，摘要没覆盖到的内容等于永久丢失。存档不是给模型当上下文用，
 * 而是留一条「需要细节时自己去读」的退路：目录在容器内 `/root/.aicove` 下，模型用现成的文件工具即可读取。
 */
interface CompactedHistoryArchive {
    /**
     * @param referencedFiles 仍被活跃摘要引用的归档文件名；null 表示引用未知（不执行清理）。
     * @return 容器内路径；落盘失败返回 null（调用方降级为不提示路径）。
     */
    fun archive(sessionId: String?, messages: List<AgentMessage>, referencedFiles: Set<String>? = null): String?
}

@Singleton
class FileCompactedHistoryArchive @Inject constructor(
    private val containerInstaller: ContainerInstaller
) : CompactedHistoryArchive {
    private companion object {
        const val TAG = "CompactedHistoryArchive"

        /** 单条消息写入档案的上限，防止一条巨型工具输出撑爆文件。 */
        const val MAX_FIELD_CHARS = 200_000

        /** 保留策略：任一上限超出就从最旧的开始删。 */
        const val RETENTION_DAYS = 7
        const val RETENTION_MAX_BYTES = 32L * 1024 * 1024
        const val RETENTION_MAX_FILES = 30

        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }

    private val archiveDir: File get() = File(containerInstaller.aicodeDir, COMPACTED_HISTORY_DIR_NAME)

    override fun archive(
        sessionId: String?,
        messages: List<AgentMessage>,
        referencedFiles: Set<String>?
    ): String? {
        if (messages.isEmpty()) return null
        return try {
            val dir = archiveDir.apply { mkdirs() }
            val file = uniqueFile(dir, sessionId)
            file.writeText(render(messages), Charsets.UTF_8)
            // 新文件本身也受保护：单次归档可能就超过总大小配额，不能刚写完就把自己删了。
            if (referencedFiles != null) prune(dir, referencedFiles + file.name)
            val path = "$COMPACTED_HISTORY_CONTAINER_DIR/${file.name}"
            FileLogger.i(TAG, "已归档 ${messages.size} 条被压缩历史: $path")
            path
        } catch (e: Exception) {
            FileLogger.w(TAG, "归档被压缩历史失败: ${e.message}", e)
            null
        }
    }

    private fun render(messages: List<AgentMessage>): String = buildString {
        appendLine("# 被压缩的历史原文")
        appendLine()
        appendLine("以下内容已从对话上下文中折叠出去，仅在需要核对细节时查阅。")
        appendLine()
        messages.forEachIndexed { index, message ->
            appendLine("## ${index + 1}. ${roleOf(message)}")
            appendLine()
            appendLine(clip(bodyOf(message)))
            appendLine()
        }
    }

    private fun roleOf(message: AgentMessage): String = when (message) {
        is AgentMessage.UserMessage -> "用户"
        is AgentMessage.AssistantMessage -> "助手"
        is AgentMessage.ToolResultMessage -> "工具结果"
    }

    private fun bodyOf(message: AgentMessage): String = when (message) {
        is AgentMessage.UserMessage -> message.content

        is AgentMessage.AssistantMessage -> buildString {
            if (message.content.isNotBlank()) appendLine(message.content)
            if (message.toolCalls.isNotEmpty()) {
                appendLine()
                message.toolCalls.forEach { call ->
                    appendLine("[工具调用] ${call.name} ${call.arguments}")
                }
            }
        }

        is AgentMessage.ToolResultMessage -> "[${message.toolName}]\n${message.result}"
    }

    /** 归档存的是原文：拿投影或摘录存档，等于把「需要时能读回原文」这唯一退路也压掉了。 */
    private fun clip(text: String): String {
        if (text.length <= MAX_FIELD_CHARS) return text
        return text.take(MAX_FIELD_CHARS) + "\n[档案内单条消息过长，已截断 ${text.length - MAX_FIELD_CHARS} 字符]"
    }

    /**
     * 保留策略：先按天数删过期，再按文件数与总大小从最旧开始删。
     *
     * [referenced] 里的文件跳过：它们仍被活跃摘要引用，删了摘要里的路径就失效。
     * 跳过不中断循环——过期/超量对后面的文件仍然成立时要继续删。
     */
    private fun prune(dir: File, referenced: Set<String>) {
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".md") }?.toList().orEmpty()
        if (files.isEmpty()) return
        val sorted = files.sortedBy { it.lastModified() }
        val expireBefore = System.currentTimeMillis() - RETENTION_DAYS * 24L * 60 * 60 * 1000

        var totalBytes = sorted.sumOf { it.length() }
        var remaining = sorted.size
        for (file in sorted) {
            val expired = file.lastModified() < expireBefore
            val tooMany = remaining > RETENTION_MAX_FILES
            val tooBig = totalBytes > RETENTION_MAX_BYTES
            if (!expired && !tooMany && !tooBig) break
            if (file.name in referenced) continue
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
                remaining--
            }
        }
    }

    private fun uniqueFile(dir: File, sessionId: String?): File {
        val safeSession = sessionId.orEmpty()
            .map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '-' }
            .joinToString("")
            .trim('-')
            .ifBlank { "session" }
            .take(32)
        val base = "$safeSession-${LocalDateTime.now().format(TIMESTAMP_FORMAT)}"
        var candidate = File(dir, "$base.md")
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base-$index.md")
            index++
        }
        return candidate
    }
}