package com.aicove.feature.agent.domain.session

import com.aicove.core.util.FileLogger
import com.aicove.feature.agent.data.local.dao.AgentMessageDao
import com.aicove.feature.agent.data.local.database.AgentDatabase
import com.aicove.feature.agent.data.local.entity.AgentMessageEntity
import com.aicove.feature.agent.domain.model.AgentMessage
import com.aicove.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.aicove.feature.agent.domain.model.CONTEXT_SUMMARY_LEGACY_PREFIX
import com.aicove.feature.agent.domain.tool.ToolCall
import com.aicove.feature.agent.presentation.AgentAttachment
import com.aicove.feature.agent.presentation.MessageRole
import com.aicove.feature.plugin.runtime.PluginObservationEvents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MessagePersistenceUseCase @Inject constructor(
    private val agentMessageDao: AgentMessageDao,
    private val agentDatabase: AgentDatabase,
    private val pluginObservations: PluginObservationEvents
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** agent_messages 表变更版本号：任何写路径（含 rewind 删除、压缩标记、冷启动清理）触发递增，
     *  作为 [buildHistory] 缓存的失效信号。InvalidationTracker 监听表级变更，覆盖所有 DAO 写入。 */
    private val dbVersion = java.util.concurrent.atomic.AtomicLong(0)

    /** 按 sessionId 缓存重建后的上下文历史；只保留最近几个会话，其余重建一次即可。 */
    private val historyCache = object : LinkedHashMap<String, HistoryEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HistoryEntry>?): Boolean =
            size > MAX_CACHED_HISTORIES
    }

    private class HistoryEntry(
        val version: Long,
        val pendingToolMarker: String,
        val messages: List<AgentMessage>
    )

    init {
        agentDatabase.invalidationTracker.addObserver(
            object : androidx.room.InvalidationTracker.Observer(arrayOf("agent_messages")) {
                override fun onInvalidated(tables: Set<String>) {
                    dbVersion.incrementAndGet()
                }
            }
        )
    }

    /** 内嵌图片 base64 的 LRU 缓存：key = path:size:lastModified，避免工具循环中
     *  每轮 LLM 调用都重读文件 + base64 编码。带条目与总字节双重上限。 */
    private class CachedImage(val mimeType: String, val base64: String)

    private val imageBase64Cache = object : LinkedHashMap<String, CachedImage>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedImage>?): Boolean =
            size > MAX_IMAGE_CACHE_ENTRIES
    }
    private var imageCacheBytes = 0L

    private fun cachedImageBase64(key: String): CachedImage? = synchronized(imageBase64Cache) { imageBase64Cache[key] }

    private fun cacheImageBase64(key: String, value: CachedImage) {
        synchronized(imageBase64Cache) {
            val old = imageBase64Cache.put(key, value)
            imageCacheBytes += value.base64.length - (old?.base64?.length ?: 0)
            while (imageCacheBytes > MAX_IMAGE_CACHE_BYTES && imageBase64Cache.isNotEmpty()) {
                val it = imageBase64Cache.entries.iterator()
                val eldest = it.next()
                it.remove()
                imageCacheBytes -= eldest.value.base64.length
            }
        }
    }

    // 单调递增时间戳：保证同毫秒内多次落库的顺序稳定（assistant 永远在其 tool 结果之前）。
    @Volatile
    private var lastTimestamp = 0L

    @Synchronized
    fun nextTimestamp(): Long {
        val now = System.currentTimeMillis()
        val ts = if (now > lastTimestamp) now else lastTimestamp + 1
        lastTimestamp = ts
        return ts
    }

    suspend fun persist(
        sessionId: String,
        role: MessageRole,
        content: String,
        id: String = UUID.randomUUID().toString(),
        toolCalls: List<ToolCall> = emptyList(),
        toolCallId: String? = null,
        toolName: String? = null,
        toolArgs: String? = null,
        isError: Boolean = false,
        reasoning: String? = null,
        signature: String? = null,
        thinkingBlocksJson: String? = null,
        attachments: List<AgentAttachment> = emptyList(),
        inputTokens: Int = 0,
        outputTokens: Int = 0,
        cachedInputTokens: Int = 0,
        ttfbMillis: Int? = null,
        generationWindowMillis: Int? = null,
        isCompacted: Boolean = false,
        isContextExcluded: Boolean = false
    ) {
        val workspaceRef = pluginObservations.captureWorkspaceRef()
        agentMessageDao.insert(
            AgentMessageEntity(
                id = id,
                sessionId = sessionId,
                role = role.name,
                content = sanitizeContent(content),
                timestamp = nextTimestamp(),
                toolCallsJson = if (toolCalls.isNotEmpty()) capBytes(json.encodeToString(toolCalls), MAX_SNAPSHOT_BYTES) else null,
                toolCallId = toolCallId,
                toolName = toolName,
                toolArgs = toolArgs?.let { capBytes(it, MAX_TOOL_ARGS_BYTES) },
                isError = isError,
                reasoning = reasoning?.let { sanitizeContent(it) },
                signature = signature?.let { capBytes(it, MAX_SNAPSHOT_BYTES) },
                thinkingBlocksJson = thinkingBlocksJson?.let { capBytes(it, MAX_SNAPSHOT_BYTES) },
                attachmentsJson = if (attachments.isNotEmpty()) capBytes(json.encodeToString(attachments), MAX_ATTACHMENTS_BYTES) else null,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                cachedInputTokens = cachedInputTokens,
                ttfbMillis = ttfbMillis,
                generationWindowMillis = generationWindowMillis,
                isCompacted = isCompacted,
                isContextExcluded = isContextExcluded
            )
        )
        if (workspaceRef != null) pluginObservations.messagesChanged(sessionId, workspaceRef)
    }

    fun invalidateHistory(sessionId: String) {
        dbVersion.incrementAndGet()
        synchronized(historyCache) {
            historyCache.remove(sessionId)
        }
    }

    suspend fun rewindConversation(sessionId: String, cutoff: Long) {
        agentMessageDao.rewindConversation(sessionId, cutoff)
        invalidateHistory(sessionId)
    }

    suspend fun updateContent(messageId: String, newContent: String) {
        agentMessageDao.updateMessageContent(messageId, sanitizeContent(newContent))
    }

    /** 清掉指定消息的 thinking 快照（签名校验失败后的降级恢复），并让历史缓存失效。 */
    suspend fun clearThinkingSnapshots(sessionId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        agentMessageDao.clearThinkingSnapshots(ids)
        invalidateHistory(sessionId)
    }

    companion object {
        /**
         * 单条消息各文本字段的持久化上限（UTF-8 字节数）。远小于 SQLite CursorWindow 单窗口约 2MB
         * 的硬限制，防止超大内容撑爆数据行导致读取消息时崩溃。
         *
         * 按字节而非字符设限：中文等文本单字符最多占 3 字节，字符数上限约束不住真实占用。
         * 也不能只限制单个字段——同一条消息可同时带正文、思考、工具入参等多份大快照，
         * 各字段上限之和（约 720KB）必须整体留在窗口大小之下，否则该行可能因窗口预填充
         * 而无处安放，读取时抛 IllegalStateException「Couldn't read row N, col 0 from CursorWindow」。
         */
        const val MAX_CONTENT_BYTES = 150_000
        const val MAX_SNAPSHOT_BYTES = 100_000
        const val MAX_ATTACHMENTS_BYTES = 20_000
        /** 工具入参上限：与正文同量级，长参数（如大段文件内容）能完整落库、由 UI 限高滚动查看。 */
        const val MAX_TOOL_ARGS_BYTES = 150_000
        const val IMAGE_OMITTED_MARKER = "[图片已省略：内嵌图片数据过大]"
        private const val TAG = "MessagePersistenceUseCase"
        const val CONTENT_TRUNCATED_MARKER = "…[内容过长，已截断]"
        /** 图片 base64 缓存条目上限。 */
        private const val MAX_IMAGE_CACHE_ENTRIES = 12
        /** 图片 base64 缓存总字节上限（base64 为原始大小的 ~4/3，48MB 约可存 36MB 原始图片）。 */
        private const val MAX_IMAGE_CACHE_BYTES = 48L * 1024 * 1024
        /** 上下文历史缓存保留的会话数上限：每份是整段会话消息（含图片 base64），不能按会话数无限累积。 */
        private const val MAX_CACHED_HISTORIES = 4

        /** 内嵌 base64 图片 data URL（`data:image/...;base64,...`）。 */
        private val INLINE_BASE64_IMAGE = Regex("""data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=\r\n]+""")

        internal fun orderHistoryEntities(entities: List<AgentMessageEntity>): List<AgentMessageEntity> {
            // 聊天按压缩触发时间展示；模型必须先读摘要，再读保留历史。
            val (compaction, retained) = entities.partition { it.isCompactionMarker || it.isContextSummary }
            return compaction + retained
        }

        /** UTF-8 单字符最多占 3 字节，故 [String.length] 的三倍不超上限时无需实际编码即可放行。 */
        private fun definitelyFits(raw: String, maxBytes: Int): Boolean =
            raw.length.toLong() * 3 <= maxBytes

        /**
         * 落库前的内容净化，为所有 provider/模型提供统一兜底防线：
         * 1. 剥离内嵌的 base64 图片 data URL（替换为占位说明），此类内容本不该进数据库文本；
         * 2. 剥离后仍超长的内容按 UTF-8 字节截断到 [MAX_CONTENT_BYTES]，避免任何超大行触发 CursorWindow 崩溃。
         */
        internal fun sanitizeContent(raw: String): String {
            if (definitelyFits(raw, MAX_CONTENT_BYTES) && !raw.contains("data:image/", ignoreCase = true)) {
                return raw
            }
            val stripped = INLINE_BASE64_IMAGE.replace(raw, IMAGE_OMITTED_MARKER)
            val capped = capBytes(stripped, MAX_CONTENT_BYTES)
            return if (capped.length < stripped.length) capped + CONTENT_TRUNCATED_MARKER else capped
        }

        /**
         * 落库前对 JSON 快照字段（toolCallsJson / thinkingBlocksJson / attachmentsJson）与
         * 思考签名等非展示文本按 UTF-8 字节截断。截断后 JSON 不再可解析，读取方经 runCatching
         * 降级为「无工具调用 / 无思考快照 / 无附件」，而非崩溃；不带截断标记，避免给解析方徒增无意义内容。
         * 截断按码点边界进行，不切出半个代理对。
         */
        internal fun capBytes(raw: String, maxBytes: Int): String {
            if (definitelyFits(raw, maxBytes)) return raw
            var used = 0
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                val isPair = c.isHighSurrogate() && i + 1 < raw.length && raw[i + 1].isLowSurrogate()
                val charBytes = when {
                    isPair -> 4
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    else -> 3
                }
                if (used + charBytes > maxBytes) break
                used += charBytes
                i += if (isPair) 2 else 1
            }
            return if (i >= raw.length) raw else raw.substring(0, i)
        }
    }

    /**
     * 从持久化的消息重建合法的上下文历史。
     * 关键：只保留「assistant 的 tool_call」与「tool 结果」能配对成功的部分，
     * 丢弃任何一方缺失的悬挂项，避免回放出现孤儿 tool_use / tool_result 违反 API 约束。
     * 已被上下文压缩标记的消息（isCompacted=true）不参与回放。
     *
     * 链式摘要：未淘汰的新语义摘要块（foldsUpToTimestamp>0）全部按序前置，原文窗口按最大块
     * 边界裁剪；旧单块（边界 0，升级前的库）只取最新一对，不抬窗口边界。
     */
    suspend fun buildHistory(sessionId: String, pendingToolMarker: String): List<AgentMessage> {
        // 版本化缓存：agent_messages 表无变更且 marker 相同时直接复用上次重建结果，
        // 避免工具循环中每轮 LLM 调用都全量读库 + 多次遍历 + JSON 解码。
        // InvalidationTracker 覆盖所有写路径（含 rewind 删除、压缩标记、冷启动清理），不会漏失效。
        val version = dbVersion.get()
        synchronized(historyCache) {
            historyCache[sessionId]?.let { cached ->
                if (cached.version == version && cached.pendingToolMarker == pendingToolMarker) {
                    return cached.messages
                }
            }
        }
        val messages = withContext(Dispatchers.IO) {
            buildHistoryUncached(sessionId, pendingToolMarker)
        }
        synchronized(historyCache) {
            historyCache[sessionId] = HistoryEntry(version, pendingToolMarker, messages)
        }
        return messages
    }

    private suspend fun buildHistoryUncached(sessionId: String, pendingToolMarker: String): List<AgentMessage> {
        val allEntities = agentMessageDao.getMessagesBySessionOnce(sessionId)
            .filter { !it.isCompacted && !it.isContextExcluded }

        // 链式摘要：未淘汰的新语义摘要块（foldsUpToTimestamp>0）按序前置，原文窗口按最大块边界
        // 裁剪；旧单块（边界 0，升级前的库）只取最新一对，不抬窗口边界。
        val allSummaryPairs = collectSummaryPairs(allEntities)
        val modernPairs = allSummaryPairs.filter { it.summary.foldsUpToTimestamp > 0L }
        var boundary = modernPairs.maxOfOrNull { it.summary.foldsUpToTimestamp } ?: 0L
        // 边界异常钳制（备份导入等时间戳乱序）：边界不早于窗口内最新普通行时，会把边界之后的
        // 原文也全滤掉——钳到 latestNormalTs-1，宁可多回放一次重复也不丢原文。
        val latestNormalTs = allEntities
            .filter { !it.isCompactionMarker && !it.isContextSummary }
            .maxOfOrNull { it.timestamp } ?: 0L
        if (latestNormalTs in 1..boundary) {
            FileLogger.w(
                TAG,
                "摘要覆盖边界异常（boundary=$boundary ≥ 最新普通行 ts=$latestNormalTs），已钳制到 latestNormalTs-1"
            )
            boundary = latestNormalTs - 1
        }
        val legacyPairs = allSummaryPairs.filter { it.summary.foldsUpToTimestamp == 0L }
        // 旧块在前、新块在后，与压缩时内存视图 preservedBlocks + 新块 + tail 的顺序一致。
        val replayedPairs = listOfNotNull(legacyPairs.lastOrNull()) + modernPairs

        val entities = orderHistoryEntities(
            allEntities.filter {
                !it.isCompactionMarker && !it.isContextSummary && it.timestamp > boundary
            }
        )

        // 第一遍：求 assistant 声明的 toolCallId 与 tool 结果 toolCallId 的交集。
        val declaredIds = mutableSetOf<String>()
        val resultIds = mutableSetOf<String>()
        for (e in entities) {
            when (MessageRole.valueOf(e.role)) {
                MessageRole.ASSISTANT -> e.toolCallsJson?.let {
                    runCatching { json.decodeFromString<List<ToolCall>>(it) }
                        .getOrNull()?.forEach { tc -> declaredIds.add(tc.id) }
                }
                MessageRole.TOOL -> {
                    // 只有真正完成的结果才计入配对；执行中占位行（完成事件未回来的孤儿）不算。
                    if (!e.content.startsWith(pendingToolMarker) &&
                        !e.content.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
                    ) {
                        e.toolCallId?.let { resultIds.add(it) }
                    }
                }
                else -> {}
            }
        }
        val validIds = declaredIds intersect resultIds

        // 第二遍：构建消息，过滤掉无法配对的工具调用 / 工具结果。
        val result = mutableListOf<AgentMessage>()

        // 摘要块链先前置：每块 = marker（缺失时用空 id 合成）+ 摘要。
        for (pair in replayedPairs) {
            result.add(
                AgentMessage.UserMessage(
                    id = pair.marker?.id ?: "",
                    content = CONTEXT_COMPACTION_MARKER
                )
            )
            result.add(
                AgentMessage.AssistantMessage(
                    id = pair.summary.id,
                    content = pair.summary.content.removePrefix(CONTEXT_SUMMARY_LEGACY_PREFIX).trimStart(),
                    reasoning = pair.summary.reasoning ?: "",
                    signature = pair.summary.signature ?: "",
                    thinkingBlocksJson = pair.summary.thinkingBlocksJson ?: ""
                )
            )
        }

        for (e in entities) {
            when (MessageRole.valueOf(e.role)) {
                MessageRole.USER -> {
                    val rawContent = if (e.isCompactionMarker) CONTEXT_COMPACTION_MARKER else e.content
                    val attachments = if (!e.isCompactionMarker) {
                        e.attachmentsJson?.let {
                            runCatching { json.decodeFromString<List<AgentAttachment>>(it) }.getOrNull()
                        } ?: emptyList()
                    } else emptyList()

                    val finalContent = if (attachments.isNotEmpty()) {
                        val attachmentText = buildString {
                            append("附件：")
                            attachments.forEach { att ->
                                append('\n')
                                append("- ")
                                append(att.fileName)
                                append("：")
                                append(att.containerPath)
                            }
                        }
                        if (rawContent.isBlank()) attachmentText else "${rawContent.trimEnd()}\n\n$attachmentText"
                    } else {
                        rawContent
                    }

                    val images = attachments.mapNotNull { it.toAgentImage() }

                    result.add(
                        AgentMessage.UserMessage(
                            id = e.id,
                            content = finalContent,
                            images = images
                        )
                    )
                }
                MessageRole.ASSISTANT -> {
                    val toolCalls = e.toolCallsJson?.let {
                        runCatching { json.decodeFromString<List<ToolCall>>(it) }.getOrNull()
                    }?.filter { it.id in validIds } ?: emptyList()
                    val imageAttachments = e.attachmentsJson?.let {
                        runCatching { json.decodeFromString<List<AgentAttachment>>(it) }.getOrNull()
                    }.orEmpty()
                    if (e.content.isNotBlank() || toolCalls.isNotEmpty() || imageAttachments.isNotEmpty()) {
                        result.add(
                            AgentMessage.AssistantMessage(
                                id = e.id,
                                content = e.content.removePrefix(CONTEXT_SUMMARY_LEGACY_PREFIX).trimStart(),
                                toolCalls = toolCalls,
                                reasoning = e.reasoning ?: "",
                                signature = e.signature ?: "",
                                thinkingBlocksJson = e.thinkingBlocksJson ?: "",
                                inputTokens = e.inputTokens,
                                // 附件里的图片按路径重建 base64（带缓存），供下一轮上下文回放。
                                images = imageAttachments.mapNotNull { it.toAgentImage() }
                            )
                        )
                    }
                }
                MessageRole.TOOL -> {
                    val tcId = e.toolCallId
                    if (tcId != null && tcId in validIds) {
                        result.add(
                            AgentMessage.ToolResultMessage(
                                id = tcId,
                                messageId = e.id,
                                toolName = e.toolName ?: "unknown",
                                result = e.content
                            )
                        )
                    }
                }
            }
        }
        return result
    }

    /** 参与回放的一个摘要块：摘要行 + 紧贴它前面的 marker 行（缺失时为 null，拼装时合成）。 */
    private data class SummaryPair(val summary: AgentMessageEntity, val marker: AgentMessageEntity?)

    /** 摘要行按 timestamp 升序，每块带上紧贴它前面的 isCompactionMarker 行（不比较时间戳）。 */
    private fun collectSummaryPairs(entities: List<AgentMessageEntity>): List<SummaryPair> {
        val pairs = mutableListOf<SummaryPair>()
        for ((index, e) in entities.withIndex()) {
            if (!e.isContextSummary) continue
            val marker = entities.getOrNull(index - 1)?.takeIf { it.isCompactionMarker }
            pairs.add(SummaryPair(e, marker))
        }
        return pairs
    }

    private fun AgentAttachment.toAgentImage(): com.aicove.feature.agent.domain.model.AgentImage? {
        if (!isImage || localPath.isBlank()) return null
        val file = java.io.File(localPath)
        if (!file.exists() || !file.isFile || file.length() <= 0) return null
        // 按路径+大小+修改时间缓存 base64：文件未变时直接复用，省去每次 LLM 调用的重读+编码。
        val key = "$localPath:${file.length()}:${file.lastModified()}"
        cachedImageBase64(key)?.let { cached ->
            return com.aicove.feature.agent.domain.model.AgentImage(
                mimeType = cached.mimeType,
                base64Data = cached.base64,
                path = containerPath
            )
        }
        return try {
            val (mime, base64) = com.aicove.core.util.ImageDownscaler.downscaleFileToBase64(
                file, mimeType.ifBlank { "image/jpeg" }
            ) ?: return null
            cacheImageBase64(key, CachedImage(mime, base64))
            com.aicove.feature.agent.domain.model.AgentImage(
                mimeType = mime,
                base64Data = base64,
                path = containerPath
            )
        } catch (e: Exception) {
            null
        }
    }
}
