package io.homeassistant.companion.android.calls

import io.homeassistant.companion.android.common.data.call.NativeCallDescription
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import io.homeassistant.companion.android.webrtc.core.AudioReceiver
import io.homeassistant.companion.android.webrtc.core.AudioSender
import io.homeassistant.companion.android.webrtc.core.ConnectionState
import io.homeassistant.companion.android.webrtc.core.MediaOptions
import io.homeassistant.companion.android.webrtc.core.WebRtcSession
import io.homeassistant.companion.android.webrtc.core.WebRtcSessionFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeCallAudioTest {
    private val invitation = NativeCallInvitation(1, "call", "binding")
    private val repository = mockk<NativeCallRepository>()
    private val connection = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    private val call = NativeCallState(invitation, NativeCallDescription("Caller", TimeSource.Monotonic.markNow() + 60.seconds), repository)
    private val receiver = mockk<AudioReceiver>(relaxUnitFun = true)
    private val sender = mockk<AudioSender>(relaxUnitFun = true)
    private val session = mockk<WebRtcSession>(relaxUnitFun = true) {
        every { audioIn } returns receiver
        every { audioOut } returns sender
        every { state } returns connection
    }
    private val factory = mockk<WebRtcSessionFactory> {
        coEvery { create(any(), MediaOptions(videoIn = false, audioIn = true, audioOut = true)) } returns session
    }
    private val audio = NativeCallAudio(factory)

    @Test
    fun `Given a rejected ready command when connected then release with both audio directions disabled`() = runTest {
        coEvery { repository.ready(invitation) } returns false
        connection.value = ConnectionState.Connected
        var activations = 0
        val error = runCatching { audio.run(call) { activations++ } }.exceptionOrNull()
        assertInstanceOf(IllegalStateException::class.java, error)
        assertEquals(0, activations)
        coVerify(exactly = 0) { sender.setEnabled(true) }
        coVerify(exactly = 0) { receiver.setPlaybackEnabled(true) }
        coVerify(exactly = 1) { session.release() }
    }

    @Test
    fun `Given an end during adoption when the reply arrives then release without enabling audio`() = runTest {
        coEvery { repository.ready(invitation) } coAnswers {
            this@NativeCallAudioTest.call.end.complete(CallEnd.Remote())
            true
        }
        connection.value = ConnectionState.Connected
        audio.run(call) { error("Unexpected activation") }
        coVerify(exactly = 0) { sender.setEnabled(true) }
        coVerify(exactly = 0) { receiver.setPlaybackEnabled(true) }
        coVerify(exactly = 1) { session.release() }
    }

    @Test
    fun `Given a cancellation during negotiation then release without telling the provider audio is ready`() = runTest {
        val job = launch { audio.run(call) { error("Unexpected activation") } }
        runCurrent()
        job.cancel()
        job.join()
        coVerify(exactly = 1) { session.start() }
        coVerify(exactly = 1) { session.release() }
        coVerify(exactly = 0) { repository.ready(any()) }
    }

    @Test
    fun `Given a connected session then confirm readiness once and stop on loss`() = runTest {
        val adoption = CompletableDeferred<Boolean>()
        coEvery { repository.ready(invitation) } coAnswers { adoption.await() }
        var count = 0
        val job = launch { audio.run(call) { count++ } }
        runCurrent()
        assertEquals(0, count)
        connection.value = ConnectionState.Connected
        runCurrent()
        coVerify(exactly = 1) { sender.setEnabled(false) }
        coVerify(exactly = 1) { receiver.setPlaybackEnabled(false) }
        coVerify(exactly = 0) { sender.setEnabled(true) }
        coVerify(exactly = 0) { receiver.setPlaybackEnabled(true) }
        assertEquals(0, count)
        adoption.complete(true)
        runCurrent()
        assertEquals(1, count)
        coVerify(exactly = 1) { sender.setEnabled(true) }
        coVerify(exactly = 1) { receiver.setPlaybackEnabled(true) }
        call.updateMute(local = true)
        runCurrent()
        coVerify(exactly = 2) { sender.setEnabled(false) }
        connection.value = ConnectionState.Reconnecting
        job.join()
        coVerify(exactly = 1) { repository.ready(invitation) }
        coVerify(exactly = 1) { session.release() }
    }
}
