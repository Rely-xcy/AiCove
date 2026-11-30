package com.aicove.feature.agent.domain.session

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentRunStateStoreTest {
    @Test
    fun coldStartRecoveryRunsOnlyOnceAcrossViewModelRecreation() = runBlocking {
        val store = AgentRunStateStore()
        var cleanups = 0

        (1..2).map {
            async {
                store.recoverColdStartOnce {
                    cleanups++
                    delay(10)
                }
            }
        }.awaitAll()

        assertEquals(1, cleanups)
    }

    @Test
    fun failedColdStartRecoveryCanBeRetried() = runBlocking {
        val store = AgentRunStateStore()
        var attempts = 0

        try {
            store.recoverColdStartOnce {
                attempts++
                error("recovery failed")
            }
        } catch (_: IllegalStateException) {
            Unit
        }
        store.recoverColdStartOnce { attempts++ }

        assertEquals(2, attempts)
    }
}
