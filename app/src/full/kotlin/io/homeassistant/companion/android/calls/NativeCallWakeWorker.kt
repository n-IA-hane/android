package io.homeassistant.companion.android.calls

import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.EntryPoints
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.homeassistant.companion.android.BuildConfig
import io.homeassistant.companion.android.common.data.authentication.SessionState
import io.homeassistant.companion.android.common.data.call.NativeCallWake
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.data.websocket.WebSocketState
import io.homeassistant.companion.android.common.util.CheckLocalNetworkPermissionUseCase
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.database.settings.SettingsDao
import io.homeassistant.companion.android.database.settings.WebsocketSetting
import io.homeassistant.companion.android.websocket.WebsocketManager
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import timber.log.Timber

private const val DIGEST = "registration"
private const val EXPIRY = "expiry"

/** Short-lived work scheduled from FCM. Only the existing Local Push worker can receive the actual call. */
internal class NativeCallWakeWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context.applicationContext, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface Dependencies {
        fun wakeHandler(): NativeCallWakeHandler
    }

    override suspend fun doWork(): Result {
        val digest = inputData.getString(DIGEST) ?: return Result.failure()
        val handler = EntryPoints.get(applicationContext, Dependencies::class.java).wakeHandler()
        try {
            handler.resume(digest, inputData.getLong(EXPIRY, 0))
        } catch (error: CancellationException) {
            throw error
        } catch (error: IllegalStateException) {
            // The server or its registration may have disappeared while the work was queued.
            Timber.d("Incoming call wake unavailable (%s)", error.javaClass.simpleName)
        }
        return Result.success()
    }

    companion object {
        fun enqueue(context: Context, wake: NativeCallWake) {
            val request = OneTimeWorkRequestBuilder<NativeCallWakeWorker>()
                .setInputData(workDataOf(DIGEST to wake.digest, EXPIRY to wake.expiresAtMs))
            if (SdkVersion.isAtLeast(Build.VERSION_CODES.S)) {
                request.setExpedited(OutOfQuotaPolicy.DROP_WORK_REQUEST)
            }
            WorkManager.getInstance(context).enqueue(request.build())
        }
    }
}

internal class NativeCallWakeHandler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val servers: ServerManager,
    private val settings: SettingsDao,
    private val localNetworkPermission: CheckLocalNetworkPermissionUseCase,
    private val clock: Clock,
) {
    suspend fun resume(digest: String, expiresAtMs: Long) {
        if (clock.now().toEpochMilliseconds() >= expiresAtMs || !context.canReceiveNativeCalls()) return
        val server = servers.servers().filter {
            it.connection.isRegistered && servers.integrationRepository(it.id).matchesCallBinding(digest)
        }.singleOrNull() ?: return
        val running = WebsocketManager.isRunning(context)
        if (canResume(server.id, digest, expiresAtMs)) resumeLocalPush(server.id, running)
    }

    private suspend fun resumeLocalPush(serverId: Int, running: Boolean) {
        val socket = servers.webSocketRepository(serverId)
        if (socket.getConnectionState() == WebSocketState.Unauthorized) return
        if (!running) {
            if (BuildConfig.DEBUG) Timber.d("Companion call wake starting Local Push")
            WebsocketManager.start(context)
        } else if (socket.resumeLocalPush() && BuildConfig.DEBUG) {
            Timber.d("Companion call wake reconnecting")
        }
    }

    private suspend fun canResume(id: Int, digest: String, expiresAtMs: Long): Boolean =
        settings.get(id)?.websocketSetting == WebsocketSetting.ALWAYS &&
            servers.authenticationRepository(id).getSessionState() == SessionState.CONNECTED &&
            localNetworkPermission() &&
            servers.integrationRepository(id).matchesCallBinding(digest) &&
            clock.now().toEpochMilliseconds() < expiresAtMs
}
