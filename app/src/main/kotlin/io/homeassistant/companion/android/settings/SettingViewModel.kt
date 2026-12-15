package io.homeassistant.companion.android.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.homeassistant.companion.android.BuildConfig
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.util.CheckLocalNetworkPermissionUseCase
import io.homeassistant.companion.android.database.settings.SensorUpdateFrequencySetting
import io.homeassistant.companion.android.database.settings.Setting
import io.homeassistant.companion.android.database.settings.SettingsDao
import io.homeassistant.companion.android.database.settings.WebsocketSetting
import io.homeassistant.companion.android.websocket.WebsocketManager
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

internal data class IncomingCallSetting(val enabled: Boolean, val needsLocalNetwork: Boolean)

@HiltViewModel
class SettingViewModel @Inject constructor(
    private val settingsDao: SettingsDao,
    private val serverManager: ServerManager,
    private val checkLocalNetworkPermission: CheckLocalNetworkPermissionUseCase,
    application: Application,
) : AndroidViewModel(application) {

    companion object {
        val DEFAULT_UPDATE_FREQUENCY = SensorUpdateFrequencySetting.NORMAL
        val DEFAULT_WEBSOCKET_SETTING =
            if (BuildConfig.FLAVOR == "full") WebsocketSetting.NEVER else WebsocketSetting.ALWAYS
    }

    suspend fun getSetting(id: Int): Setting {
        var setting = settingsDao.get(id)
        if (setting == null) {
            setting = Setting(id, DEFAULT_WEBSOCKET_SETTING, DEFAULT_UPDATE_FREQUENCY)
            settingsDao.insert(setting)
        }
        return setting
    }

    fun getSettingFlow(id: Int): Flow<Setting> = settingsDao.getFlow(id).onStart {
        emit(getSetting(id))
    }.distinctUntilChanged()

    /** Hide the incoming call setting on servers outside the user's trust boundary. */
    internal fun incomingCalls(id: Int): Flow<IncomingCallSetting?> = flow {
        val integration = serverManager.integrationRepository(id)
        integration.observeNativeCalls().collect { enabled ->
            val setting = if (integration.isTrusted()) {
                IncomingCallSetting(enabled, needsLocalNetwork = enabled && !checkLocalNetworkPermission())
            } else {
                null
            }
            emit(setting)
        }
    }

    /** Persist an explicit opt-in independently for each registered server. */
    internal fun updateIncomingCalls(id: Int, enabled: Boolean) {
        viewModelScope.launch { serverManager.integrationRepository(id).setNativeCalls(enabled) }
    }

    fun updateWebsocketSetting(id: Int, setting: WebsocketSetting) {
        viewModelScope.launch {
            settingsDao.get(id)?.let {
                settingsDao.update(it.copy(websocketSetting = setting))
            }
            WebsocketManager.start(getApplication())
        }
    }

    fun updateSensorSetting(id: Int, setting: SensorUpdateFrequencySetting) {
        viewModelScope.launch {
            settingsDao.get(id)?.let {
                settingsDao.update(it.copy(sensorUpdateFrequency = setting))
            }
        }
    }
}
