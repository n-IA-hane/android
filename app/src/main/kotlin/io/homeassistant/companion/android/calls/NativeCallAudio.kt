package io.homeassistant.companion.android.calls

import io.homeassistant.companion.android.webrtc.core.ConnectionState
import io.homeassistant.companion.android.webrtc.core.MediaOptions
import io.homeassistant.companion.android.webrtc.core.WebRtcSessionFactory
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private val CONNECT_TIMEOUT = 15.seconds

/** One bounded, audio-only WebRTC negotiation after the provider reserves the call. */
internal class NativeCallAudio @Inject constructor(private val factory: WebRtcSessionFactory) {
    suspend fun run(call: NativeCallState, onActive: () -> Unit) {
        val session = factory.create(
            NativeCallSignalingClient(call.invitation, call.repository),
            MediaOptions(videoIn = false, audioIn = true, audioOut = true),
        )
        try {
            coroutineScope {
                val microphone = checkNotNull(session.audioOut)
                val speaker = checkNotNull(session.audioIn)
                // Apply the media gates before start creates the native peer connection.
                microphone.setEnabled(false)
                speaker.setPlaybackEnabled(false)
                withTimeout(CONNECT_TIMEOUT) {
                    session.start()
                    val state = session.state.first {
                        it is ConnectionState.Connected ||
                            it is ConnectionState.Failed ||
                            it is ConnectionState.Reconnecting
                    }
                    check(state == ConnectionState.Connected) { "WebRTC connection failed" }
                    check(call.repository.ready(call.invitation)) { "Call was not accepted" }
                }
                check(session.state.value == ConnectionState.Connected) { "WebRTC connection ended" }
                if (call.end.isCompleted) return@coroutineScope
                onActive()
                speaker.setPlaybackEnabled(true)
                val muteObserver = launch(start = CoroutineStart.UNDISPATCHED) {
                    call.microphoneMuted.collect { microphone.setEnabled(!it && !call.end.isCompleted) }
                }
                session.state.first { it != ConnectionState.Connected }
                muteObserver.cancel()
            }
        } finally {
            withContext(NonCancellable) { session.release() }
        }
    }
}
