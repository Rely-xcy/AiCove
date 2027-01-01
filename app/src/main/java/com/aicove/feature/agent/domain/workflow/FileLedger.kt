package com.aicove.feature.agent.domain.workflow

import com.aicove.feature.agent.domain.model.AgentMessage
import com.aicove.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 参数里的目标文件路径字段：read/write/edit 类工具的入参就叫这些名字。 */
private val PATH_ARG_KEYS = setOf("path", "file_path", "filepath", "file")

/** 文件账本里的一次访问类型；label 用于摘要末尾固定小节的展示。 */
internal enum class FileLedgerOperation(val label: String) {
    READ("读"),
    WRITE("写"),
    EDIT("改"),
    SEARCH("搜索"),
    LIST("列目录")
}

internal data class FileLedgerEntry(val path: String, val operation: FileLedgerOperation)

/** 账本条数上限：摘要正文本身 ≤1200 字，固定小节最多占一半左右；更多路径是噪声。 */
internal const val FILE_LEDGER_MAX_ENTRIES = 24

/** 单条路径长度上限：正常容器路径 <100 字符，超长多半是参数异常。 */
internal const val FILE_LEDGER_MAX_PATH_CHARS = 160

internal const val FILE_LEDGER_HEADING = "## 涉及文件（最近访问优先）"

private val FILE_LEDGER_PATH_TOOLS = mapOf(
    "readFile" to FileLedgerOperation.READ,
    "writeFile" to FileLedgerOperation.WRITE,
    "editFile" to FileLedgerOperation.EDIT
)

private val FILE_LEDGER_DIRECTORY_TOOLS = mapOf(
    "search" to FileLedgerOperation.SEARCH,
    "list" to FileLedgerOperation.LIST
)

/** rg 中带独立参数值的选项：解析 search 的路径时要跳过它们的值，避免把 pattern 当目录。 */
private val RG_OPTIONS_WITH_VALUE = setOf(
    "-e", "--regexp", "-f", "--file", "-g", "--glob", "-t", "--type", "-T", "--type-not",
    "-m", "--max-count", "-A", "--after-context", "-B", "--before-context", "-C", "--context"
)

/** 用选项给 pattern 时，第一个定位参数就是路径，不能再按「第一个是 pattern」丢掉。 */
private val RG_PATTERN_OPTIONS = setOf("-e", "--regexp", "-f", "--file")

/**
 * 从一段历史里的工具调用提取「涉及文件」账本：readFile / writeFile / editFile 的路径，
 * 以及 search / list 的目录。去重后按最近访问排序（最近的在最前）。
 *
 * 只读 assistant 消息的 toolCalls：工具结果里的正文不参与，避免把输出里出现的路径当成访问。
 */
internal fun buildFileLedger(messages: List<AgentMessage>): List<FileLedgerEntry> {
    val latestByPath = LinkedHashMap<String, FileLedgerEntry>()
    for (message in messages) {
        if (message !is AgentMessage.AssistantMessage) continue
        for (call in message.toolCalls) {
            for (entry in ledgerEntriesOf(call)) {
                // 重复访问同一路径时先移除再放回：Map 的插入顺序即「最近访问」顺序。
                latestByPath.remove(entry.path)
                latestByPath[entry.path] = entry
            }
        }
    }
    return latestByPath.values.toList().asReversed().take(FILE_LEDGER_MAX_ENTRIES)
}

/** 合并多段账本（按段从旧到新）：后一段的访问更新，整体仍按最近访问排序。 */
internal fun mergeFileLedgers(ledgers: List<List<FileLedgerEntry>>): List<FileLedgerEntry> {
    val latestByPath = LinkedHashMap<String, FileLedgerEntry>()
    for (ledger in ledgers) {
        for (entry in ledger.asReversed()) {
            latestByPath.remove(entry.path)
            latestByPath[entry.path] = entry
        }
    }
    return latestByPath.values.toList().asReversed().take(FILE_LEDGER_MAX_ENTRIES)
}

/** 渲染成摘要末尾的固定小节；没有记录时返回空串（调用方不加空小节）。 */
internal fun renderFileLedger(entries: List<FileLedgerEntry>): String {
    if (entries.isEmpty()) return ""
    val shown = entries.take(FILE_LEDGER_MAX_ENTRIES)
    return buildString {
        appendLine(FILE_LEDGER_HEADING)
        for (entry in shown) {
            append("- ")
            append(entry.operation.label)
            append("：")
            appendLine(entry.path.take(FILE_LEDGER_MAX_PATH_CHARS))
        }
        if (entries.size > shown.size) {
            appendLine("- （共 ${entries.size} 个，仅列最近 ${shown.size} 个）")
        }
    }.trimEnd()
}

/** 账本作为摘要请求的附加输入；空账本不加任何内容。 */
internal fun fileLedgerPrompt(entries: List<FileLedgerEntry>): String {
    val section = renderFileLedger(entries)
    return if (section.isBlank()) "" else "\n\n$section"
}

private fun ledgerEntriesOf(call: ToolCall): List<FileLedgerEntry> {
    FILE_LEDGER_PATH_TOOLS[call.name]?.let { operation ->
        val path = pathArgumentOf(call.arguments) ?: return emptyList()
        return listOf(FileLedgerEntry(path, operation))
    }
    val operation = FILE_LEDGER_DIRECTORY_TOOLS[call.name] ?: return emptyList()
    val rawArgs = (call.arguments["args"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    return directoryTargetsOf(call.name, rawArgs).map { FileLedgerEntry(it, operation) }
}

private fun pathArgumentOf(arguments: Map<String, JsonElement>): String? =
    arguments.entries
        .firstOrNull { it.key.lowercase() in PATH_ARG_KEYS }
        ?.let { (it.value as? JsonPrimitive)?.contentOrNull }
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

/**
 * search / list 的参数是 ls / rg 风格的字符串，这里只取「显式写出的路径」：
 * search 的第一个定位参数是 pattern，必须跳过；带独立值的选项（-g/-e 等）的值也跳过。
 */
private fun directoryTargetsOf(toolName: String, rawArgs: String): List<String> {
    val tokens = splitLedgerShellWords(rawArgs)
    val positional = mutableListOf<String>()
    var skipNext = false
    var patternFromOption = false
    for (token in tokens) {
        if (skipNext) {
            skipNext = false
            continue
        }
        if (token.startsWith("-")) {
            if (token in RG_PATTERN_OPTIONS) patternFromOption = true
            if (token in RG_OPTIONS_WITH_VALUE) skipNext = true
            continue
        }
        positional += token
    }
    val candidates =
        if (toolName == "search" && !patternFromOption) positional.drop(1) else positional
    return candidates.filter { looksLikePath(it) }
}

private fun looksLikePath(token: String): Boolean {
    if (token.isBlank()) return false
    return token.startsWith("~") ||
        token == "." ||
        token == ".." ||
        token.startsWith("./") ||
        token.startsWith("../") ||
        token.startsWith("/") ||
        token.contains('/')
}

/** 轻量分词：只处理空白与成对引号，不解释转义；账本只取路径，够用且不会误执行任何东西。 */
private fun splitLedgerShellWords(text: String): List<String> {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    for (ch in text) {
        when {
            quote != null && ch == quote -> quote = null
            quote != null -> current.append(ch)
            ch == '\'' || ch == '"' -> quote = ch
            ch.isWhitespace() -> {
                if (current.isNotEmpty()) {
                    result += current.toString()
                    current.clear()
                }
            }
            else -> current.append(ch)
        }
    }
    if (current.isNotEmpty()) result += current.toString()
    return result
}
