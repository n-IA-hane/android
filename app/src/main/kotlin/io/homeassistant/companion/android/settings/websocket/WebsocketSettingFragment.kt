package io.homeassistant.companion.android.settings.websocket

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.homeassistant.companion.android.calls.canReceiveNativeCalls
import io.homeassistant.companion.android.calls.supportsNativeCalls
import io.homeassistant.companion.android.common.R as commonR
import io.homeassistant.companion.android.common.data.network.WifiHelper
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.common.util.isIgnoringBatteryOptimizations
import io.homeassistant.companion.android.settings.SettingViewModel
import io.homeassistant.companion.android.settings.SettingViewModel.Companion.DEFAULT_WEBSOCKET_SETTING
import io.homeassistant.companion.android.settings.addHelpMenuProvider
import io.homeassistant.companion.android.settings.websocket.views.WebsocketSettingView
import io.homeassistant.companion.android.util.compose.HomeAssistantAppTheme
import javax.inject.Inject

@AndroidEntryPoint
class WebsocketSettingFragment : Fragment() {

    companion object {
        const val EXTRA_SERVER = "server"
    }

    @Inject
    lateinit var wifiHelper: WifiHelper

    val viewModel: SettingViewModel by viewModels()

    private var isIgnoringBatteryOptimizations by mutableStateOf(false)

    private val requestBackgroundAccessResult =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            setIgnoringBatteryOptimizations()
        }

    private var serverId = -1
    private var showPermissionHint by mutableStateOf(false)

    private val requestCallPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            showPermissionHint = !requireContext().canReceiveNativeCalls()
            if (!showPermissionHint) viewModel.updateIncomingCalls(serverId, enabled = true)
        }

    private fun setIncomingCalls(enabled: Boolean) {
        if (enabled && !requireContext().canReceiveNativeCalls()) {
            val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (SdkVersion.isAtLeast(Build.VERSION_CODES.TIRAMISU)) {
                permissions += Manifest.permission.POST_NOTIFICATIONS
            }
            requestCallPermissions.launch(permissions.toTypedArray())
        } else {
            showPermissionHint = false
            viewModel.updateIncomingCalls(serverId, enabled)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        arguments?.let {
            serverId = it.getInt(EXTRA_SERVER, serverId)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return ComposeView(requireContext()).apply {
            setContent {
                HomeAssistantAppTheme {
                    val settingFlow = remember { viewModel.getSettingFlow(serverId) }
                    val settings = settingFlow.collectAsState(initial = null)
                    val calls = remember(serverId) { viewModel.incomingCalls(serverId) }
                    val callSetting by calls.collectAsStateWithLifecycle(
                        initialValue = null,
                        minActiveState = Lifecycle.State.RESUMED,
                    )
                    WebsocketSettingView(
                        websocketSetting = settings.value?.websocketSetting ?: DEFAULT_WEBSOCKET_SETTING,
                        unrestrictedBackgroundAccess = isIgnoringBatteryOptimizations,
                        hasWifi = wifiHelper.hasWifi(),
                        incomingCalls = callSetting?.enabled?.takeIf { context.supportsNativeCalls() },
                        incomingCallsSummary = when {
                            callSetting?.needsLocalNetwork == true ->
                                commonR.string.local_network_permission_short_message
                            showPermissionHint -> commonR.string.native_calls_permissions_missing
                            else -> commonR.string.native_calls_summary
                        },
                        onIncomingCallsChanged = ::setIncomingCalls,
                        onSettingChanged = { viewModel.updateWebsocketSetting(serverId, it) },
                        onBackgroundAccessTapped = {
                            requestBackgroundAccessResult.launch(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    "package:${activity?.packageName}".toUri(),
                                ),
                            )
                        },
                    )
                }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        addHelpMenuProvider("https://companion.home-assistant.io/docs/notifications/notification-local")
    }

    override fun onResume() {
        super.onResume()
        activity?.title = getString(commonR.string.websocket_setting_name)
        setIgnoringBatteryOptimizations()
    }

    private fun setIgnoringBatteryOptimizations() {
        isIgnoringBatteryOptimizations = context?.isIgnoringBatteryOptimizations() == true
    }
}
