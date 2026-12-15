package io.homeassistant.companion.android.calls

import android.content.Context
import android.os.Build
import io.homeassistant.companion.android.common.data.call.NativeCallDescription
import io.homeassistant.companion.android.common.data.call.NativeCallEndReason
import io.homeassistant.companion.android.common.data.call.NativeCallEvent
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import io.homeassistant.companion.android.common.data.integration.IntegrationRepository
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.data.websocket.WebSocketRepository
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.testing.unit.TestSharedFlow
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeCallDispatcherTest {
    private val context = mockk<Context>()
    private val manager = mockk<ServerManager>()
    private val repository = mockk<NativeCallRepository>()
    private val integration = mockk<IntegrationRepository>()
    private val socket = mockk<WebSocketRepository>()
    private val state = NativeCallStateRepository()
    private val time = TestTimeSource()
    private val dispatcher = NativeCallDispatcher(context, manager, state)
    private val invitation = NativeCallInvitation(3, "id", "binding")
    private val event = NativeCallEvent.Start(invitation, 1_800_000_030_000L)
    private val preference = MutableStateFlow(false)
    private val sessions = MutableStateFlow<NativeCallRepository?>(repository)
    private val events = TestSharedFlow<NativeCallEvent>()
    private val description = NativeCallDescription("Caller", time.markNow() + 30.seconds)

    @BeforeEach
    fun setup() {
        SdkVersion.sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        mockkStatic(Context::supportsNativeCalls)
        every { context.supportsNativeCalls() } returns true
        every { context.canReceiveNativeCalls() } returns true
        mockkObject(NativeCallService.Companion)
        justRun { NativeCallService.start(context, any()) }
        coEvery { manager.integrationRepository(3) } returns integration
        coEvery { integration.observeNativeCalls() } returns preference
        coEvery { integration.acceptsNativeCalls() } coAnswers { preference.value }
        coEvery { manager.webSocketRepository(3) } returns socket
        every { socket.nativeCallSessions() } returns sessions
        every { repository.events() } returns events
        coEvery { repository.describe(event) } returns description
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun TestScope.listen(enabled: Boolean) {
        preference.value = enabled
        backgroundScope.launch { dispatcher.listen(3) { error("Unexpected notification") } }
        runCurrent()
    }

    @Test
    fun `Given a live end when a duplicate arrives then preserve the first reason and block stale actions`() = runTest {
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        val call = requireNotNull(state.find(invitation))
        events.emit(NativeCallEvent.End(invitation, NativeCallEndReason.AnsweredElsewhere))
        events.emit(NativeCallEvent.End(invitation, NativeCallEndReason.Timeout))
        runCurrent()
        assertEquals(CallEnd.Remote(NativeCallEndReason.AnsweredElsewhere), call.end.await())
        assertFalse(call.answerFrom(AnswerSource.Notification))
        verify(exactly = 1) { NativeCallService.start(context, any()) }
    }

    @Test
    fun `Given a revoked registration when the server rejects get then never show an incoming call`() = runTest {
        coEvery { repository.describe(event) } throws IOException("Registration revoked")
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        coVerify(exactly = 1) { repository.describe(event) }
        verify(exactly = 0) { NativeCallService.start(any(), any()) }
        assertNull(state.find(invitation))
    }

    @Test
    fun `Given local trust withdrawn during get when the response arrives then decline without ringing`() = runTest {
        coEvery { integration.acceptsNativeCalls() } returns false
        coEvery { repository.finish(invitation, answered = false) } returns Unit
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        coVerify(exactly = 1) { repository.finish(invitation, answered = false) }
        verify(exactly = 0) { NativeCallService.start(any(), any()) }
    }

    @Test
    fun `Given calls off when the socket is available then no channel is opened until opt-in`() = runTest {
        listen(enabled = false)
        coVerify(exactly = 0) { manager.webSocketRepository(any()) }
        preference.value = true
        runCurrent()
        assertEquals(1, events.subscriptionCount.value)
        events.emit(event)
        runCurrent()
        verify(exactly = 1) { NativeCallService.start(context, match { it.invitation == invitation }) }
        val call = requireNotNull(state.find(invitation))
        preference.value = false
        runCurrent()
        assertEquals(0, events.subscriptionCount.value)
        assertEquals(CallEnd.Remote(), call.end.await())
        coVerify(exactly = 0) { repository.answer(any()) }
    }

    @Test
    fun `Given missing permission when listening then no call subscription starts`() = runTest {
        every { context.canReceiveNativeCalls() } returns false
        listen(enabled = true)
        coVerify(exactly = 0) { manager.webSocketRepository(any()) }
    }

    @Test
    fun `Given pending eligibility when a cancel arrives then never start Telecom`() = runTest {
        coEvery { repository.describe(event) } coAnswers { awaitCancellation() }
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        coVerify(exactly = 1) { repository.describe(event) }
        events.emit(NativeCallEvent.End(invitation))
        runCurrent()
        verify(exactly = 0) { NativeCallService.start(any(), any()) }
        assertNull(state.find(invitation))
    }

    @Test
    fun `Given an occupied phone when another call arrives then signal busy and preserve the original`() = runTest {
        val original = NativeCallState(invitation.copy(callId = "first"), description, repository)
        state.reserve(original)
        coEvery { repository.busy(invitation) } returns Unit
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        coVerify(exactly = 1) { repository.busy(invitation) }
        assertFalse(original.end.isCompleted)
        verify(exactly = 0) { NativeCallService.start(any(), any()) }
    }

    @Test
    fun `Given a replay before Telecom cleanup when the old call retires then revalidate and present it once`() = runTest {
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        val previous = requireNotNull(state.find(invitation))
        val fresh = mockk<NativeCallRepository>()
        every { fresh.events() } returns events
        coEvery { fresh.describe(event) } returns NativeCallDescription("Caller", time.markNow() + 60.seconds)
        sessions.value = fresh
        runCurrent()
        assertEquals(CallEnd.Remote(), previous.end.await())
        events.emit(event)
        runCurrent()
        assertFalse(previous.answerFrom(AnswerSource.Notification))
        coVerify(exactly = 0) { fresh.describe(any()) }
        time += 3.seconds
        state.finish(previous)
        runCurrent()
        val replay = requireNotNull(state.find(invitation))
        assertNotEquals(previous.presentationId, replay.presentationId)
        assertEquals(previous.deadline, replay.deadline)
        assertEquals(27.seconds, replay.remaining)
        assertFalse(replay.answer.isCompleted)
        assertNull(state.findPresentation(previous.presentationId))
        coVerify(exactly = 1) { fresh.describe(event) }
        coVerify(exactly = 0) { repository.finish(any(), any()) }
        coVerify(exactly = 0) { fresh.busy(any()) }
        coVerify(exactly = 0) { fresh.answer(any()) }
        verify(exactly = 2) { NativeCallService.start(context, any()) }
    }

    private fun TestScope.reconnectWhileRinging(): NativeCallRepository {
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        val fresh = mockk<NativeCallRepository>()
        every { fresh.events() } returns events
        sessions.value = fresh
        runCurrent()
        return fresh
    }

    @Test
    fun `Given a replay after cleanup when the server shortens the deadline then keep the shorter one`() = runTest {
        val fresh = reconnectWhileRinging()
        state.finish(requireNotNull(state.find(invitation)))
        time += 10.seconds
        coEvery { fresh.describe(event) } returns NativeCallDescription("Caller", time.markNow() + 5.seconds)
        events.emit(event)
        runCurrent()
        assertEquals(5.seconds, state.find(invitation)?.remaining)
        verify(exactly = 2) { NativeCallService.start(context, any()) }
    }

    @Test
    fun `Given a different binding when the same invitation is replayed then do not resume it`() = runTest {
        val fresh = reconnectWhileRinging()
        state.finish(requireNotNull(state.find(invitation)))
        events.emit(event.copy(invitation = invitation.copy(bindingId = "other")))
        runCurrent()
        coVerify(exactly = 0) { fresh.describe(any()) }
        verify(exactly = 1) { NativeCallService.start(context, any()) }
    }

    @Test
    fun `Given an answered call when the old connection closes then never restore it as ringing`() = runTest {
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        val active = requireNotNull(state.find(invitation))
        active.answerFrom(AnswerSource.Telecom)
        active.phase = NativeCallPhase.Active
        val fresh = mockk<NativeCallRepository>()
        every { fresh.events() } returns events
        sessions.value = fresh
        runCurrent()
        state.finish(active)
        events.emit(event)
        runCurrent()
        coVerify(exactly = 0) { fresh.describe(any()) }
        verify(exactly = 1) { NativeCallService.start(context, any()) }
    }

    @Test
    fun `Given an expired replay waiting for Telecom when the old service ends then stay idle`() = runTest {
        val fresh = reconnectWhileRinging()
        events.emit(event)
        runCurrent()
        time += 31.seconds
        advanceTimeBy(31_000)
        state.finish(requireNotNull(state.find(invitation)))
        runCurrent()
        coVerify(exactly = 0) { fresh.describe(any()) }
        coVerify(exactly = 0) { fresh.finish(any(), any()) }
        verify(exactly = 1) { NativeCallService.start(context, any()) }
    }

    @Test
    fun `Given opt out while a replay waits for Telecom when cleanup finishes then stay idle`() = runTest {
        val fresh = reconnectWhileRinging()
        events.emit(event)
        runCurrent()
        preference.value = false
        runCurrent()
        state.finish(requireNotNull(state.find(invitation)))
        runCurrent()
        coVerify(exactly = 0) { fresh.describe(any()) }
        verify(exactly = 1) { NativeCallService.start(context, any()) }
    }

    @Test
    fun `Given a terminal event while a replay waits for Telecom then cancel pending validation`() = runTest {
        val fresh = reconnectWhileRinging()
        events.emit(event)
        runCurrent()
        events.emit(NativeCallEvent.End(invitation))
        runCurrent()
        state.finish(requireNotNull(state.find(invitation)))
        runCurrent()
        coVerify(exactly = 0) { fresh.describe(any()) }
        verify(exactly = 1) { NativeCallService.start(context, any()) }
    }

    @Test
    fun `Given a ringing call when disconnected then end it and resubscribe only on a fresh socket`() = runTest {
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        val call = requireNotNull(state.find(invitation))
        events.emit(NativeCallEvent.End(invitation.copy(bindingId = "stale")))
        runCurrent()
        assertFalse(call.end.isCompleted)
        sessions.value = null
        runCurrent()
        assertEquals(0, events.subscriptionCount.value)
        assertEquals(CallEnd.Remote(), call.end.await())
        val fresh = mockk<NativeCallRepository>()
        every { fresh.events() } returns events
        sessions.value = fresh
        runCurrent()
        assertEquals(1, events.subscriptionCount.value)
        verify(exactly = 1) { fresh.events() }
        coVerify(exactly = 1) { repository.describe(any()) }
    }
}
