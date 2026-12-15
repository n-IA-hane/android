package io.homeassistant.companion.android.settings

import app.cash.turbine.test
import io.homeassistant.companion.android.common.data.integration.IntegrationRepository
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.util.CheckLocalNetworkPermissionUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NativeCallSettingsTest {
    private val permission = mockk<CheckLocalNetworkPermissionUseCase>()
    private val enabled = MutableStateFlow(false)
    private val integration = mockk<IntegrationRepository> {
        coEvery { observeNativeCalls() } returns enabled
        coEvery { isTrusted() } returns true
    }
    private val manager = mockk<ServerManager> {
        coEvery { integrationRepository(3) } returns integration
    }
    private val viewModel = SettingViewModel(mockk(), manager, permission, mockk())

    @Test
    fun `Given a local server when enabling calls without network access then explain the paused connection`() = runTest {
        coEvery { permission() } returns false
        viewModel.incomingCalls(3).test {
            assertEquals(IncomingCallSetting(enabled = false, needsLocalNetwork = false), awaitItem())
            coVerify(exactly = 0) { permission() }
            enabled.value = true
            assertEquals(IncomingCallSetting(enabled = true, needsLocalNetwork = true), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        coEvery { permission() } returns true
        viewModel.incomingCalls(3).test {
            assertEquals(IncomingCallSetting(enabled = true, needsLocalNetwork = false), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `Given an untrusted server when opening settings then hide the switch without a network check`() = runTest {
        coEvery { integration.isTrusted() } returns false
        viewModel.incomingCalls(3).test {
            assertNull(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 0) { permission() }
    }
}
