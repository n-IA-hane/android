package io.homeassistant.companion.android.calls

import io.homeassistant.companion.android.common.data.call.NativeCallDescription
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativeCallStateTest {
    private val invitation = NativeCallInvitation(1, "generation", "binding")
    private val description = NativeCallDescription("Peer", TimeSource.Monotonic.markNow() + 60.seconds)
    private val repository = mockk<NativeCallRepository>()
    private val call = NativeCallState(invitation, description, repository)

    @Test
    fun `Given a replay after reconnect when an old notification fires then ignore the old presentation`() {
        val owner = NativeCallStateRepository()
        assertTrue(owner.reserve(call))
        owner.finish(call)
        val replay = NativeCallState(invitation, description, mockk())
        assertTrue(owner.reserve(replay))
        assertNull(owner.findPresentation(call.presentationId))
        assertSame(replay, owner.findPresentation(replay.presentationId))
    }

    @Test
    fun `Given a call on an authenticated session when another session ends then keep the current owner`() = runTest {
        val owner = NativeCallStateRepository()
        assertTrue(owner.reserve(call))
        owner.disconnect(mockk())
        assertFalse(call.end.isCompleted)
        assertNull(owner.find(invitation.copy(bindingId = "previous")))
        owner.disconnect(repository)
        assertEquals(CallEnd.Remote(), call.end.await())
        assertFalse(call.answerFrom(AnswerSource.Notification))
    }

    @Test
    fun `Given a notification and a headset answer when both reach the call then only one wins`() = runTest {
        assertTrue(call.answerFrom(AnswerSource.Notification))
        assertFalse(call.answerFrom(AnswerSource.Telecom))
        assertEquals(AnswerSource.Notification, call.answer.await())
    }

    @Test
    fun `Given a cancelled or expired call when an answer arrives then ignore it`() = runTest {
        assertTrue(call.end.complete(CallEnd.Remote()))
        assertFalse(call.end.complete(CallEnd.Local))
        assertFalse(call.answerFrom(AnswerSource.Telecom))
        assertEquals(CallEnd.Remote(), call.end.await())
        val expired = NativeCallState(invitation, description.copy(deadline = TimeSource.Monotonic.markNow()), repository)
        assertFalse(expired.answerFrom(AnswerSource.Notification))
    }

    @Test
    fun `Given a system mute when toggling local mute then never override the system`() {
        assertFalse(call.microphoneMuted.value)
        call.updateMute(system = true)
        call.updateMute(local = true)
        call.updateMute(local = false)
        assertTrue(call.microphoneMuted.value)
        call.updateMute(local = true)
        call.updateMute(system = false)
        assertTrue(call.microphoneMuted.value)
        call.updateMute(local = false)
        assertFalse(call.microphoneMuted.value)
    }

    @Test
    fun `Given a replacement call when a stale event arrives then retain the new owner`() {
        val owner = NativeCallStateRepository()
        val second = NativeCallState(invitation.copy(serverId = 2), description, mockk())
        assertTrue(owner.reserve(call))
        assertFalse(owner.reserve(second))
        owner.finish(call)
        assertTrue(owner.reserve(second))
        owner.finish(call)
        assertNull(owner.find(invitation))
        assertSame(second, owner.find(second.invitation))
    }
}
