package io.homeassistant.companion.android.calls

import app.cash.turbine.test
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import io.homeassistant.companion.android.common.data.websocket.impl.entities.WebRtcIceServer
import io.homeassistant.companion.android.webrtc.core.signaling.IceCandidateInit
import io.homeassistant.companion.android.webrtc.core.signaling.SignalingEvent
import io.homeassistant.companion.android.webrtc.core.signaling.WebRtcSessionId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativeCallSignalingClientTest {
    private val invitation = NativeCallInvitation(1, "call", "binding")
    private val repository = mockk<NativeCallRepository>()
    private val client = NativeCallSignalingClient(invitation, repository)
    private val id = WebRtcSessionId("call")
    private val candidate = IceCandidateInit("candidate:1", "0", 0)

    @Test
    fun `Given rotating relay credentials when connecting then fetch the current configuration`() = runTest {
        val urls = listOf("turn:relay.example.org:3478", "turns:relay.example.org:443")
        coEvery { repository.iceServers() } returns
            listOf(WebRtcIceServer(urls, "u", "first")) andThen listOf(WebRtcIceServer(urls, "u", "second"))
        val first = client.getClientConfig().value.iceServers.single()
        assertEquals(urls, first.urls)
        assertEquals("u", first.username)
        assertEquals("first", first.credential)
        assertEquals("second", client.getClientConfig().value.iceServers.single().credential)
    }

    @Test
    fun `Given an unavailable websocket when answering then still try direct audio`() = runTest {
        coEvery { repository.iceServers() } throws IOException()
        assertTrue(client.getClientConfig().value.iceServers.isEmpty())
        coEvery { repository.iceServers() } coAnswers { kotlinx.coroutines.awaitCancellation() }
        assertTrue(client.getClientConfig().value.iceServers.isEmpty())
    }

    @Test
    fun `Given an accepted call when negotiating then bind ICE and prevent renegotiation`() = runTest {
        coEvery { repository.offer(invitation, "offer") } returns "answer"
        coEvery { repository.candidate(invitation, "candidate:1", "0", 0) } returns Unit
        assertFalse(client.sendCandidate(id, candidate))
        client.openSession("offer").test {
            assertEquals(SignalingEvent.Answer("answer"), awaitItem())
            assertEquals(SignalingEvent.Session(id), awaitItem())
            assertFalse(client.sendCandidate(WebRtcSessionId("other"), candidate))
            assertTrue(client.sendCandidate(id, candidate))
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        client.openSession("offer").test {
            assertTrue(awaitItem() is SignalingEvent.Error)
            awaitComplete()
        }
        coVerify(exactly = 1) { repository.offer(any(), any()) }
        coVerify(exactly = 1) { repository.candidate(any(), any(), any(), any()) }
    }

    @Test
    fun `Given an expired offer when signaling then fail once without retrying`() = runTest {
        coEvery { repository.offer(invitation, any()) } throws IOException()
        client.openSession("offer").test {
            assertEquals(SignalingEvent.Error("call_offer_failed", null), awaitItem())
            awaitComplete()
        }
    }
}
