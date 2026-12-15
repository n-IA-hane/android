package io.homeassistant.companion.android.common.data.call

import app.cash.turbine.test
import io.homeassistant.companion.android.common.data.websocket.WebSocketCore
import io.homeassistant.companion.android.common.data.websocket.WebSocketRequest
import io.homeassistant.companion.android.common.data.websocket.WebSocketSession
import io.homeassistant.companion.android.common.data.websocket.impl.entities.MessageSocketResponse
import io.homeassistant.companion.android.database.server.Server
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativeCallRepositoryTest {
    private val core = mockk<WebSocketCore>()
    private val session = WebSocketSession()
    private val repository = NativeCallRepository(core, session)
    private val invitation = NativeCallInvitation(42, "call", "binding")

    @Test
    fun `Given a delayed get when the server reports live time then debit the full round trip`() = runTest {
        val time = testScheduler.timeSource
        val channel = NativeCallRepository(core, session, time)
        val start = NativeCallEvent.Start(invitation, expiresAtMs = 1_800_000_008_000L)
        val reply = """{"invitation_id":"call","caller":"Caller","state":"ringing","remaining_ms":8000}"""
        coEvery { core.sendMessage(any<WebSocketRequest>()) } coAnswers {
            delay(2.seconds)
            MessageSocketResponse(success = true, result = Json.parseToJsonElement(reply))
        }
        val description = requireNotNull(channel.describe(start))
        assertEquals(6.seconds, -description.deadline.elapsedNow())
        coEvery { core.sendMessage(any<WebSocketRequest>()) } coAnswers {
            delay(8.seconds)
            MessageSocketResponse(success = true, result = Json.parseToJsonElement(reply))
        }
        assertEquals(null, channel.describe(start))
    }

    @Test
    fun `Given a server webhook when listening then negotiate once and separate messages from calls`() = runTest {
        val server = mockk<Server> {
            every { id } returns 42
            every { connection.webhookId } returns "registration"
            every { user.id } returns "owner"
        }
        coEvery { core.server() } returns server
        val request = slot<Map<String, Any?>>()
        val accepted = slot<(JsonElement?) -> Boolean>()
        val vectors = requireNotNull(javaClass.getResource("/companion_lab/vectors.json")).readText()
            .let { Json.parseToJsonElement(it).jsonObject }
        every { core.subscribeOn(session, capture(request), capture(accepted)) } returns flowOf(
            vectors.getValue("hello").jsonObject,
            Json.parseToJsonElement("""{"type":"notification","message":"Hello"}""").jsonObject,
            vectors.getValue("start").jsonObject,
        )
        repository.events().test {
            assertEquals(server.callRegistrationKey(), (awaitItem() as NativeCallEvent.Bound).registrationKey)
            assertEquals(NativeCallEvent.Notification("Hello"), awaitItem())
            assertEquals(42, (awaitItem() as NativeCallEvent.Start).invitation.serverId)
            awaitComplete()
        }
        assertEquals("companion_lab/subscribe", request.captured["type"])
        assertEquals("registration", request.captured["webhook_id"])
        assertEquals(listOf(1), request.captured["versions"])
        assertEquals(listOf("notify", "calls.audio"), request.captured["capabilities"])
        assertFalse(accepted.captured(JsonObject(emptyMap())))
        assertTrue(accepted.captured(vectors.getValue("hello")))
    }

    @Test
    fun `Given an answered call when signaling then use the same session and flat ICE fields`() = runTest {
        val requests = mutableListOf<WebSocketRequest>()
        coEvery { core.sendMessage(capture(requests)) } answers {
            val payload = when (requests.last().message["action"]) {
                "answer" -> """{"invitation_id":"call","state":"connecting"}"""
                "offer" -> """{"type":"answer","sdp":"answer"}"""
                "ready" -> """{"invitation_id":"call","state":"active"}"""
                else -> "{}"
            }
            MessageSocketResponse(success = true, result = Json.parseToJsonElement(payload))
        }
        assertEquals(NativeCallAnswer.Reserved, repository.answer(invitation))
        assertEquals("answer", repository.offer(invitation, "offer"))
        repository.candidate(invitation, "candidate:1", "audio", 0)
        assertTrue(repository.ready(invitation))
        repository.busy(invitation)
        repository.finish(invitation, answered = false)
        repository.finish(invitation, answered = true)
        assertTrue(requests.all { it.session === session && it.message["type"] == "companion_lab/call" })
        assertTrue(requests.all { it.message["invitation_id"] == invitation.callId })
        assertEquals(
            listOf("answer", "offer", "candidate", "ready", "busy", "decline", "hangup"),
            requests.map { it.message["action"] },
        )
        assertEquals("candidate:1", requests[2].message["candidate"])
        assertEquals("audio", requests[2].message["sdpMid"])
        assertEquals(0, requests[2].message["sdpMLineIndex"])
    }

    @Test
    fun `Given a server with ICE when answering then handle string and array URLs`() = runTest {
        val servers = """[{"urls":"stun:example.org"},{"urls":["turn:example.org","turns:example.org"]}]"""
        coEvery { core.sendMessage(any<WebSocketRequest>()) } returns
            MessageSocketResponse(success = true, result = Json.parseToJsonElement(servers))
        val ice = repository.iceServers()
        assertEquals(listOf("stun:example.org"), ice[0].urls)
        assertEquals(listOf("turn:example.org", "turns:example.org"), ice[1].urls)
        coVerify(exactly = 1) {
            core.sendMessage(
                match<WebSocketRequest> {
                    it.session === session && it.message["type"] == "web_rtc/ice_servers"
                },
            )
        }
    }

    @Test
    fun `Given a rejected or mismatched answer when connecting then never adopt another call`() = runTest {
        val other = Json.parseToJsonElement("""{"invitation_id":"other","state":"active"}""")
        coEvery { core.sendMessage(any<WebSocketRequest>()) } returns
            MessageSocketResponse(success = true, result = other) andThen
            MessageSocketResponse(success = false, result = other)
        assertFalse(repository.ready(invitation))
        assertInstanceOf(IOException::class.java, runCatching { repository.answer(invitation) }.exceptionOrNull())
    }
}
