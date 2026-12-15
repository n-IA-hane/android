package io.homeassistant.companion.android.calls

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Only application-scoped Telecom resources cross the platform registration boundary. */
internal fun interface NativeCallRegistration {
    suspend fun add(callbacks: NativeCallCallbacks)
}

@RequiresApi(Build.VERSION_CODES.O)
internal class AndroidCallRegistration(private val calls: CallsManager, private val attributes: CallAttributesCompat) :
    NativeCallRegistration {
    override suspend fun add(callbacks: NativeCallCallbacks) {
        calls.addCall(
            attributes,
            onAnswer = { callbacks.answer() },
            onDisconnect = { callbacks.disconnect() },
            onSetActive = {},
            onSetInactive = { throw IllegalStateException("Hold is not supported") },
        ) {
            callbacks.controlReady(this)
        }
    }
}

/** Android can keep result receivers alive after disconnect. Detach all per-call state on close. */
internal class NativeCallCallbacks(call: NativeCallState, control: CompletableDeferred<CallControlScope>) :
    AutoCloseable {
    private class Target(val call: NativeCallState, val control: CompletableDeferred<CallControlScope>)

    private val target = AtomicReference<Target?>(Target(call, control))

    fun answer() {
        target.get()?.call?.answerFrom(AnswerSource.Telecom)
    }

    fun disconnect() {
        target.get()?.call?.end?.complete(CallEnd.Telecom)
    }

    fun controlReady(control: CallControlScope) {
        target.get()?.control?.complete(control)
    }

    override fun close() {
        target.set(null)
    }
}

/**
 * Core-Telecom 1.1.0 stores the addCall coroutine context in CallSession. A platform result
 * receiver can retain that session after disconnect. Register in a separate child job so its
 * continuation ends at that job, outside the service's suspended stack. Only the sibling handling
 * media can capture the service. Both jobs remain children of the service lifetime.
 */
internal suspend fun runTelecomCall(
    call: NativeCallState,
    registration: NativeCallRegistration,
    manage: suspend (CallControlScope) -> Unit,
) = coroutineScope {
    val ready = CompletableDeferred<CallControlScope>()
    val callbacks = NativeCallCallbacks(call, ready)
    val platform = async { registration.add(callbacks) }
    val controller = launch { manage(ready.await()) }
    try {
        platform.await()
    } finally {
        callbacks.close()
        controller.cancelAndJoin()
    }
}
