package io.homeassistant.companion.android.calls

import com.google.firebase.messaging.RemoteMessage
import io.homeassistant.companion.android.common.data.call.NativeCallWake
import io.homeassistant.companion.android.notifications.callWake
import io.homeassistant.companion.android.testing.unit.FakeClock
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NativeCallWakeMessageTest {
    private val clock = FakeClock()
    private val payload = mapOf(
        "type" to "call",
        "kind" to "start",
        "binding_id" to "4ea1d676-42f3-4228-9d65-fb1b8c5bb297",
        "invitation_id" to "70ee83c0-00e7-459a-a28b-48dee5fe16c3",
        "expires_at_ms" to (clock.now() + 8.seconds).toEpochMilliseconds().toString(),
        "version" to "1",
    )
    private val message = mockk<RemoteMessage> {
        every { data } returns payload
        every { priority } returns RemoteMessage.PRIORITY_HIGH
        every { notification } returns null
    }

    @Test
    fun `Given an ordinary notification then it remains outside call routing`() {
        every { message.data } returns mapOf("message" to "Hello")
        assertFalse(NativeCallWake.isEnvelope(message.data))
        assertNull(message.callWake(clock))
    }

    @Test
    fun `Given a call envelope then require urgent delivery without notification content`() {
        assertNotNull(message.callWake(clock))
        every { message.priority } returns RemoteMessage.PRIORITY_NORMAL
        assertNull(message.callWake(clock))
        every { message.priority } returns RemoteMessage.PRIORITY_HIGH
        every { message.notification } returns mockk()
        assertNull(message.callWake(clock))
    }
}
