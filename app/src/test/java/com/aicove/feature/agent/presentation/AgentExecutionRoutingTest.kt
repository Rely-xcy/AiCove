package com.aicove.feature.agent.presentation

import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionTargetIdentity
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentExecutionRoutingTest {

    @Test
    fun lazyRegisteredJobReservesSessionUntilItCompletes() = runTest {
        val environment = ExecutionEnvironment()
        val target = requireNotNull(
            environment.transition {
                ExecutionTargetIdentity("local:/workspace", "/workspace", ExecutionBackend.LOCAL)
            }
        )
        val routing = AgentExecutionRouting(environment)
        val first = backgroundScope.launch(start = CoroutineStart.LAZY) {}

        assertTrue(routing.register(first, "session", target, exclusiveSession = true))
        assertFalse(first.isActive)

        val duplicate = backgroundScope.launch(start = CoroutineStart.LAZY) {}
        assertFalse(routing.register(duplicate, "session", target, exclusiveSession = true))
        duplicate.cancelAndJoin()

        first.cancelAndJoin()
        val replacement = backgroundScope.launch(start = CoroutineStart.LAZY) {}
        assertTrue(routing.register(replacement, "session", target, exclusiveSession = true))
        replacement.cancelAndJoin()
    }
}
