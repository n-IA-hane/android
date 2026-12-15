package io.homeassistant.companion.android.calls

import android.content.Context
import android.os.Build
import io.homeassistant.companion.android.common.data.call.NativeCallDescription
import io.homeassistant.companion.android.common.data.call.NativeCallEvent
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import io.homeassistant.companion.android.common.data.integration.IntegrationRepository
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.data.websocket.WebSocketRepository
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.testing.unit.FakeClock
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
    private val clock = FakeClock()
    private val dispatcher = NativeCallDispatcher(context, manager, clock, state)
    private val invitation = NativeCallInvitation(3, "id", "binding")
    private val event = NativeCallEvent.Start(invitation, clock.now().toEpochMilliseconds() + 30_000)
    private val preference = MutableStateFlow(false)
    private val sessions = MutableStateFlow<NativeCallRepository?>(repository)
    private val events = TestSharedFlow<NativeCallEvent>()
    private val description = NativeCallDescription("Caller", 30.seconds)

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
        every { repository.events(clock) } returns events
        coEvery { repository.describe(event, clock) } returns description
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun TestScope.listen(enabled: Boolean) {
        preference.value = enabled
        backgroundScope.launch { dispatcher.listen(3) { error("Unexpected notification") } }
        runCurrent()
    }

    @Test
    fun `Given a revoked registration when the server rejects get then never show an incoming call`() = runTest {
        coEvery { repository.describe(event, clock) } throws IOException("Registration revoked")
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        coVerify(exactly = 1) { repository.describe(event, clock) }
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
        assertEquals(CallEnd.Remote, call.end.await())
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
        coEvery { repository.describe(event, clock) } coAnswers { awaitCancellation() }
        listen(enabled = true)
        events.emit(event)
        runCurrent()
        coVerify(exactly = 1) { repository.describe(event, clock) }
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
        assertEquals(CallEnd.Remote, call.end.await())
        val fresh = mockk<NativeCallRepository>()
        every { fresh.events(clock) } returns events
        sessions.value = fresh
        runCurrent()
        assertEquals(1, events.subscriptionCount.value)
        verify(exactly = 1) { fresh.events(clock) }
        coVerify(exactly = 1) { repository.describe(any(), any()) }
    }
}
