package io.homeassistant.companion.android.common.data.call

import io.homeassistant.companion.android.common.data.websocket.WebSocketCore
import io.homeassistant.companion.android.common.data.websocket.WebSocketRequest
import io.homeassistant.companion.android.common.data.websocket.WebSocketSession
import io.homeassistant.companion.android.common.data.websocket.impl.entities.WebRtcIceServer
import io.homeassistant.companion.android.common.data.websocket.impl.entities.webRtcJsonMapper
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

private val REQUEST_TIMEOUT = 8.seconds
private const val MAX_SDP_LENGTH = 65536

/** One server socket owns signaling for the whole call. Commands never follow a reconnect. */
class NativeCallRepository internal constructor(
    private val core: WebSocketCore,
    private val session: WebSocketSession,
) {
    /** Subscribe with the current mobile registration of this server. */
    fun events(clock: Clock): Flow<NativeCallEvent> = flow {
        val server = core.server() ?: return@flow
        val webhook = server.connection.webhookId?.takeIf(String::isNotBlank) ?: return@flow
        val request = mapOf(
            "type" to "companion_lab/subscribe",
            "webhook_id" to webhook,
            "versions" to listOf(VERSION),
            "capabilities" to CAPABILITIES,
        )
        val events = NativeCallEvents(server.id)
        emitAll(
            core.subscribeOn(session, request, ::negotiated).mapNotNull {
                events.receive(it, clock.now().toEpochMilliseconds())
            },
        )
    }

    /** Recheck eligibility and expiry after the round trip, before displaying an incoming call. */
    suspend fun describe(start: NativeCallEvent.Start, clock: Clock): NativeCallDescription? {
        val result = command(start.invitation, "get")
        return start.description(result, clock.now().toEpochMilliseconds())
    }

    /** Reserve the invitation for the device that answered. */
    suspend fun answer(invitation: NativeCallInvitation): Boolean =
        command(invitation, "answer").matches(invitation, "connecting")

    /** Confirm that the server adopted this connection before enabling either audio direction. */
    suspend fun ready(invitation: NativeCallInvitation): Boolean =
        command(invitation, "ready").matches(invitation, "active")

    /** Another call already owns the device. */
    suspend fun busy(invitation: NativeCallInvitation) {
        command(invitation, "busy")
    }

    /** Release the ringing or answered invitation on this connection only. */
    suspend fun finish(invitation: NativeCallInvitation, answered: Boolean) {
        command(invitation, if (answered) "hangup" else "decline")
    }

    /** Request fresh ICE servers for one negotiation. Credentials remain in memory. */
    suspend fun iceServers(): List<WebRtcIceServer> {
        val result = request(mapOf("type" to "web_rtc/ice_servers"))
        return webRtcJsonMapper.decodeFromJsonElement(result)
    }

    /** Exchange one offer for an SDP answer containing the remote ICE candidates. */
    suspend fun offer(invitation: NativeCallInvitation, sdp: String): String {
        val result = command(invitation, "offer", mapOf("sdp" to sdp))
        return result.string("sdp")?.takeIf {
            result.string("type") == "answer" && it.isNotBlank() && it.length <= MAX_SDP_LENGTH
        } ?: throw IOException("Invalid call answer")
    }

    /** Forward a local ICE candidate in standard RTCIceCandidateInit spelling. */
    suspend fun candidate(invitation: NativeCallInvitation, candidate: String, mid: String?, index: Int?) {
        val data = buildMap {
            put("candidate", candidate)
            if (mid != null) put("sdpMid", mid)
            if (index != null) put("sdpMLineIndex", index)
        }
        command(invitation, "candidate", data)
    }

    private fun JsonObject.matches(invitation: NativeCallInvitation, state: String): Boolean =
        string("invitation_id") == invitation.callId && string("state") == state

    private suspend fun command(
        invitation: NativeCallInvitation,
        action: String,
        data: Map<String, Any> = emptyMap(),
    ): JsonObject {
        val message = mapOf(
            "type" to "companion_lab/call",
            "invitation_id" to invitation.callId,
            "action" to action,
        ) + data
        return request(message) as? JsonObject ?: throw IOException("Invalid call response")
    }

    private suspend fun request(message: Map<String, Any>): JsonElement {
        val response = core.sendMessage(WebSocketRequest(message, REQUEST_TIMEOUT, session))
        return response?.takeIf { it.success == true }?.result ?: throw IOException("Call command failed")
    }
}
