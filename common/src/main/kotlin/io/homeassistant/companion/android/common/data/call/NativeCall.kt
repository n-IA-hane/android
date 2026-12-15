package io.homeassistant.companion.android.common.data.call

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

internal const val VERSION = 1
internal val CAPABILITIES = listOf("notify", "calls.audio")
private val UUID = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
private val MAX_RING = 90.seconds
private const val RECENT_INVITATIONS = 256
private const val MAX_MESSAGE_LENGTH = 4096
private const val MAX_CALLER_LENGTH = 256

/** One server registration and one opaque invitation, scoped to the negotiated binding. */
data class NativeCallInvitation(val serverId: Int, val callId: String, val bindingId: String)

/** Only the server's live response to get can supply the caller and remaining ring time. */
data class NativeCallDescription(val caller: String, val remaining: Duration)

/** Events from one authenticated server and one negotiated subscription. */
sealed interface NativeCallEvent {
    data class Start(val invitation: NativeCallInvitation, val expiresAtMs: Long) : NativeCallEvent
    data class End(val invitation: NativeCallInvitation) : NativeCallEvent
    data class Notification(val message: String) : NativeCallEvent
}

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

internal fun negotiated(result: JsonElement?): Boolean {
    val data = result as? JsonObject ?: return false
    val capabilities = data["capabilities"] as? JsonArray ?: return false
    return data["version"] == JsonPrimitive(VERSION) && CAPABILITIES.all { JsonPrimitive(it) in capabilities }
}

/** A terminal event wins over a late or duplicate start, even if the invitation never rang locally. */
internal class NativeCallEvents(private val serverId: Int) {
    private var bindingId: String? = null
    private val recent = linkedMapOf<String, Boolean>()

    fun receive(event: JsonObject, nowMs: Long): NativeCallEvent? {
        val type = event.string("type")
        if (type == "hello") {
            bindingId = event.string("binding_id")?.takeIf { UUID.matches(it) && negotiated(event) }
            return null
        }
        val binding = bindingId ?: return null
        if ("binding_id" in event && event.string("binding_id") != binding) return null
        if ("version" in event && event["version"] != JsonPrimitive(VERSION)) return null
        if (type == "notification") {
            return event.string("message")?.takeIf { it.isNotBlank() && it.length <= MAX_MESSAGE_LENGTH }
                ?.let { NativeCallEvent.Notification(it) }
        }
        if (type != "call") return null
        val id = event.string("invitation_id")?.takeIf(UUID::matches) ?: return null
        val invitation = NativeCallInvitation(serverId, id, binding)
        val result = when (event.string("kind")) {
            "end" -> if (recent[id] != false) NativeCallEvent.End(invitation) else null
            "start" -> {
                if (id in recent) return null
                val expiry = event.number("expires_at_ms") ?: return null
                if (expiry <= nowMs || (expiry - nowMs).milliseconds > MAX_RING) return null
                NativeCallEvent.Start(invitation, expiry)
            }
            else -> null
        } ?: return null
        recent[id] = result is NativeCallEvent.Start
        if (recent.size > RECENT_INVITATIONS) recent.remove(recent.keys.first())
        return result
    }
}

internal fun NativeCallEvent.Start.description(result: JsonObject, nowMs: Long): NativeCallDescription? {
    if (result.string("invitation_id") != invitation.callId || result.string("state") != "ringing") return null
    val caller = result.string("caller")?.trim()?.takeIf { it.isNotBlank() && it.length <= MAX_CALLER_LENGTH }
        ?: return null
    val remaining = result.number("remaining_ms") ?: return null
    if (remaining <= 0 || expiresAtMs <= nowMs) return null
    return NativeCallDescription(caller, minOf(remaining.milliseconds, (expiresAtMs - nowMs).milliseconds, MAX_RING))
}
