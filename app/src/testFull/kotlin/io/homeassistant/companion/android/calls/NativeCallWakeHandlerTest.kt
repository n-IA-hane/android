package io.homeassistant.companion.android.calls

import android.content.Context
import io.homeassistant.companion.android.common.data.authentication.SessionState
import io.homeassistant.companion.android.common.data.integration.IntegrationRepository
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.data.websocket.WebSocketRepository
import io.homeassistant.companion.android.common.data.websocket.WebSocketState
import io.homeassistant.companion.android.common.util.CheckLocalNetworkPermissionUseCase
import io.homeassistant.companion.android.database.server.Server
import io.homeassistant.companion.android.database.settings.SettingsDao
import io.homeassistant.companion.android.database.settings.WebsocketSetting
import io.homeassistant.companion.android.testing.unit.FakeClock
import io.homeassistant.companion.android.websocket.WebsocketManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class NativeCallWakeHandlerTest {
    private val context = mockk<Context>()
    private val manager = mockk<ServerManager>()
    private val integration = mockk<IntegrationRepository>()
    private val other = mockk<IntegrationRepository>()
    private val settings = mockk<SettingsDao>()
    private val network = mockk<CheckLocalNetworkPermissionUseCase>()
    private val socket = mockk<WebSocketRepository>()
    private val clock = FakeClock()
    private val handler = NativeCallWakeHandler(context, manager, settings, network, clock)
    private val expires = (clock.now() + 8.seconds).toEpochMilliseconds()

    private fun server(serverId: Int) = mockk<Server> {
        every { id } returns serverId
        every { connection.isRegistered } returns true
    }

    @BeforeEach
    fun setup() {
        mockkStatic(Context::canReceiveNativeCalls)
        every { context.canReceiveNativeCalls() } returns true
        mockkObject(WebsocketManager.Companion)
        coEvery { WebsocketManager.isRunning(context) } returns true
        coEvery { WebsocketManager.start(context) } returns Unit
        coEvery { manager.servers() } returns listOf(server(3), server(4))
        coEvery { manager.integrationRepository(3) } returns integration
        coEvery { manager.integrationRepository(4) } returns other
        coEvery { integration.matchesCallBinding("digest") } returns true
        coEvery { other.matchesCallBinding("digest") } returns false
        coEvery { settings.get(3)?.websocketSetting } returns WebsocketSetting.ALWAYS
        coEvery { manager.authenticationRepository(3).getSessionState() } returns SessionState.CONNECTED
        coEvery { network() } returns true
        coEvery { manager.webSocketRepository(3) } returns socket
        every { socket.getConnectionState() } returns WebSocketState.Inactive
        coEvery { socket.resumeLocalPush() } returns true
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun verifyIdle() {
        coVerify(exactly = 0) { manager.webSocketRepository(any()) }
        coVerify(exactly = 0) { WebsocketManager.start(any()) }
    }

    @Test
    fun `Given one matching signed in server when waking then only advance its pending reconnect`() = runTest {
        handler.resume("digest", expires)
        coVerify(exactly = 1) { socket.resumeLocalPush() }
        coVerify(exactly = 0) { manager.webSocketRepository(4) }
        coVerify(exactly = 0) { WebsocketManager.start(any()) }
        coVerify(exactly = 0) { socket.sendPing() }
    }

    @Test
    fun `Given no running worker when waking then request the existing Local Push worker`() = runTest {
        coEvery { WebsocketManager.isRunning(context) } returns false
        handler.resume("digest", expires)
        coVerify(exactly = 1) { WebsocketManager.start(context) }
        coVerify(exactly = 0) { socket.resumeLocalPush() }
    }

    @Test
    fun `Given a queued wake when it expires then do not inspect the registered servers`() = runTest {
        clock.currentInstant += 8.seconds
        handler.resume("digest", expires)
        coVerify(exactly = 0) { manager.servers() }
        verifyIdle()
    }

    @Test
    fun `Given ambiguous or missing bindings when waking then never guess the active server`() = runTest {
        coEvery { other.matchesCallBinding("digest") } returns true
        handler.resume("digest", expires)
        coEvery { other.matchesCallBinding("digest") } returns false
        coEvery { integration.matchesCallBinding("digest") } returns false
        handler.resume("digest", expires)
        verifyIdle()
    }

    @Test
    fun `Given withdrawal during validation when waking then leave connections untouched`() = runTest {
        coEvery { integration.matchesCallBinding("digest") } returns true andThen false
        handler.resume("digest", expires)
        verifyIdle()
    }

    @Test
    fun `Given a revoked session when waking then do not reconnect`() = runTest {
        coEvery { manager.authenticationRepository(3).getSessionState() } returns SessionState.ANONYMOUS
        handler.resume("digest", expires)
        verifyIdle()
    }

    @Test
    fun `Given a forbidden connection when waking then respect policy and permissions`() = runTest {
        coEvery { settings.get(3)?.websocketSetting } returns WebsocketSetting.NEVER
        handler.resume("digest", expires)
        coEvery { settings.get(3)?.websocketSetting } returns WebsocketSetting.ALWAYS
        coEvery { network() } returns false
        handler.resume("digest", expires)
        every { context.canReceiveNativeCalls() } returns false
        coEvery { network() } returns true
        handler.resume("digest", expires)
        verifyIdle()
    }
}
