package io.homeassistant.companion.android.notifications

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import io.homeassistant.companion.android.BuildConfig
import io.homeassistant.companion.android.calls.NativeCallWakeWorker
import io.homeassistant.companion.android.common.BuildConfig as commonBuildConfig
import io.homeassistant.companion.android.common.data.call.NativeCallWake
import io.homeassistant.companion.android.common.data.integration.DeviceRegistration
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.util.MessagingToken
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

@AndroidEntryPoint
class FirebaseCloudMessagingService : FirebaseMessagingService() {
    companion object {
        private const val SOURCE = "FCM"
    }

    @Inject
    lateinit var serverManager: ServerManager

    @Inject
    lateinit var messagingManager: MessagingManager

    @Inject
    lateinit var clock: Clock

    private val mainScope: CoroutineScope = CoroutineScope(Dispatchers.Main + Job())

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        if (commonBuildConfig.COMPANION_CALL_WAKE && NativeCallWake.isEnvelope(remoteMessage.data)) {
            remoteMessage.callWake(clock)?.let { wake ->
                if (BuildConfig.DEBUG) Timber.d("Companion call wake received")
                NativeCallWakeWorker.enqueue(applicationContext, wake)
            }
            return
        }
        messagingManager.handleMessage(remoteMessage.data, SOURCE)
    }

    /**
     * Called if InstanceID token is updated. This may occur if the security of
     * the previous token had been compromised. Note that this is called when the InstanceID token
     * is initially generated so this is where you would retrieve the token.
     */
    override fun onNewToken(token: String) {
        mainScope.launch {
            Timber.d("Refreshed messaging registration")
            if (!serverManager.isRegistered()) {
                Timber.d("Not trying to update registration since we aren't authenticated.")
                return@launch
            }
            serverManager.servers().forEach {
                launch {
                    try {
                        serverManager.integrationRepository(it.id).updateRegistration(
                            deviceRegistration = DeviceRegistration(pushToken = MessagingToken(token)),
                            allowReregistration = false,
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Timber.e("Issue updating messaging registration (%s)", error.javaClass.simpleName)
                    }
                }
            }
        }
    }
}

/** Ignore mixed payloads and priority downgrades that cannot safely request background recovery. */
internal fun RemoteMessage.callWake(clock: Clock): NativeCallWake? =
    if (notification == null && priority == RemoteMessage.PRIORITY_HIGH) {
        NativeCallWake.parse(data, clock.now().toEpochMilliseconds())
    } else {
        null
    }
