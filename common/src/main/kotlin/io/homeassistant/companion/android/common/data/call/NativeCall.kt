package io.homeassistant.companion.android.common.data.call

import java.io.IOException
import kotlin.time.ComparableTimeMark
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
internal const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
private const val RECENT_INVITATIONS = 256
private const val MAX_MESSAGE_LENGTH = 4096
private const val MAX_CALLER_LENGTH = 256

/** One server registration and one opaque invitation, scoped to the negotiated binding. */
data class NativeCallInvitation(val serverId: Int, val callId: String, val bindingId: String)

/** A live caller and a local monotonic deadline anchored to the start of the authenticated get. */
data class NativeCallDescription(val caller: String, val deadline: ComparableTimeMark)

/** Final outcome shared by authenticated end events and late answer replies. */
sealed interface NativeCallEndReason {
    data object AnsweredElsewhere : NativeCallEndReason
    data object DeclinedElsewhere : NativeCallEndReason
    data object Timeout : NativeCallEndReason
    data object Cancelled : NativeCallEndReason
    data object Failed : NativeCallEndReason
    data object Declined : NativeCallEndReason
    data object Busy : NativeCallEndReason
    data object Hangup : NativeCallEndReason
    data object Revoked : NativeCallEndReason
    data object Unknown : NativeCallEndReason
}

private fun JsonObject.endReason() = when (string("reason")) {
    "answered_elsewhere" -> NativeCallEndReason.AnsweredElsewhere
    "declined_elsewhere" -> NativeCallEndReason.DeclinedElsewhere
    "timeout", "expired" -> NativeCallEndReason.Timeout
    "cancelled" -> NativeCallEndReason.Cancelled
    "failed" -> NativeCallEndReason.Failed
    "declined" -> NativeCallEndReason.Declined
    "busy" -> NativeCallEndReason.Busy
    "hangup" -> NativeCallEndReason.Hangup
    "revoked" -> NativeCallEndReason.Revoked
    else -> NativeCallEndReason.Unknown
}

/** Only a successful reservation permits media negotiation. */
sealed interface NativeCallAnswer {
    data object Reserved : NativeCallAnswer
    data class Ended(val reason: NativeCallEndReason) : NativeCallAnswer
}

internal fun JsonObject.answerResult(invitation: NativeCallInvitation): NativeCallAnswer = when {
    matches(invitation, "connecting") -> NativeCallAnswer.Reserved
    string("state") == "ended" && ("invitation_id" !in this || string("invitation_id") == invitation.callId) ->
        NativeCallAnswer.Ended(endReason())
    else -> throw IOException("Invalid call reservation")
}

/** Events from one authenticated server and one negotiated subscription. */
sealed interface NativeCallEvent {
    data class Bound(val serverId: Int, val registrationKey: String?, val bindingDigest: String) : NativeCallEvent
    data class Start(val invitation: NativeCallInvitation, val expiresAtMs: Long) : NativeCallEvent
    data class End(
        val invitation: NativeCallInvitation,
        val reason: NativeCallEndReason = NativeCallEndReason.Unknown,
    ) : NativeCallEvent
    data class Notification(val message: String) : NativeCallEvent
}

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

internal fun negotiated(result: JsonElement?): Boolean {
    val data = result as? JsonObject ?: return false
    val capabilities = (data["capabilities"] as? JsonArray).orEmpty()
    return data["version"] == JsonPrimitive(VERSION) && CAPABILITIES.all { JsonPrimitive(it) in capabilities }
}

private fun JsonObject.isBoundTo(binding: String): Boolean {
    val matchesVersion = "version" !in this || get("version") == JsonPrimitive(VERSION)
    val matchesBinding = "binding_id" !in this || string("binding_id") == binding
    return matchesVersion && matchesBinding
}

/** A terminal event wins over a late or duplicate start, even if the invitation never rang locally. */
internal class NativeCallEvents(private val serverId: Int, private val registrationKey: String? = null) {
    private var bindingId: String? = null
    private val recent = linkedMapOf<String, Boolean>()

    fun receive(event: JsonObject): NativeCallEvent? {
        val binding = bindingId
        val type = event.string("type")
        return when {
            type == "hello" -> {
                bindingId = event.string("binding_id")?.takeIf { UUID.matches(it) && negotiated(event) }
                bindingId?.let { NativeCallEvent.Bound(serverId, registrationKey, bindingDigest(it)) }
            }
            binding == null || !event.isBoundTo(binding) -> null
            type == "notification" -> event.string("message")
                ?.takeIf { it.isNotBlank() && it.length <= MAX_MESSAGE_LENGTH }
                ?.let { NativeCallEvent.Notification(it) }
            type == "call" -> call(event, binding)
            else -> null
        }
    }

    private fun call(event: JsonObject, binding: String): NativeCallEvent? {
        val id = event.string("invitation_id")?.takeIf(UUID::matches) ?: return null
        val invitation = NativeCallInvitation(serverId, id, binding)
        val result = when (event.string("kind")) {
            "end" -> if (recent[id] != false) NativeCallEvent.End(invitation, event.endReason()) else null
            // Validate the wire timestamp only. The server and phone clocks can differ in either direction.
            "start" -> event.number("expires_at_ms")
                ?.takeIf { id !in recent && it in 1..MAX_SAFE_INTEGER }
                ?.let { NativeCallEvent.Start(invitation, it) }
            else -> null
        }
        if (result != null) {
            recent[id] = result is NativeCallEvent.Start
            if (recent.size > RECENT_INVITATIONS) recent.remove(recent.keys.first())
        }
        return result
    }
}

internal fun JsonObject.matches(invitation: NativeCallInvitation, state: String): Boolean =
    string("invitation_id") == invitation.callId && string("state") == state

internal fun NativeCallEvent.Start.description(
    result: JsonObject,
    requestedAt: ComparableTimeMark,
): NativeCallDescription? {
    if (!result.matches(invitation, "ringing")) return null
    val caller = result.string("caller")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_CALLER_LENGTH }
    val remainingMs = (result.number("remaining_ms") ?: 0L).coerceIn(0L, MAX_RING.inWholeMilliseconds)
    // Debit the whole round trip. A delayed reply cannot revive a call or extend its deadline.
    val deadline = requestedAt + remainingMs.milliseconds
    return if (caller != null && !deadline.hasPassedNow()) NativeCallDescription(caller, deadline) else null
}
