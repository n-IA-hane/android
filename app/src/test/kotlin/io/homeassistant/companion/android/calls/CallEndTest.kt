package io.homeassistant.companion.android.calls

import android.telecom.DisconnectCause
import io.homeassistant.companion.android.common.data.call.NativeCallAnswer
import io.homeassistant.companion.android.common.data.call.NativeCallEndReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CallEndTest {
    @Test
    fun `Given a late answer when either channel has already ended the call then never connect or replace its cause`() = runTest {
        val end = CompletableDeferred<CallEnd>()
        val answered = NativeCallEndReason.AnsweredElsewhere
        assertFalse(end.acceptReservation(NativeCallAnswer.Ended(answered)))
        assertFalse(end.complete(CallEnd.Failed))
        assertEquals(CallEnd.Remote(answered), end.await())

        val live = CompletableDeferred<CallEnd>()
        assertTrue(live.complete(CallEnd.Remote(answered)))
        assertFalse(live.acceptReservation(NativeCallAnswer.Reserved))
        assertFalse(live.acceptReservation(NativeCallAnswer.Ended(NativeCallEndReason.Timeout)))
        assertEquals(CallEnd.Remote(answered), live.await())

        val ringing = CompletableDeferred<CallEnd>()
        assertTrue(ringing.acceptReservation(NativeCallAnswer.Reserved))
        assertFalse(ringing.isCompleted)
    }

    @Test
    fun `Given a remote end when disconnecting then only an unanswered timeout is missed`() {
        val causes = mapOf(
            NativeCallEndReason.AnsweredElsewhere to DisconnectCause.REMOTE,
            NativeCallEndReason.DeclinedElsewhere to DisconnectCause.REJECTED,
            NativeCallEndReason.Timeout to DisconnectCause.MISSED,
            NativeCallEndReason.Cancelled to DisconnectCause.REMOTE,
            NativeCallEndReason.Failed to DisconnectCause.ERROR,
            NativeCallEndReason.Declined to DisconnectCause.REJECTED,
            NativeCallEndReason.Busy to DisconnectCause.REMOTE,
            NativeCallEndReason.Hangup to DisconnectCause.REMOTE,
            NativeCallEndReason.Revoked to DisconnectCause.REMOTE,
            NativeCallEndReason.Unknown to DisconnectCause.REMOTE,
        )
        causes.forEach { (reason, cause) ->
            assertEquals(cause, CallEnd.Remote(reason).toDisconnectCause(), reason.toString())
        }
    }
}
