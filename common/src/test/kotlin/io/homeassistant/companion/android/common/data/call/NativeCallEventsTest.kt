package io.homeassistant.companion.android.common.data.call

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The same public protocol vectors are consumed by the server, relay and mobile clients. */
class NativeCallEventsTest {
    private val vectors = requireNotNull(javaClass.getResource("/companion_lab/vectors.json")).readText()
        .let { Json.parseToJsonElement(it).jsonObject }
    private val now = vectors.getValue("now_ms").jsonPrimitive.long
    private val start = vectors.getValue("start").jsonObject
    private val hello = vectors.getValue("hello").jsonObject
    private val events = NativeCallEvents(1)

    @Test
    fun `Given shared local traces when replayed then terminal and duplicate events never ring twice`() {
        vectors.getValue("traces").jsonArray.forEach { trace ->
            val subscription = NativeCallEvents(1)
            subscription.receive(hello, now)
            var presentations = 0
            var ringing = false
            trace.jsonObject.getValue("events").jsonArray.forEach { key ->
                val event = vectors.getValue(key.jsonPrimitive.content).jsonObject
                when (subscription.receive(event, now)) {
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
        assertNull(events.receive(start, now))
        val incompatible = JsonObject(hello + ("version" to JsonPrimitive("1")))
        assertFalse(negotiated(incompatible))
        assertFalse(negotiated(JsonObject(hello - "capabilities")))
        assertTrue(negotiated(hello))
        events.receive(incompatible, now)
        assertNull(events.receive(start, now))
    }

    @Test
    fun `Given a bound subscription when an invalid or expired event arrives then drop it`() {
        events.receive(hello, now)
        assertNull(events.receive(start, now + 25_000))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive(Long.MAX_VALUE))), now))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive(9_007_199_254_740_992L))), now))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive(0))), now))
        assertNull(events.receive(JsonObject(start + ("invitation_id" to JsonPrimitive("1"))), now))
        assertNull(events.receive(JsonObject(start + ("binding_id" to JsonPrimitive("other"))), now))
        assertNull(events.receive(JsonObject(start + ("expires_at_ms" to JsonPrimitive("1234"))), now))
        val event = events.receive(start, now) as NativeCallEvent.Start
        assertEquals(1, event.invitation.serverId)
        assertEquals(hello.string("binding_id"), event.invitation.bindingId)
        assertEquals(start.string("invitation_id"), event.invitation.callId)
    }

    @Test
    fun `Given a start when get returns then require a live matching call and cap the ring deadline`() {
        events.receive(hello, now)
        val event = events.receive(start, now) as NativeCallEvent.Start
        val live = JsonObject(
            mapOf(
                "invitation_id" to JsonPrimitive(event.invitation.callId),
                "state" to JsonPrimitive("ringing"),
                "caller" to JsonPrimitive("Caller"),
                "remaining_ms" to JsonPrimitive(30_000),
            ),
        )
        assertEquals(NativeCallDescription("Caller", 24.seconds), event.description(live, now + 1000))
        assertEquals(23_700.milliseconds, event.description(live, now + 1300)?.remaining)
        val delayed = NativeCallEvents(1)
        delayed.receive(hello, now)
        val late = delayed.receive(start, now - 66_000) as NativeCallEvent.Start
        assertEquals(30.seconds, late.description(live, now - 66_000)?.remaining)
        val overlong = JsonObject(live + ("remaining_ms" to JsonPrimitive(Long.MAX_VALUE)))
        assertEquals(90.seconds, late.description(overlong, now - 66_000)?.remaining)
        assertNull(event.description(JsonObject(live + ("remaining_ms" to JsonPrimitive(0))), now))
        assertNull(event.description(JsonObject(live + ("remaining_ms" to JsonPrimitive(-1))), now))
        assertNull(event.description(live, Long.MIN_VALUE))
        assertNull(event.description(live, now + 25_000))
        assertNull(event.description(JsonObject(live - "caller"), now))
        assertNull(event.description(JsonObject(live + ("state" to JsonPrimitive("ended"))), now))
        assertNull(event.description(JsonObject(live + ("invitation_id" to JsonPrimitive("other"))), now))
    }
}
