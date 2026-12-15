package io.homeassistant.companion.android.calls

import androidx.core.telecom.CallControlScope
import io.homeassistant.companion.android.common.data.call.NativeCallDescription
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativeCallTelecomTest {
    private val call = NativeCallState(
        NativeCallInvitation(3, "generation", "binding"),
        NativeCallDescription("Peer", TimeSource.Monotonic.markNow() + 60.seconds),
        mockk(),
    )

    /** Like CallsManager.addCall, retain the nested coroutine context and platform callbacks. */
    private class RetainingTelecom : NativeCallRegistration {
        val control = mockk<CallControlScope>()
        val finish = CompletableDeferred<Unit>()
        lateinit var callbacks: NativeCallCallbacks
        lateinit var registration: Job
        lateinit var retainedSession: Job

        override suspend fun add(callbacks: NativeCallCallbacks) {
            registration = currentCoroutineContext().job
            this.callbacks = callbacks
            coroutineScope {
                retainedSession = coroutineContext.job
                callbacks.controlReady(control)
                finish.await()
            }
        }
    }

    @Test
    fun `Given a retained platform receiver when a call ends then its context stops at a separate child job`() = runTest {
        val telecom = RetainingTelecom()
        var controllerFinished = false
        runTelecomCall(call, telecom) { control ->
            assertSame(telecom.control, control)
            // A plain coroutineScope around addCall keeps the caller's continuation (the service).
            // A separate async child terminates this chain even if Android retains the inner scope.
            assertTrue(telecom.registration is Deferred<*>)
            assertNotSame(currentCoroutineContext().job, telecom.registration)
            assertTrue(telecom.registration.children.any { it === telecom.retainedSession })
            try {
                telecom.callbacks.answer()
                assertEquals(AnswerSource.Telecom, call.answer.await())
                telecom.finish.complete(Unit)
                awaitCancellation()
            } finally {
                controllerFinished = true
            }
        }
        assertTrue(controllerFinished)
        assertTrue(telecom.retainedSession.isCompleted)
        assertTrue(telecom.registration.isCompleted)
        telecom.callbacks.disconnect()
        assertFalse(call.end.isCompleted)
    }

    @Test
    fun `Given service cancellation when a late answer arrives then no retained callbacks reach the call`() = runTest {
        val telecom = RetainingTelecom()
        val running = CompletableDeferred<Unit>()
        val service = launch {
            runTelecomCall(call, telecom) {
                running.complete(Unit)
                awaitCancellation()
            }
        }
        running.await()
        service.cancelAndJoin()
        assertTrue(telecom.registration.isCancelled)
        assertTrue(telecom.retainedSession.isCancelled)
        telecom.callbacks.answer()
        telecom.callbacks.disconnect()
        assertFalse(call.answer.isCompleted)
        assertFalse(call.end.isCompleted)
    }

    @Test
    fun `Given a registration closed before control is available then no media worker survives`() = runTest {
        lateinit var retained: NativeCallCallbacks
        runTelecomCall(call, NativeCallRegistration { retained = it }) {
            error("A registration without call control must not start audio")
        }
        retained.controlReady(mockk())
        retained.answer()
        assertFalse(call.answer.isCompleted)
    }
}
