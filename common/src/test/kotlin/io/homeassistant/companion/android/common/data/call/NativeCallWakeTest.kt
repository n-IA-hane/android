package io.homeassistant.companion.android.common.data.call

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class NativeCallWakeTest {
    private val vectors = requireNotNull(javaClass.getResource("/companion_lab/vectors.json")).readText()
        .let { Json.parseToJsonElement(it).jsonObject }
    private val now = vectors.getValue("now_ms").jsonPrimitive.long
    private val payload = vectors.getValue("wake").jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test
    fun `Given a relay start when parsing a data message then keep only a binding fingerprint and expiry`() {
        val wake = requireNotNull(NativeCallWake.parse(payload, now))
        val hello = vectors.getValue("hello").jsonObject
        val confirmed = NativeCallEvents(3).receive(hello) as NativeCallEvent.Bound
        assertEquals(confirmed.bindingDigest, wake.digest)
        assertEquals(now + 25_000, wake.expiresAtMs)
        assertFalse(wake.digest.contains(payload.getValue("binding_id")))
        assertTrue(NativeCallWake.isEnvelope(payload))
        assertFalse(NativeCallWake.isEnvelope(mapOf("message" to "Hello")))
    }

    @Test
    fun `Given a stale or incomplete start then never schedule recovery`() {
        assertNull(NativeCallWake.parse(payload, now + 25_000))
        assertNull(NativeCallWake.parse(payload, now + 26_000))
        payload.keys.forEach { assertNull(NativeCallWake.parse(payload - it, now)) }
        payload.keys.forEach { assertNull(NativeCallWake.parse(payload + (it to "wrong"), now)) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["message", "caller", "webhook_id", "sdp", "action", "url", "token"])
    fun `Given a message carrying extra call or notification fields then discard it`(key: String) {
        val invalid = payload + (key to "unexpected")
        assertTrue(NativeCallWake.isEnvelope(invalid))
        assertNull(NativeCallWake.parse(invalid, now))
    }

    @ParameterizedTest
    @ValueSource(strings = ["9007199254740992", "+1800000025000", "1800000025000.0", "0", "-1", "01800000025000"])
    fun `Given an invalid timestamp on an otherwise valid wake then discard it`(value: String) {
        assertNull(NativeCallWake.parse(payload + ("expires_at_ms" to value), now))
    }
}
