package io.homeassistant.companion.android.calls

import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import io.homeassistant.companion.android.webrtc.core.signaling.IceCandidateInit
import io.homeassistant.companion.android.webrtc.core.signaling.RtcClientConfig
import io.homeassistant.companion.android.webrtc.core.signaling.RtcIceServer
import io.homeassistant.companion.android.webrtc.core.signaling.SignalingClient
import io.homeassistant.companion.android.webrtc.core.signaling.SignalingEvent
import io.homeassistant.companion.android.webrtc.core.signaling.SignalingResult
import io.homeassistant.companion.android.webrtc.core.signaling.WebRtcSessionId
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

private val ICE_LOOKUP_TIMEOUT = 2.seconds

/** One audio negotiation per accepted invitation. Do not retry a stale call as a camera stream. */
internal class NativeCallSignalingClient(
    private val invitation: NativeCallInvitation,
    private val repository: NativeCallRepository,
) : SignalingClient {
    private val opened = AtomicBoolean()
    private val id = WebRtcSessionId(invitation.callId)

    override suspend fun getClientConfig(): SignalingResult.Success<RtcClientConfig> {
        // A server may support direct audio without an ICE configuration.
        val servers = try {
            withTimeoutOrNull(ICE_LOOKUP_TIMEOUT) { repository.iceServers() }.orEmpty()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Timber.w("WebRTC server lookup unavailable, trying direct call audio")
            emptyList()
        }
        val ice = servers.mapNotNull { server ->
            val urls = server.urls.filter {
                it.startsWith("stun:") || it.startsWith("turn:") || it.startsWith("turns:")
            }
            if (urls.isEmpty()) null else RtcIceServer(urls, server.username, server.credential)
        }
        return SignalingResult.Success(RtcClientConfig(iceServers = ice))
    }

    override fun openSession(offerSdp: String): Flow<SignalingEvent> = flow {
        if (!opened.compareAndSet(false, true)) {
            emit(SignalingEvent.Error("call_already_negotiated", null))
            return@flow
        }
        val sdp = try {
            repository.offer(invitation, offerSdp)
        } catch (error: IOException) {
            Timber.w("Call provider rejected the WebRTC offer (%s)", error.javaClass.simpleName)
            emit(SignalingEvent.Error("call_offer_failed", null))
            return@flow
        }
        // The answer includes all remote candidates. Session releases buffered local candidates.
        emit(SignalingEvent.Answer(sdp))
        emit(SignalingEvent.Session(id))
        awaitCancellation()
    }

    override suspend fun sendCandidate(sessionId: WebRtcSessionId, candidate: IceCandidateInit): Boolean {
        if (sessionId != id || !opened.get()) return false
        return try {
            repository.candidate(invitation, candidate.candidate, candidate.sdpMid, candidate.sdpMLineIndex)
            true
        } catch (error: IOException) {
            Timber.w("Call provider rejected an ICE candidate (%s)", error.javaClass.simpleName)
            false
        }
    }
}
