package com.aicove.feature.agent.domain.provider

import com.aicove.feature.agent.domain.model.AgentImage
import com.aicove.feature.agent.domain.model.AgentMessage
import com.aicove.feature.agent.domain.model.ReasoningCapability
import com.aicove.feature.agent.domain.tool.AgentTool
import com.aicove.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.flow.Flow
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

data class AIResponse(
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    /**
     * 模型停止的原因。Anthropic: "end_turn" / "tool_use" / "max_tokens" / "refusal" /
     * "model_context_window_exceeded" / "pause_turn"；OpenAI: "stop" / "tool_calls" / "length"；
     * Gemini（generateContent 的 finishReason，全大写）: "STOP" / "MAX_TOKENS" / "SAFETY" 等；
     * Gemini（Interactions 的 status，小写）: "completed" / "requires_action" / "failed" /
     * "budget_exceeded"（`incomplete` 已由 [interactionStopReason] 归一为 "length"）。
     * 当值命中 [TRUNCATION_STOP_REASONS] 时表示输出因 token 上限被截断，Agent 循环应自动续写。
     */
    val stopReason: String? = null,
    /**
     * 服务端给出的停止原因说明（Anthropic `stop_details.explanation`）。
     * 拒答时正文可能为空，只有这里有可展示的理由。取不到时为 null。
     */
    val stopDetail: String? = null,
    /** 本轮模型的完整思考过程（对应 OpenAI/DeepSeek 的 reasoning_content）。非空时需回传给 API，否则 DeepSeek 思考模式会报 400。 */
    val reasoning: String? = null,
    /** Anthropic extended thinking 的加密签名（thinking block 的 signature）。多轮/工具循环须随 thinking 原样回传，否则 400。其他 provider 为 null。 */
    val signature: String? = null,
    /**
     * 本轮 provider 原生“思考 / 签名”块的原样快照（JSON 文本），下一轮需原样、原序回传：
     * - Anthropic：thinking / redacted_thinking 内容块数组（redacted 的 `data` 不可重建，合并多块会被 400）。
     * - Gemini（generateContent）：model 轮的 `parts` 数组，因为 `thoughtSignature` 是挂在任意 part
     *   （常在 functionCall part 或最后一个 part）上的元数据，只有整块原样回传才能保住推理连续性。
     * - Gemini（Interactions）：模型产出的 `steps` 数组（thought / model_output / function_call）。
     *   官方要求无状态模式下把这些 step 原样回传，thought 上的 `signature` 与 function_call 都不可重建。
     * 其他 provider 为 null。
     */
    val thinkingBlocksJson: String? = null,
    /** 本轮输入 token 数（来自 API 返回的 usage）。取不到时为 0。 */
    val inputTokens: Int = 0,
    /** 本轮输出 token 数（来自 API 返回的 usage）。取不到时为 0。 */
    val outputTokens: Int = 0,
    /** 本轮输入中命中服务端缓存的部分（OpenAI cached_tokens / Anthropic cache_read_input_tokens / Gemini cachedContentTokenCount）。取不到时为 0。 */
    val cachedInputTokens: Int = 0,
    /** 本轮写入服务端缓存的 token 数（Anthropic cache_creation_input_tokens）。按高于普通输入的单价计费，取不到时为 0。 */
    val cacheCreationTokens: Int = 0,
    /**
     * 本轮模型直接输出的图片（Gemini Nano Banana 图像模型走 Interactions 时产出）。
     * 元素带 base64 数据；工作流负责落盘并构造 UI 附件。其他 provider / 模型恒为空。
     */
    val images: List<AgentImage> = emptyList()
) {
    val isTruncated: Boolean
        get() = stopReason in TRUNCATION_STOP_REASONS

    /** 本轮因服务端策略/上下文超限而中止：正文可能残缺或为空，Agent 循环不应把它当正常完成继续。 */
    val isAborted: Boolean
        get() = stopReason in ABORT_STOP_REASONS

    companion object {
        /**
         * 输出被 token 上限截断（Anthropic / OpenAI / Gemini 三家的写法）。
         * Gemini Interactions 的 `incomplete` 由 [interactionStopReason] 归一到 `length` 后命中，
         * 不直接收录 `incomplete`——Responses API 的同名状态还涵盖 content_filter 等非截断原因。
         */
        val TRUNCATION_STOP_REASONS = setOf("max_tokens", "length", "MAX_TOKENS")

        /**
         * 需要向用户解释而非静默完成的 stop_reason。
         * 前两个是 Anthropic；大写那组是 Gemini generateContent 的 finishReason（安全拦截 /
         * 禁止内容 / 黑名单 / 敏感信息）；最后两个是 Gemini Interactions 的 status。
         */
        val ABORT_STOP_REASONS = setOf(
            "refusal",
            "model_context_window_exceeded",
            "SAFETY",
            "PROHIBITED_CONTENT",
            "BLOCKLIST",
            "SPII",
            "failed",
            "budget_exceeded"
        )
    }
}

/**
 * 本轮模型是否真的什么都没返回：无正文、无工具调用、无图片。
 *
 * 用于区分「模型确实没话可说」与「上游回了个空响应就结束」：后者以前会被当成正常完成，
 * 本轮静默收尾——界面无回应、库里无痕迹，用户只能看到自己那句提问。
 */
fun AIResponse.isEmptyStream(): Boolean =
    content.isBlank() && toolCalls.isEmpty() && images.isEmpty()

/**
 * 空流不能当正常完成：HTTP 200 但一个字没回时，上层若照旧收尾就会「界面无回应、库里无痕迹」。
 *
 * 但「正文为空」不等于空流：拒答（refusal/SAFETY…）与截断（max_tokens/length）本来就可能是
 * 空正文，这两种要留给上层按 stopReason 处理（拒答要解释、截断要续写），不能一律报错盖掉原因。
 * 只有「没正文、没工具、没图片，且没有中止/截断原因」才是真正的空响应。
 */
internal fun AIResponse.requireContent(): AIResponse {
    if (isEmptyStream() && !isAborted && !isTruncated) {
        throw StreamApiException("empty_response", "LLM 未返回任何内容（服务端返回空响应，可能是上游拒绝或流被截断）")
    }
    return this
}

/**
 * 一次 Key 切换的结果：新 Key 与其在候选列表中的序号（1 起），供 adapter 改写凭据并通知 UI。
 */
data class KeySwitchOutcome(val newKey: String, val newIndex: Int, val total: Int)

/**
 * 所有候选 Key 都失败时抛出。文案已包含原始失败原因，交由上层原样展示。
 */
class AllKeysFailedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 流式补全过程中向上游推送的分块。
 * [TextDelta] 为模型新吐出的一小段文字（增量，非累积）；
 * [Final] 在本轮结束时给出完整结果（聚合后的文字 + 工具调用），供 Agent 循环驱动后续工具执行。
 * [Retrying] 在网络重试时推送，供 UI 展示"正在重试"提示。
 * [KeySwitched] 在多 Key 自动切换时推送，供 UI 提示本次请求已改用的 Key。
 */
sealed class AIStreamChunk {
    data class TextDelta(val text: String) : AIStreamChunk()
    /** 模型新吐出的一小段思考过程（增量，非累积）。仅用于 UI 实时展示，不进入上下文回放。 */
    data class ReasoningDelta(val text: String) : AIStreamChunk()
    /**
     * 模型刚开始产出一次工具调用、工具名已经确定（参数还在流式传输中）。
     *
     * 写整份文件、长命令这类工具的参数很长，这段流式可能持续好几秒；期间既没有正文也没有
     * 思考增量，UI 只能显示笼统的「正在思考」。上游在工具名一出现就推一条本事件，UI 就能把
     * 状态换成具体场景（「正在编辑文件」）。不参与任何执行判定，纯粹是 UI 提示。
     */
    data class ToolCallDeclared(val name: String) : AIStreamChunk()
    data class Final(val response: AIResponse) : AIStreamChunk()
    /** 网络请求正在重试。仅用于 UI 实时展示，不进入上下文回放。[error] 为触发重试的错误摘要，供 UI 展示具体原因。 */
    data class Retrying(val attempt: Int, val maxRetries: Int, val error: RetryErrorInfo) : AIStreamChunk()
    /** 当前 Key 不可用，已自动切到第 [newIndex]/[total] 个 Key 并重发本次请求。仅用于 UI 提示。 */
    data class KeySwitched(val newIndex: Int, val total: Int) : AIStreamChunk()
}

interface AIProvider {
    var apiKey: String
    var baseUrl: String
    var useFullUrl: Boolean

    /**
     * 切到该提供商的新版端点：OpenAI 走 Responses API（`v1/responses`），
     * Gemini 走 Interactions API（`v1beta/interactions`）。Anthropic 忽略。
     */
    var useResponseApi: Boolean
    var model: String

    /**
     * 当前 provider 配置 id（数据库主键），用于关联自定义模型元数据。
     * 调用前由工作流设置；为空时元数据解析回退纯自动（拉取/内置/默认）。
     */
    var providerId: String

    /**
     * 当前会话 id，仅用于日志归档：调用前由工作流设置，[com.aicove.core.util.AILogger]
     * 据此把每次请求/响应写到对应会话的文件。为 null 时落到 `session-unknown.log`。
     */
    var logSessionId: String?

    /**
     * 自定义请求头（Header 名 -> 值，值可含 `{{SESSION_ID}}` / `{{API_KEY}}` 占位符）。
     * 由 [com.aicove.feature.agent.domain.provider.resolveCustomHeaders] 替换占位符后写出，
     * 完全覆盖该提供商请求的同名默认头。
     */
    var customHeaders: Map<String, String>

    /**
     * 多 Key 自动切换钩子，由工作流在装配 provider 时注入；为 null 表示不启用（如生图等旁路）。
     * 入参为本次失败异常、当前使用的 Key、本次请求已试过的 Key 集合。返回非 null 表示已切到
     * [KeySwitchOutcome.newKey]，adapter 应改写 [apiKey] 并重发；返回 null 表示不是「Key 不可用」
     * 类失败或候选已用尽（用尽时实现方抛 [AllKeysFailedException]）。
     */
    var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)?

    /**
     * 本次请求允许的最大输出 token 数，来自模型元数据的输出上限（models.dev `limit.output`）。
     * 调用前由工作流设置；为 null 时各 adapter 用自身默认值或不发该参数。
     */
    var maxOutputTokens: Int?

    /**
     * 当前模型的思考控制能力，调用前由工作流按模型元数据注入（见 [com.aicove.feature.agent.domain.provider.toReasoningCapability]）。
     * 为 null 表示未知，此时 adapter 按协议经 [ReasoningResolver] 保守兜底，不会发可能被 400 的档位。
     */
    var reasoningCapability: ReasoningCapability?

    /**
     * 本次请求的采样温度，调用前由工作流按模型元数据设置（见 [fixedTemperature]）。
     * null 表示请求里不带该字段、用服务端默认——服务端把温度固定住的模型（kimi-k3、gpt-5 系等）
     * 带上任何值都会 400。
     */
    var temperature: Float?

    /**
     * 流式请求等待首个内容块的上限（毫秒），调用前由工作流按「偏好设置 → 网络」写入。
     * 默认 5 分钟；0 表示不限制，此时仅靠连接超时与手动取消兜底。
     */
    var firstByteTimeoutMs: Long

    /**
     * 流式响应中相邻两个数据块之间的最大等待（毫秒），0（默认）表示不限制。
     * 非 0 时超过该间隔未收到任何数据即关闭流，触发可重试的 IOException。
     */
    var streamIdleTimeoutMs: Long

    /**
     * 网络请求（含流式）的最大重试次数，不含首次请求；调用前由工作流按「偏好设置 → 网络」写入。
     * 默认 6；0 表示失败即抛出、不重试。
     */
    var maxNetworkRetries: Int

    /**
     * 单轮补全。[tools] 会以提供商的 function-calling 格式真正发给模型，
     * 模型若决定调用工具，结果会出现在返回的 [AIResponse.toolCalls] 中。
     * [reasoningEffort] 为思考强度（"low"/"medium"/"high"），仅 OpenAI 系生效；
     * Anthropic/Gemini 与不支持该参数的模型忽略。
     *
     * [cacheTail]：是否允许在**消息尾部**打缓存断点（目前只有 Anthropic 有尾部断点）。
     * 一次性调用（压缩摘要、折叠前记忆抽取）传 false：它们的请求不会被后续请求复用，
     * 写入的缓存永远读不回来，只会白付一次 1.25× 的写入价。
     * 默认 true 保持主对话的既有行为（主对话的尾部断点打在本轮用户提问上，是能命中的）；
     * system 与 tools 上的断点不受它影响。
     */
    suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool> = emptyList(),
        reasoningEffort: String? = null,
        cacheTail: Boolean = true
    ): AIResponse

    /**
     * 流式单轮补全：以 SSE 逐字接收模型回复。文字以 [AIStreamChunk.TextDelta] 增量推送，
     * 本轮结束时以 [AIStreamChunk.Final] 给出聚合后的完整 [AIResponse]（含工具调用）。
     * 工具调用的 function-calling 语义与 [complete] 一致。
     * [reasoningEffort] 同 [complete]。
     */
    fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool> = emptyList(),
        reasoningEffort: String? = null
    ): Flow<AIStreamChunk>
}

private val VERSION_SEGMENT_REGEX = Regex("""^v\d+.*$""", RegexOption.IGNORE_CASE)

/**
 * 把提供商自定义请求头中的占位符替换为运行时值后返回最终待写出的 Header 表。
 *
 * 静态值：
 * - `{{SESSION_ID}}`：当前会话 id，无会话时为空串
 * - `{{API_KEY}}`：本次实际取用的 Key
 *
 * 动态生成（每次调用重新生成，同一请求内多个头共用一个值）：
 * - `{{UUID}}`：随机 UUID v4（如 `x-client-request-id`）
 * - `{{UUID_HEX}}`：去横线的 UUID（32 位十六进制）
 * - `{{TIMESTAMP}}`：Unix 毫秒
 * - `{{ISO8601}}`：UTC ISO-8601 时间
 * - `{{SESSION_UUID}}`：由会话 id 稳定派生的 UUID（同一会话固定，无会话时随机）
 * - `{{RANDOM_8}}` / `{{RANDOM_16}}`：小写十六进制随机串
 *
 * 空 Header 名在保存侧已被清洗，这里再防御性跳过一次。
 */
fun resolveCustomHeaders(
    customHeaders: Map<String, String>,
    sessionId: String?,
    apiKey: String
): Map<String, String> {
    if (customHeaders.isEmpty()) return emptyMap()
    // 同一请求内复用：`x-client-request-id` 与 `x-codex-turn-metadata` 这类字段
    // 若各自随机，服务端会发现同一次请求里两个 id 对不上。
    val requestUuid by lazy { UUID.randomUUID() }
    val timestamp by lazy { System.currentTimeMillis() }
    val sessionUuid by lazy {
        val sid = sessionId
        if (sid.isNullOrBlank()) UUID.randomUUID()
        else UUID.nameUUIDFromBytes(sid.toByteArray(Charsets.UTF_8))
    }
    return customHeaders
        .filterKeys { it.isNotBlank() }
        .mapValues { (_, raw) ->
            // 先换长名（SESSION_UUID 包含 SESSION 前缀），避免前缀相同时被误替。
            raw.replace("{{SESSION_UUID}}", sessionUuid.toString())
                .replace("{{SESSION_ID}}", sessionId ?: "")
                .replace("{{API_KEY}}", apiKey)
                .replace("{{UUID_HEX}}", requestUuid.toString().replace("-", ""))
                .replace("{{UUID}}", requestUuid.toString())
                .replace("{{TIMESTAMP}}", timestamp.toString())
                .replace("{{ISO8601}}", iso8601(timestamp))
                .replace("{{RANDOM_16}}", randomHex(16))
                .replace("{{RANDOM_8}}", randomHex(8))
        }
}

/** UTC ISO-8601，形如 `2026-11-15T19:30:00.000Z`。 */
private fun iso8601(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).toString()

/** 小写十六进制随机串。 */
private fun randomHex(bytes: Int): String {
    val buffer = ByteArray(bytes)
    SecureRandom().nextBytes(buffer)
    return buffer.joinToString("") { "%02x".format(it) }
}

/** 官方给出推荐采样温度、填别的值会明显掉效果的 Gemini 世代；其余 Gemini 不发温度。 */
private val GEMINI_MODELS_WITH_SAMPLING_DEFAULTS = listOf(
    Regex("""gemini-2[.-]5([.-]|$)"""),
    Regex("""gemini-3-(flash|pro)([.-]|$)"""),
    Regex("""gemini-3[.-]1([.-]|$)"""),
    Regex("""gemini-3[.-]5-flash(?!-lite)([.-]|$)""")
)

/**
 * 部分模型的采样温度被服务端钉死在某个值上（或官方明确要求用该值），这里按模型 id 给出它。
 * 表外模型返回 null，即请求不带 temperature、用服务端默认值。
 * 仅在模型元数据允许自定义温度时才取用本表：元数据说不允许的（kimi-k3、gpt-5 系等）一律不发。
 */
fun fixedTemperature(modelId: String): Float? {
    val id = modelId.lowercase()
    return when {
        id.contains("glm-4.6") || id.contains("glm-4.7") -> 1.0f
        id.contains("minimax-m2") -> 1.0f
        id.contains("gemini") ->
            if (GEMINI_MODELS_WITH_SAMPLING_DEFAULTS.any { it.containsMatchIn(id) }) 1.0f else null
        // Kimi K2 的思考型（k2-thinking / k2.5 / k2.6 …）固定 1.0，非思考的 K2 固定 0.6。
        id.contains("kimi-k2") ->
            if (listOf("thinking", "k2.", "k2p", "k2-5").any { id.contains(it) }) 1.0f else 0.6f
        else -> null
    }
}

/**
 * Builds an absolute request URL from a user-configured base URL and an API path
 * such as "v1/chat/completions". Tolerates trailing slashes and a base URL that
 * already ends with a version segment (e.g. "https://host/v1", "https://host/api/v3", "https://host/v1beta")
 * so it isn't duplicated or conflicted with "v1/".
 *
 * 边界说明（规则 2 的「base 版本优先」假设）：当 base 末尾是版本段、且待拼路径也以版本段开头时，
 * 直接丢弃路径的版本段、以 base 的版本为准。这对项目支持的全部 base 形态都是正确的——
 * 唯一 base 末尾带版本段的内置源是智谱（`https://open.bigmodel.cn/api/paas/v4`，其真实端点是
 * `.../v4/chat/completions`），此时把 OpenAI 默认路径的 `v1` 换成 base 的 `v4` 恰是所需。
 * 其余内置源（OpenAI/Anthropic/Gemini/DeepSeek 等）base 均不含版本段，走末尾拼接分支。
 * 若未来出现「base 与 path 版本段不同、且应以 path 版本为准」的源，需在此改写成
 * 相等才去重、不等则直接拼接，而不是无条件丢弃 path 版本段。
 */
/**
 * 上报一次 Key 失败并切到下一个可用 Key。返回 null 表示 [keySwitcher] 未注入、判定为非 Key 故障、
 * 或没有可切换的候选；切换成功时改写 [AIProvider.apiKey] 并把新 Key 并入 [triedKeys]。
 */
suspend fun AIProvider.switchKeyOnFailure(error: Throwable, triedKeys: MutableSet<String>): KeySwitchOutcome? {
    val switcher = keySwitcher ?: return null
    val outcome = switcher(error, apiKey, triedKeys) ?: return null
    apiKey = outcome.newKey
    triedKeys += outcome.newKey
    return outcome
}

fun joinUrl(baseUrl: String, path: String): String {
    val base = baseUrl.trim().trimEnd('/')
    val cleanPath = path.trimStart('/')
    
    val lastSegment = base.substringAfterLast('/', "")
    
    // 1. 如果 base 末尾与 path 开头是完全相同的 segment（如 /v1 与 v1/chat），去重
    if (lastSegment.isNotEmpty() && cleanPath.startsWith("$lastSegment/", ignoreCase = true)) {
        return "$base/${cleanPath.substring(lastSegment.length + 1)}"
    }
    
    // 2. 如果 base 末尾已经是版本号（如 /v3, /v2, /v1beta 等），且待拼路径也以版本段开头（如 v1/chat, v1/models）
    if (lastSegment.matches(VERSION_SEGMENT_REGEX)) {
        val pathFirstSegment = cleanPath.substringBefore('/')
        if (pathFirstSegment.matches(VERSION_SEGMENT_REGEX)) {
            val remainingPath = cleanPath.substringAfter('/', "")
            return if (remainingPath.isNotEmpty()) "$base/$remainingPath" else base
        }
    }
    
    return "$base/$cleanPath"
}
