package io.homeassistant.companion.android.common.data.call

import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The same public protocol vectors are consumed by the server, relay and mobile clients. */
class NativeCallEventsTest {
    private val vectors = requireNotNull(javaClass.getResource("/companion_lab/vectors.json")).readText()
        .let { Json.parseToJsonElement(it).jsonObject }
    private val start = vectors.getValue("start").jsonObject
    private val hello = vectors.getValue("hello").jsonObject
    private val events = NativeCallEvents(1)

    @Test
    fun `Given terminal replies and live ends when the reason matches then suppress ringing and preserve the reason`() {
        val reasons = mapOf(
            "answered_elsewhere" to NativeCallEndReason.AnsweredElsewhere,
            "declined_elsewhere" to NativeCallEndReason.DeclinedElsewhere,
            "timeout" to NativeCallEndReason.Timeout,
            "expired" to NativeCallEndReason.Timeout,
            "cancelled" to NativeCallEndReason.Cancelled,
            "failed" to NativeCallEndReason.Failed,
            "declined" to NativeCallEndReason.Declined,
            "busy" to NativeCallEndReason.Busy,
            "hangup" to NativeCallEndReason.Hangup,
            "revoked" to NativeCallEndReason.Revoked,
            "future" to NativeCallEndReason.Unknown,
        )
        reasons.forEach { (wire, reason) ->
            val subscription = NativeCallEvents(1)
            subscription.receive(hello)
            val call = subscription.receive(start) as NativeCallEvent.Start
            val reply = Json.parseToJsonElement("""{"state":"ended","reason":"$wire"}""").jsonObject
            assertNull(call.description(reply, TestTimeSource().markNow()))
            assertEquals(NativeCallAnswer.Ended(reason), reply.answerResult(call.invitation))
            val end = JsonObject(vectors.getValue("end").jsonObject + ("reason" to JsonPrimitive(wire)))
            assertEquals(NativeCallEvent.End(call.invitation, reason), subscription.receive(end))
            assertNull(subscription.receive(end))
            assertNull(subscription.receive(start))
        }
    }

    @Test
    fun `Given an answer response when connecting then only a matching reservation can start media`() {
        events.receive(hello)
        val invitation = (events.receive(start) as NativeCallEvent.Start).invitation
        val connecting = JsonObject(start + ("state" to JsonPrimitive("connecting")))
        assertEquals(NativeCallAnswer.Reserved, connecting.answerResult(invitation))
        assertThrows(IOException::class.java) { JsonObject(connecting - "invitation_id").answerResult(invitation) }
        val ended = JsonObject(connecting + ("state" to JsonPrimitive("ended")))
        assertEquals(NativeCallAnswer.Ended(NativeCallEndReason.Unknown), ended.answerResult(invitation))
        assertThrows(IOException::class.java) { ended.answerResult(invitation.copy(callId = "other")) }
    }

    @Test
    fun `Given shared local traces when replayed then terminal and duplicate events never ring twice`() {
        vectors.getValue("traces").jsonArray.forEach { trace ->
            val subscription = NativeCallEvents(1)
            subscription.receive(hello)
            var presentations = 0
            var ringing = false
            trace.jsonObject.getValue("events").jsonArray.forEach { key ->
                val event = vectors.getValue(key.jsonPrimitive.content).jsonObject
                when (subscription.receive(event)) {
                    is NativeCallEvent.Start -> {
                        presentations++
                        ringing = true
                    }
                    is NativeCallEvent.End -> ringing = false
                    else -> Unit
                }
            }
            assertEquals(trace.jsonObject.getValue("presentations").jsonPrimitive.int, presentations)
            assertEquals(trace.jsonObject.getValue("ringing").jsonPrimitive.boolean, ringing)
        }
    }

    @Test
    fun `Given no authenticated hello or incompatible capabilities when a call arrives then ignore it`() {
        assertNull(events.receive(start))
        val incompatible = JsonObject(hello + ("version" to JsonPrimitive("1")))
        assertFalse(negotiated(incompatible))
        assertFalse(negotiated(JsonObject(hello - "capabilities")))
        assertTrue(negotiated(hello))
        events.receive(incompatible)
        assertNull(events.receive(start))
    }

    @Test
    fun `Given a bound subscription when an invalid wire timestamp or invitation arrives then drop it`() {
        events.receive(hello)
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive(Long.MAX_VALUE)))))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive(9_007_199_254_740_992L)))))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive(0)))))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive(-1)))))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive(1.25)))))
        assertNull(events.receive(JsonObject(start + ("invitation_id" to JsonPrimitive("1")))))
        assertNull(events.receive(JsonObject(start + ("binding_id" to JsonPrimitive("other")))))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive("1234")))))
        val event = events.receive(start) as NativeCallEvent.Start
        assertEquals(1, event.invitation.serverId)
        assertEquals(hello.string("binding_id"), event.invitation.bindingId)
        assertEquals(start.string("invitation_id"), event.invitation.callId)
    }

    @Test
    fun `Given a start when get returns then require a live matching call and cap the ring deadline`() {
        events.receive(hello)
        val event = events.receive(start) as NativeCallEvent.Start
        val live = JsonObject(
            mapOf(
                "invitation_id" to JsonPrimitive(event.invitation.callId),
                "state" to JsonPrimitive("ringing"),
                "caller" to JsonPrimitive("Caller"),
                "remaining_ms" to JsonPrimitive(30_000),
            ),
        )
        val time = TestTimeSource()
        val sent = time.markNow()
        time += 2.seconds
        assertEquals(NativeCallDescription("Caller", sent + 30.seconds), event.description(live, sent))
        val overlong = JsonObject(live + ("remaining_ms" to JsonPrimitive(Long.MAX_VALUE)))
        assertEquals(sent + 90.seconds, event.description(overlong, sent)?.deadline)
        assertNull(event.description(JsonObject(live + ("remaining_ms" to JsonPrimitive(0))), sent))
        assertNull(event.description(JsonObject(live + ("remaining_ms" to JsonPrimitive(-1))), sent))
        assertNull(event.description(JsonObject(live - "caller"), sent))
        assertNull(event.description(JsonObject(live + ("state" to JsonPrimitive("ended"))), sent))
        assertNull(event.description(JsonObject(live + ("invitation_id" to JsonPrimitive("other"))), sent))
        time += 28.seconds
        assertNull(event.description(live, sent))
    }
}
