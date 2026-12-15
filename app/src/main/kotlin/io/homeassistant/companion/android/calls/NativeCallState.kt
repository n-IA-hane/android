package io.homeassistant.companion.android.calls

import io.homeassistant.companion.android.common.data.call.NativeCallDescription
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow

internal sealed interface NativeCallPhase {
    data object Ringing : NativeCallPhase
    data object Connecting : NativeCallPhase
    data object Active : NativeCallPhase
}

internal sealed interface AnswerSource {
    data object Telecom : AnswerSource
    data object Notification : AnswerSource
}

internal sealed interface CallEnd {
    data object Local : CallEnd
    data object Remote : CallEnd
    data object Telecom : CallEnd
    data object Missed : CallEnd
    data object Failed : CallEnd
}

internal data class NativeCallRoute(val id: String, val name: CharSequence)

/** A single-use mailbox. Stale intents and callbacks cannot act on a replacement call. */
internal class NativeCallState(
    val invitation: NativeCallInvitation,
    description: NativeCallDescription,
    val repository: NativeCallRepository,
) {
    // A reconnect may reissue the same invitation and binding. Old notifications must stay inert.
    val presentationId = UUID.randomUUID().toString()
    val caller = description.caller
    private val expires = TimeSource.Monotonic.markNow() + description.remaining
    val remaining get() = -expires.elapsedNow()
    val microphoneMuted = MutableStateFlow(false)
    var systemMuted: Boolean = false
        private set
    private var localMute = false
    val changeRoute = Channel<String>(Channel.CONFLATED)
    var nextRoute: NativeCallRoute? = null
    val answer = CompletableDeferred<AnswerSource>()
    val end = CompletableDeferred<CallEnd>()
    var phase: NativeCallPhase = NativeCallPhase.Ringing

    fun updateMute(local: Boolean = localMute, system: Boolean = systemMuted) {
        localMute = local
        systemMuted = system
        microphoneMuted.value = local || system
    }

    fun answerFrom(source: AnswerSource): Boolean =
        !end.isCompleted && remaining.isPositive() && answer.complete(source)
}

/** The notification handler and the Android service share a single incoming call. */
@Singleton
internal class NativeCallStateRepository @Inject constructor() {
    private val current = MutableStateFlow<NativeCallState?>(null)

    fun find(invitation: NativeCallInvitation): NativeCallState? = current.value?.takeIf { it.invitation == invitation }

    fun findPresentation(id: String?): NativeCallState? = current.value?.takeIf { it.presentationId == id }

    fun reserve(call: NativeCallState): Boolean = current.compareAndSet(null, call)

    fun disconnect(repository: NativeCallRepository) {
        current.value?.takeIf { it.repository === repository }?.end?.complete(CallEnd.Remote)
    }

    fun finish(call: NativeCallState) {
        current.compareAndSet(call, null)
    }
}
