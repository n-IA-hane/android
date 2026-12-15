package io.homeassistant.companion.android.calls

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import io.homeassistant.companion.android.BuildConfig
import io.homeassistant.companion.android.common.BuildConfig as commonBuildConfig
import io.homeassistant.companion.android.common.data.call.NativeCallDescription
import io.homeassistant.companion.android.common.data.call.NativeCallEvent
import io.homeassistant.companion.android.common.data.call.NativeCallInvitation
import io.homeassistant.companion.android.common.data.call.NativeCallRepository
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.util.SdkVersion
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** Own one incoming-call subscription for the lifetime of a server's Local Push collector. */
@Singleton
class NativeCallDispatcher @Inject internal constructor(
    @ApplicationContext private val context: Context,
    private val serverManager: ServerManager,
    private val state: NativeCallStateRepository,
) {
    /** Stop a call on opt-out, trust withdrawal, disconnect, server removal or worker cancellation. */
    suspend fun listen(serverId: Int, notify: suspend (String) -> Unit) {
        try {
            if (!context.supportsNativeCalls()) return
            val integration = serverManager.integrationRepository(serverId)
            integration.observeNativeCalls().distinctUntilChanged().collectLatest { enabled ->
                if (enabled && context.canReceiveNativeCalls()) {
                    observeSessions(serverId, notify)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Call support is optional. Its failure must not stop ordinary notifications.
            Timber.w("Incoming call channel unavailable (%s)", error.javaClass.simpleName)
        }
    }

    private suspend fun observeSessions(serverId: Int, notify: suspend (String) -> Unit) {
        // This reference cannot outlive this server's opt-in. Never retain the old service or socket.
        var interrupted: InterruptedCall? = null
        serverManager.webSocketRepository(serverId).nativeCallSessions().collectLatest { repository ->
            if (repository != null) {
                try {
                    collectSession(repository, interrupted, notify)
                } finally {
                    // coroutineScope has joined all validation jobs before the next session starts.
                    interrupted = state.disconnect(repository) ?: interrupted
                }
            }
        }
    }

    private suspend fun collectSession(
        repository: NativeCallRepository,
        interrupted: InterruptedCall?,
        notify: suspend (String) -> Unit,
    ) = coroutineScope {
        val pending = mutableMapOf<NativeCallInvitation, Job>()
        try {
            repository.events().collect { event ->
                pending.entries.removeAll { it.value.isCompleted }
                when (event) {
                    is NativeCallEvent.Bound -> if (commonBuildConfig.COMPANION_CALL_WAKE) {
                        serverManager.integrationRepository(event.serverId).rememberCallBinding(event)
                        if (BuildConfig.DEBUG) Timber.d("Companion call subscription confirmed")
                    }
                    is NativeCallEvent.Notification -> notify(event.message)
                    is NativeCallEvent.End -> {
                        pending.remove(event.invitation)?.cancelAndJoin()
                        state.find(event.invitation)?.end?.complete(CallEnd.Remote(event.reason))
                    }
                    is NativeCallEvent.Start -> pending[event.invitation] = launch {
                        try {
                            ring(event, repository, interrupted)
                        } catch (error: IOException) {
                            Timber.w("Invitation no longer available (%s)", error.javaClass.simpleName)
                        }
                    }
                }
            }
        } finally {
            pending.values.forEach { it.cancel() }
        }
    }

    private suspend fun validate(
        start: NativeCallEvent.Start,
        repository: NativeCallRepository,
        interrupted: InterruptedCall?,
    ): NativeCallDescription? {
        if (interrupted?.invitation?.callId != start.invitation.callId) return repository.describe(start)
        val deadline = interrupted.deadline?.takeIf { interrupted.invitation == start.invitation }
        return deadline?.let { prior ->
            withTimeoutOrNull(-prior.elapsedNow()) {
                state.awaitRetirement(start.invitation)
                val live = repository.describe(start) ?: return@withTimeoutOrNull null
                live.copy(deadline = minOf(live.deadline, prior))
            }
        }
    }

    private suspend fun ring(
        start: NativeCallEvent.Start,
        repository: NativeCallRepository,
        interrupted: InterruptedCall?,
    ) {
        if (!SdkVersion.isAtLeast(Build.VERSION_CODES.O)) return
        val invitation = start.invitation
        val description = validate(start, repository, interrupted) ?: return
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
