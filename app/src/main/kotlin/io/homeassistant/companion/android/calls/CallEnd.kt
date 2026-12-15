package io.homeassistant.companion.android.calls

import android.telecom.DisconnectCause
import io.homeassistant.companion.android.common.data.call.NativeCallAnswer
import io.homeassistant.companion.android.common.data.call.NativeCallEndReason
import kotlinx.coroutines.CompletableDeferred

internal sealed interface CallEnd {
    data object Local : CallEnd
    data class Remote(val reason: NativeCallEndReason = NativeCallEndReason.Unknown) : CallEnd
    data object Telecom : CallEnd
    data object Missed : CallEnd
    data object Failed : CallEnd
}

/** An end event can arrive before the reply to the answer request. The first terminal outcome wins. */
internal fun CompletableDeferred<CallEnd>.acceptReservation(result: NativeCallAnswer): Boolean = when (result) {
    NativeCallAnswer.Reserved -> !isCompleted
    is NativeCallAnswer.Ended -> {
        complete(CallEnd.Remote(result.reason))
        false
    }
}

// CallControlScope does not accept ANSWERED_ELSEWHERE or BUSY. AndroidX maps ERROR
// to LOCAL on transactional Telecom implementations before API 38.
internal fun CallEnd.toDisconnectCause() = when (this) {
    CallEnd.Local, CallEnd.Telecom, CallEnd.Failed -> DisconnectCause.LOCAL
    CallEnd.Missed -> DisconnectCause.MISSED
    is CallEnd.Remote -> when (reason) {
        NativeCallEndReason.Timeout -> DisconnectCause.MISSED
        NativeCallEndReason.Declined, NativeCallEndReason.DeclinedElsewhere -> DisconnectCause.REJECTED
        NativeCallEndReason.Failed -> DisconnectCause.ERROR
        NativeCallEndReason.AnsweredElsewhere, NativeCallEndReason.Cancelled, NativeCallEndReason.Hangup,
        NativeCallEndReason.Busy, NativeCallEndReason.Revoked, NativeCallEndReason.Unknown,
        -> DisconnectCause.REMOTE
    }
}
