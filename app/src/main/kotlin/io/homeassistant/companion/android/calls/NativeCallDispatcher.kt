package io.homeassistant.companion.android.calls

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import io.homeassistant.companion.android.common.data.call.NativeCallEvent
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.util.SdkVersion
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** Own one incoming-call subscription for the lifetime of a server's Local Push collector. */
@Singleton
class NativeCallDispatcher @Inject internal constructor(
    @ApplicationContext private val context: Context,
    private val serverManager: ServerManager,
    private val clock: Clock,
    private val state: NativeCallStateRepository,
) {
    /** Stop a call on opt-out, trust withdrawal, disconnect, server removal or worker cancellation. */
    suspend fun listen(serverId: Int, notify: suspend (String) -> Unit) {
        try {
            if (!context.supportsNativeCalls()) return
            val integration = serverManager.integrationRepository(serverId)
            integration.observeNativeCalls().distinctUntilChanged().collectLatest { enabled ->
                if (enabled && context.canReceiveNativeCalls()) {
                    serverManager.webSocketRepository(serverId).nativeCallSessions().collectLatest { session ->
                        if (session != null) collectSession(session, notify)
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Call support is optional. Its failure must not stop ordinary notifications.
            Timber.w("Incoming call channel unavailable (%s)", error.javaClass.simpleName)
        }
    }

    private suspend fun collectSession(repository: NativeCallRepository, notify: suspend (String) -> Unit) =
        coroutineScope {
            val pending = mutableMapOf<NativeCallInvitation, Job>()
            try {
                repository.events(clock).collect { event ->
                    pending.entries.removeAll { it.value.isCompleted }
                    when (event) {
                        is NativeCallEvent.Notification -> notify(event.message)
                        is NativeCallEvent.End -> {
                            pending.remove(event.invitation)?.cancelAndJoin()
                            state.find(event.invitation)?.end?.complete(CallEnd.Remote)
                        }
                        is NativeCallEvent.Start -> pending[event.invitation] = launch {
                            try {
                                ring(event, repository)
                            } catch (error: IOException) {
                                Timber.w("Invitation no longer available (%s)", error.javaClass.simpleName)
                            }
                        }
                    }
                }
            } finally {
                pending.values.forEach { it.cancel() }
                // A just-validated invitation can be between the last suspension and service start.
                withContext(NonCancellable) {
                    pending.values.joinAll()
                    state.disconnect(repository)
                }
            }
        }

    private suspend fun ring(start: NativeCallEvent.Start, repository: NativeCallRepository) {
        if (!SdkVersion.isAtLeast(Build.VERSION_CODES.O)) return
        val invitation = start.invitation
        val description = repository.describe(start, clock) ?: return
        // Start the monotonic timer before rechecking the stored permission.
        val call = NativeCallState(invitation, description, repository)
        if (!context.canReceiveNativeCalls() ||
            !serverManager.integrationRepository(invitation.serverId).acceptsNativeCalls() ||
            !call.remaining.isPositive()
        ) {
            repository.finish(invitation, answered = false)
        } else {
            currentCoroutineContext().ensureActive()
            present(call)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun present(call: NativeCallState) {
        val invitation = call.invitation
        val repository = call.repository
        if (!state.reserve(call)) {
            if (state.find(invitation) == null) repository.busy(invitation)
            return
        }
        try {
            NativeCallService.start(context, call)
        } catch (error: RuntimeException) {
            state.finish(call)
            Timber.w("Android could not start the incoming call (%s)", error.javaClass.simpleName)
            repository.finish(invitation, answered = false)
        }
    }
}
