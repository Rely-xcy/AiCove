package com.aicove.feature.plugin.runtime

import com.aicove.core.plugin.PermissionReviewDecision
import com.aicove.core.plugin.PermissionReviewHookResult
import com.aicove.core.util.FileLogger
import com.aicove.feature.plugin.data.PluginRecord
import com.aicove.feature.plugin.domain.InstalledPlugin
import com.aicove.feature.plugin.domain.PluginContent
import com.aicove.feature.plugin.domain.PluginHook
import com.aicove.feature.plugin.domain.PluginHookEvents
import com.aicove.feature.plugin.domain.PluginHookModes
import com.aicove.feature.plugin.domain.PluginManager
import com.aicove.feature.plugin.domain.PluginManifest
import com.aicove.feature.plugin.domain.PluginRuntime
import com.aicove.feature.plugin.domain.PluginStatus
import com.aicove.feature.plugin.overlay.AppForegroundMonitor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class PluginHookDispatcherTest {
    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } returns Unit
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test
    fun allowThenDeny_returnsDenyAndInvokesBothHooks() = runTest {
        val outcome = review(
            """{"decision":"allow","reason":"first approval"}""",
            """{"decision":"deny","reason":"blocked by second reviewer"}"""
        )

        assertEquals(PermissionReviewDecision.DENY, outcome.result.decision)
        assertEquals("blocked by second reviewer", outcome.result.reason)
        assertEquals(listOf("review-1", "review-2"), outcome.invocations)
    }

    @Test
    fun denyThenAllow_returnsDenyWithoutInvokingLaterHook() = runTest {
        val outcome = review(
            """{"decision":"deny","reason":"blocked by first reviewer"}""",
            """{"decision":"allow"}"""
        )

        assertEquals(PermissionReviewDecision.DENY, outcome.result.decision)
        assertEquals("blocked by first reviewer", outcome.result.reason)
        assertEquals(listOf("review-1"), outcome.invocations)
    }

    @Test
    fun allowThenPass_returnsStagedAllow() = runTest {
        val outcome = review(
            """{"decision":"allow","reason":"approved"}""",
            """{"decision":"pass"}"""
        )

        assertEquals(PermissionReviewDecision.ALLOW, outcome.result.decision)
        assertEquals("approved", outcome.result.reason)
        assertEquals(listOf("review-1", "review-2"), outcome.invocations)
    }

    @Test
    fun allPass_returnsPass() = runTest {
        val outcome = review(
            """{"decision":"pass"}""",
            """{"decision":"pass"}"""
        )

        assertEquals(PermissionReviewDecision.PASS, outcome.result.decision)
        assertEquals(listOf("review-1", "review-2"), outcome.invocations)
    }

    @Test
    fun stagedAllowThenTotalDeadlineExpires_returnsPass() = runTest {
        val outcome = review(
            """{"decision":"allow","reason":"staged"}""",
            """{"decision":"pass"}"""
        ) { dispatcher ->
            val ticks = longArrayOf(0L, 0L, 0L, TOTAL_REVIEW_TIMEOUT_MS)
            var tick = 0
            setReviewClock(dispatcher) { ticks.getOrElse(tick++) { ticks.last() } }
        }

        assertEquals(PermissionReviewDecision.PASS, outcome.result.decision)
        assertEquals(listOf("review-1"), outcome.invocations)
    }

    @Test
    fun stagedAllowThenInvalidResponse_returnsPass() = runTest {
        val outcome = review(
            """{"decision":"allow","reason":"staged"}""",
            """{"decision":"unsupported"}"""
        )

        assertEquals(PermissionReviewDecision.PASS, outcome.result.decision)
        assertEquals(listOf("review-1", "review-2"), outcome.invocations)
    }

    @Test
    fun allowThenMalformedThenDeny_returnsDeny() = runTest {
        val outcome = review(
            """{"decision":"allow","reason":"staged"}""",
            """{"decision":"unsupported"}""",
            """{"decision":"deny","reason":"blocked by third reviewer"}"""
        )

        assertEquals(PermissionReviewDecision.DENY, outcome.result.decision)
        assertEquals("blocked by third reviewer", outcome.result.reason)
        assertEquals(listOf("review-1", "review-2", "review-3"), outcome.invocations)
    }

    @Test
    fun allowThenMalformedThenPass_returnsPass() = runTest {
        val outcome = review(
            """{"decision":"allow","reason":"staged"}""",
            """{"decision":"unsupported"}""",
            """{"decision":"pass"}"""
        )

        assertEquals(PermissionReviewDecision.PASS, outcome.result.decision)
        assertEquals(listOf("review-1", "review-2", "review-3"), outcome.invocations)
    }

    @Test
    fun allowThenHookExceptionThenDeny_returnsDeny() = runTest {
        val outcome = review(
            """{"decision":"allow","reason":"staged"}""",
            """{"decision":"pass"}""",
            """{"decision":"deny","reason":"blocked after failed review"}""",
            failureAt = 1
        )

        assertEquals(PermissionReviewDecision.DENY, outcome.result.decision)
        assertEquals("blocked after failed review", outcome.result.reason)
        assertEquals(listOf("review-1", "review-2", "review-3"), outcome.invocations)
    }

    @Test
    fun stagedAllowThenHookException_returnsPass() = runTest {
        val outcome = review(
            """{"decision":"allow","reason":"staged"}""",
            """{"decision":"pass"}""",
            failureAt = 1
        )

        assertEquals(PermissionReviewDecision.PASS, outcome.result.decision)
        assertEquals(listOf("review-1", "review-2"), outcome.invocations)
    }

    private suspend fun review(
        vararg responses: String,
        failureAt: Int? = null,
        configure: (PluginHookDispatcher) -> Unit = {}
    ): ReviewOutcome {
        val runtimeManager = mockk<PluginRuntimeManager>()
        val calls = mutableListOf<String>()
        val plugins = responses.mapIndexed { index, _ ->
            val pluginId = "review-${index + 1}"
            val runtime = mockk<PluginRuntime>(relaxed = true)
            val hook = PluginHook(
                pluginId = pluginId,
                localId = "permission",
                event = PluginHookEvents.AGENT_PERMISSION_REVIEW,
                handler = "review-${index + 1}",
                runtime = runtime,
                mode = PluginHookModes.REVIEW
            )
            val plugin = InstalledPlugin(
                record = PluginRecord(
                    id = pluginId,
                    version = "1.0.0",
                    enabled = true,
                    installedAt = 1L,
                    origin = "local",
                    archiveSha256 = "archive",
                    manifestSha256 = "manifest"
                ),
                status = PluginStatus.OK,
                manifest = mockk<PluginManifest>(relaxed = true),
                content = PluginContent(hooks = listOf(hook))
            )
            coEvery {
                runtimeManager.invoke(
                    pluginId = pluginId,
                    version = "1.0.0",
                    runtime = runtime,
                    handler = hook.handler,
                    args = any(),
                    method = "hook.invoke",
                    timeoutMs = any()
                )
            } coAnswers {
                calls += hook.handler
                if (index == failureAt) throw IllegalStateException("simulated hook failure")
                Json.parseToJsonElement(responses[index])
            }
            plugin
        }
        val pluginManager = mockk<PluginManager>()
        every { pluginManager.ensureLoaded() } just runs
        every { pluginManager.plugins } returns MutableStateFlow(plugins)
        val dispatcher = PluginHookDispatcher(
            pluginManager = pluginManager,
            runtime = runtimeManager,
            appForegroundMonitor = mockk<AppForegroundMonitor>(relaxed = true)
        )
        configure(dispatcher)

        val result = dispatcher.reviewPermission(
            runId = "run",
            sessionId = "session",
            mode = "DEFAULT",
            scope = "workspace",
            agentName = null,
            callId = "call",
            toolName = "Root",
            arguments = JsonObject(emptyMap())
        )
        responses.forEachIndexed { index, _ ->
            coVerify(exactly = if (index < calls.size) 1 else 0) {
                runtimeManager.invoke(
                    pluginId = "review-${index + 1}",
                    version = "1.0.0",
                    runtime = plugins[index].content.hooks.single().runtime,
                    handler = "review-${index + 1}",
                    args = any(),
                    method = "hook.invoke",
                    timeoutMs = any()
                )
            }
        }
        return ReviewOutcome(result, calls)
    }

    private fun setReviewClock(dispatcher: PluginHookDispatcher, clock: () -> Long) {
        val field = PluginHookDispatcher::class.java.getDeclaredField("reviewNowMs")
        field.isAccessible = true
        field.set(dispatcher, clock)
    }

    private data class ReviewOutcome(
        val result: PermissionReviewHookResult,
        val invocations: List<String>
    )

    private companion object {
        const val TOTAL_REVIEW_TIMEOUT_MS = 5 * 60_000L
    }
}
