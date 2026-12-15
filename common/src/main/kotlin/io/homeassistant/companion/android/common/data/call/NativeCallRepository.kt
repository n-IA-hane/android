package io.homeassistant.companion.android.common.data.call

import io.homeassistant.companion.android.common.data.websocket.UnknownSubscriptionException
import io.homeassistant.companion.android.common.data.websocket.WebSocketCore
import io.homeassistant.companion.android.common.data.websocket.WebSocketRequest
import io.homeassistant.companion.android.common.data.websocket.WebSocketSession
import io.homeassistant.companion.android.common.data.websocket.impl.entities.WebRtcIceServer
import io.homeassistant.companion.android.common.data.websocket.impl.entities.webRtcJsonMapper
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.retryWhen
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import timber.log.Timber

private const val DOMAIN = "companion_lab"
private val STARTUP_TIMEOUT = 30.seconds
private val REQUEST_TIMEOUT = 8.seconds
private const val MAX_SDP_LENGTH = 65536

/** One server socket owns signaling for the whole call. Commands never follow a reconnect. */
class NativeCallRepository internal constructor(
    private val core: WebSocketCore,
    private val session: WebSocketSession,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    /** Subscribe with the current mobile registration of this server. */
    fun events(): Flow<NativeCallEvent> = flow {
        val server = core.server() ?: return@flow
        val webhook = server.connection.webhookId?.takeIf(String::isNotBlank) ?: return@flow
        val request = mapOf(
            "type" to "$DOMAIN/subscribe",
            "webhook_id" to webhook,
            "versions" to listOf(VERSION),
            "capabilities" to CAPABILITIES,
        )
        val events = NativeCallEvents(server.id, server.callRegistrationKey())
        val channel = core.subscribeOn(session, request, ::negotiated)
            .retryWhen { error, attempt ->
                error is UnknownSubscriptionException && attempt == 0L && core.awaitCallSupport(session, webhook)
            }
            .catch { error ->
                if (error !is UnknownSubscriptionException) throw error
                Timber.d("Incoming calls are unavailable on this server")
            }
        emitAll(channel.mapNotNull(events::receive))
    }

    /** Recheck eligibility and expiry after the round trip, before displaying an incoming call. */
    suspend fun describe(start: NativeCallEvent.Start): NativeCallDescription? {
        val requestedAt = timeSource.markNow()
        val result = command(start.invitation, "get")
        return start.description(result, requestedAt)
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

    private suspend fun command(
        invitation: NativeCallInvitation,
        action: String,
        data: Map<String, Any> = emptyMap(),
    ): JsonObject {
        val message = mapOf(
            "type" to "$DOMAIN/call",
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

/** Wait for an integration already scheduled by Home Assistant, without polling or opening another socket. */
private suspend fun WebSocketCore.awaitCallSupport(session: WebSocketSession, webhook: String): Boolean {
    val query = mapOf("type" to "integration/wait", "domain" to DOMAIN)
    val response = sendMessage(WebSocketRequest(query, STARTUP_TIMEOUT, session))
    val result = response?.takeIf { it.success == true }?.result as? JsonObject
    return result?.get("integration_loaded") == JsonPrimitive(true) && server()?.connection?.webhookId == webhook
}
