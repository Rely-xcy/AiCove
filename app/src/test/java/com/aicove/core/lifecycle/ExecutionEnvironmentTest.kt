package com.aicove.core.lifecycle

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionEnvironmentTest {
    private val environment = ExecutionEnvironment()
    private val local = ExecutionTargetIdentity("local:one", "/work", ExecutionBackend.LOCAL)
    private val remote = ExecutionTargetIdentity("ssh:host", "/work", ExecutionBackend.SSH)

    @Test
    fun idleSwitchPublishesOnlyVerifiedTargetsAndRejectsOldEpochs() = runTest {
        assertNull(environment.current())
        assertNull(environment.activeTarget.value)
        assertFalse(environment.hasWork())
        val old = checkNotNull(environment.transition { local })
        assertNull(environment.register(old.copy(identity = local.copy(backend = ExecutionBackend.SSH))) {})
        assertNull(environment.register(old.copy(identity = local.copy(key = "local:two"))) {})
        val ssh = checkNotNull(environment.transition {
            assertNull(environment.current())
            remote
        })
        assertEquals(remote, ssh.identity)
        assertNull(environment.register(old) {})
        assertNull(environment.transition { null })
        assertNull(environment.register(ssh) {})
        val again = checkNotNull(environment.transition { local })
        assertEquals(ssh.epoch + 1, again.epoch)
        assertNull(environment.register(old) {})
        assertEquals(again, environment.current())
        assertEquals(again, environment.activeTarget.value)
    }

    @Test
    fun stopsAllBeforeWaitingForEveryExitAndRejectsLateWork() = runTest {
        val old = checkNotNull(environment.transition { local })
        val stops = mutableSetOf<Int>()
        val first = checkNotNull(environment.register(old) { stops.add(1) })
        val second = checkNotNull(environment.register(old) { stops.add(2) })
        val prepared = CompletableDeferred<Unit>()
        val closed = async(start = UNDISPATCHED) { environment.activeTarget.first { it == null } }
        assertFalse(closed.isCompleted)
        val switch = async(start = UNDISPATCHED) {
            environment.transition { prepared.complete(Unit); remote }
        }
        assertEquals(setOf(1, 2), stops)
        assertNull(closed.await())
        assertNull(environment.current())
        assertNull(environment.register(old) {})
        var entered = false
        val rejection = runCatching { environment.withTarget(old) { entered = true } }.exceptionOrNull()
        assertTrue(rejection is ExecutionTargetUnavailableException)
        assertFalse(entered)
        first.close()
        first.close()
        testScheduler.runCurrent()
        assertFalse(prepared.isCompleted)
        assertTrue(environment.hasWork())
        second.close()
        assertEquals(remote, switch.await()?.identity)
        assertFalse(environment.hasWork())
    }

    @Test
    fun withTargetWaitsForChildCleanupWithoutCancellingTheCaller() = runTest {
        val old = checkNotNull(environment.transition { local })
        val cleanup = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val caller = async(start = UNDISPATCHED) {
            val failure = runCatching {
                environment.withTarget(old) {
                    CoroutineScope(currentCoroutineContext()).launch(start = UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) { cleanup.complete(Unit); release.await() }
                        }
                    }
                    Unit
                }
            }.exceptionOrNull()
            currentCoroutineContext().ensureActive()
            failure
        }
        assertTrue(environment.hasWork())
        val switch = async(start = UNDISPATCHED) { environment.transition { remote } }
        try {
            cleanup.await()
            assertFalse(switch.isCompleted)
            assertTrue(environment.hasWork())
            assertNull(environment.current())
        } finally {
            release.complete(Unit)
        }
        assertTrue(caller.await() is CancellationException)
        assertEquals(remote, switch.await()?.identity)
        assertFalse(environment.hasWork())
    }

    @Test
    fun withTargetReleasesOnSuccessAndBlockFailure() = runTest {
        val target = checkNotNull(environment.transition { local })
        var heldThroughCompletion = false
        val result = environment.withTarget(target) {
            currentCoroutineContext().job.invokeOnCompletion { heldThroughCompletion = environment.hasWork() }
            "done"
        }
        assertEquals("done", result)
        assertTrue(heldThroughCompletion)
        assertFalse(environment.hasWork())
        val failure = runCatching { environment.withTarget(target) { error("work") } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure !is ExecutionTargetUnavailableException)
        assertEquals("work", failure?.message)
        assertFalse(environment.hasWork())
        assertEquals(target, environment.current())
    }

    @Test
    fun virtualTimeoutDoesNotDropUnresponsiveWorkOrRunPrepare() = runTest {
        val old = checkNotNull(environment.transition { local })
        var requests = 0
        val lease = checkNotNull(environment.register(old) { requests++ })
        var prepared = false
        val failure = runCatching { environment.transition { prepared = true; remote } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure !is CancellationException)
        assertEquals(1, requests)
        assertFalse(prepared)
        assertTrue(environment.hasWork())
        assertNull(environment.current())
        val retry = async(start = UNDISPATCHED) { environment.transition { remote } }
        assertEquals(2, requests)
        assertFalse(retry.isCompleted)
        lease.close()
        assertEquals(old.epoch + 1, retry.await()?.epoch)
    }

    @Test
    fun throwingStopStillNotifiesOtherHandlesAndNeverRunsPrepare() = runTest {
        val old = checkNotNull(environment.transition { local })
        lateinit var first: ExecutionLease
        lateinit var second: ExecutionLease
        first = checkNotNull(environment.register(old) { first.close(); throw IllegalArgumentException("stop") })
        second = checkNotNull(environment.register(old) { second.close() })
        var prepared = false
        val failure = runCatching { environment.transition { prepared = true; remote } }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertFalse(prepared)
        assertNull(environment.current())
        assertFalse(environment.hasWork())
        assertEquals(old.epoch + 1, environment.transition { remote }?.epoch)
    }

    @Test
    fun cancellingDrainKeepsAdmissionClosedAndReleasesTransitionMutex() = runTest {
        val old = checkNotNull(environment.transition { local })
        val stopped = CompletableDeferred<Unit>()
        val lease = checkNotNull(environment.register(old) { stopped.complete(Unit) })
        var prepared = false
        val switching = launch(start = UNDISPATCHED) { environment.transition { prepared = true; remote } }
        stopped.await()
        switching.cancelAndJoin()
        assertFalse(prepared)
        assertTrue(environment.hasWork())
        assertNull(environment.current())
        assertNull(environment.register(old) {})
        lease.close()
        assertEquals(old.epoch + 1, environment.transition { remote }?.epoch)
    }

    @Test
    fun failedOrCancelledPrepareCannotPublishOrOverlapNextPrepare() = runTest {
        val old = checkNotNull(environment.transition { local })
        val failure = runCatching { environment.transition { throw IllegalArgumentException("backend") } }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertNull(environment.current())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelled = launch(start = UNDISPATCHED) {
            environment.transition {
                withContext(NonCancellable) { entered.complete(Unit); release.await() }
                remote
            }
        }
        entered.await()
        val queued = launch(start = UNDISPATCHED) { environment.transition { error("cancelled waiter entered prepare") } }
        queued.cancelAndJoin()
        cancelled.cancel()
        var nextPrepared = false
        val next = async(start = UNDISPATCHED) { environment.transition { nextPrepared = true; local } }
        try {
            assertFalse(nextPrepared)
            assertNull(environment.current())
        } finally {
            release.complete(Unit)
        }
        cancelled.join()
        assertEquals(old.epoch + 1, next.await()?.epoch)
        assertTrue(nextPrepared)
        assertEquals(local, environment.current()?.identity)
    }
}
