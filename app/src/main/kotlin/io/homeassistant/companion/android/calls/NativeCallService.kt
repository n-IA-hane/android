package io.homeassistant.companion.android.calls

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.telecom.DisconnectCause
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.util.SdkVersion
import java.io.IOException
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

private val CLEANUP_TIMEOUT = 3.seconds
private const val ACTION_END = "native_call_end"
private const val ACTION_ANSWER = "native_call_answer"
private const val ACTION_MUTE = "native_call_mute"
private const val ACTION_UNMUTE = "native_call_unmute"
private const val ACTION_ROUTE = "native_call_route"

/** Foreground lifetime shared by Telecom, the incoming notification and the WebRTC microphone. */
@RequiresApi(Build.VERSION_CODES.O)
@AndroidEntryPoint
internal class NativeCallService : LifecycleService() {
    @Inject lateinit var state: NativeCallStateRepository

    @Inject lateinit var audio: NativeCallAudio

    @Inject lateinit var serverManager: ServerManager

    @Inject @NativeCallIoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private var session: Job? = null
    private var ringtone: Ringtone? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val call = state.findPresentation(intent?.data?.lastPathSegment)
        if (call != null && intent != null) {
            handleAction(intent, call)
        } else if (session?.isActive != true) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun handleAction(intent: Intent, call: NativeCallState) {
        when (intent.action) {
            ACTION_END -> call.end.complete(CallEnd.Local)
            ACTION_ANSWER -> call.answerFrom(AnswerSource.Notification)
            ACTION_MUTE, ACTION_UNMUTE -> if (call.phase == NativeCallPhase.Active && !call.end.isCompleted) {
                call.updateMute(local = intent.action == ACTION_MUTE)
                publish(call)
            }
            ACTION_ROUTE -> if (call.phase == NativeCallPhase.Active && !call.end.isCompleted) {
                intent.data?.getQueryParameter("route")?.let { call.changeRoute.trySend(it) }
            }
            null -> if (session?.isActive != true) session = lifecycleScope.launch { runCall(call) }
        }
    }

    private fun publish(call: NativeCallState) {
        val notification = callNotification(this, call)
        if (SdkVersion.isAtLeast(Build.VERSION_CODES.Q)) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            if (call.phase != NativeCallPhase.Ringing && SdkVersion.isAtLeast(Build.VERSION_CODES.R)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(CALL_NOTIFICATION_ID, notification, types)
        } else {
            startForeground(CALL_NOTIFICATION_ID, notification)
        }
    }

    private suspend fun runCall(call: NativeCallState) {
        try {
            publish(call)
            if (!call.end.isCompleted) present(call)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.w("Android call session failed (%s)", error.javaClass.simpleName)
        } finally {
            call.end.complete(CallEnd.Failed)
            ringtone?.stop()
            ringtone = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            withContext(NonCancellable) {
                try {
                    if (call.end.await() != CallEnd.Remote) finishProvider(call)
                } finally {
                    // Request shutdown before releasing the slot to an overlapping replay.
                    stopSelf()
                    state.finish(call)
                }
            }
        }
    }

    private suspend fun present(call: NativeCallState) {
        val calls = CallsManager(applicationContext)
        withContext(ioDispatcher) {
            calls.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)
            ringtone = RingtoneManager.getRingtone(
                applicationContext,
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            )
        }
        if (call.end.isCompleted) return
        val attributes = CallAttributesCompat(
            call.caller,
            Uri.fromParts("homeassistant-call", call.presentationId, null),
            CallAttributesCompat.DIRECTION_INCOMING,
            callCapabilities = 0,
        )
        runTelecomCall(call, AndroidCallRegistration(calls, attributes)) { control ->
            manageCall(call, control)
        }
    }

    private suspend fun manageCall(call: NativeCallState, control: CallControlScope) = coroutineScope {
        if (!call.end.isCompleted) {
            ringtone?.let {
                if (SdkVersion.isAtLeast(Build.VERSION_CODES.P)) it.isLooping = true
                it.play()
            }
        }
        val controls = launch { observeAudioControls(call, control) }
        val media = launch {
            try {
                answerAndConnect(call, control)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w("Incoming call failed (%s)", error.javaClass.simpleName)
            } finally {
                call.end.complete(CallEnd.Failed)
            }
        }
        val cause = call.end.await()
        ringtone?.stop()
        controls.cancel()
        media.cancelAndJoin()
        if (cause != CallEnd.Telecom) {
            val result = control.disconnect(DisconnectCause(cause.toDisconnectCause()))
            check(result is CallControlResult.Success) { "Telecom could not disconnect" }
        }
    }

    private suspend fun observeAudioControls(call: NativeCallState, control: CallControlScope) = coroutineScope {
        launch {
            control.isMuted.collect { muted ->
                call.updateMute(system = muted)
                if (call.phase == NativeCallPhase.Active && !call.end.isCompleted) publish(call)
            }
        }
        var target: androidx.core.telecom.CallEndpointCompat? = null
        launch {
            control.availableEndpoints.combine(control.currentCallEndpoint) { available, current ->
                val index = available.indexOfFirst { it.identifier == current.identifier }
                if (available.size > 1 && index >= 0) available[(index + 1) % available.size] else null
            }.collect { next ->
                target = next
                call.nextRoute = next?.let { NativeCallRoute(it.identifier.toString(), it.name) }
                if (call.phase == NativeCallPhase.Active && !call.end.isCompleted) publish(call)
            }
        }
        for (requested in call.changeRoute) {
            val next = target?.takeIf { it.identifier.toString() == requested } ?: continue
            if (control.requestEndpointChange(next) !is CallControlResult.Success) {
                Timber.w("Android could not change the audio route")
            }
        }
    }

    private suspend fun permitted(call: NativeCallState): Boolean = canReceiveNativeCalls() &&
        serverManager.integrationRepository(call.invitation.serverId).acceptsNativeCalls()

    private suspend fun answerAndConnect(call: NativeCallState, control: CallControlScope) {
        val source = withTimeoutOrNull(call.remaining) { call.answer.await() }
        if (source == null) {
            call.end.complete(CallEnd.Missed)
            return
        }
        if (!confirmAnswer(call, control, source)) return
        ringtone?.stop()
        call.phase = NativeCallPhase.Connecting
        publish(call)
        if (call.repository.answer(call.invitation) && !call.end.isCompleted && permitted(call)) {
            audio.run(call) {
                call.phase = NativeCallPhase.Active
                publish(call)
            }
        }
    }

    private suspend fun confirmAnswer(
        call: NativeCallState,
        control: CallControlScope,
        source: AnswerSource,
    ): Boolean {
        if (call.end.isCompleted || !permitted(call)) return false
        val accepted = source == AnswerSource.Telecom ||
            control.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) is CallControlResult.Success
        return accepted && !call.end.isCompleted
    }

    private suspend fun finishProvider(call: NativeCallState) {
        withTimeoutOrNull(CLEANUP_TIMEOUT) {
            try {
                call.repository.finish(call.invitation, answered = call.phase != NativeCallPhase.Ringing)
            } catch (error: IOException) {
                Timber.d("Call provider unavailable during cleanup (%s)", error.javaClass.simpleName)
            }
        }
    }

    companion object {
        fun start(context: Context, call: NativeCallState) {
            ContextCompat.startForegroundService(context, baseIntent(context, call))
        }

        fun answerIntent(context: Context, call: NativeCallState): Intent =
            baseIntent(context, call).setAction(ACTION_ANSWER)

        fun endIntent(context: Context, call: NativeCallState): Intent = baseIntent(context, call).setAction(ACTION_END)

        fun muteIntent(context: Context, call: NativeCallState, muted: Boolean): Intent =
            baseIntent(context, call).setAction(if (muted) ACTION_MUTE else ACTION_UNMUTE)

        fun routeIntent(context: Context, call: NativeCallState, route: NativeCallRoute): Intent =
            baseIntent(context, call).setAction(ACTION_ROUTE).apply {
                data = data?.buildUpon()?.appendQueryParameter("route", route.id)?.build()
            }

        private fun baseIntent(context: Context, call: NativeCallState): Intent =
            Intent(context, NativeCallService::class.java)
                .setData(
                    Uri.Builder().scheme("homeassistant-call").authority("incoming")
                        .appendPath(call.presentationId).build(),
                )
    }
}

private fun CallEnd.toDisconnectCause() = when (this) {
    CallEnd.Local, CallEnd.Telecom -> DisconnectCause.LOCAL
    CallEnd.Remote -> DisconnectCause.REMOTE
    CallEnd.Missed -> DisconnectCause.MISSED
    CallEnd.Failed -> DisconnectCause.LOCAL
}
