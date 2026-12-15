package io.homeassistant.companion.android.calls

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import io.homeassistant.companion.android.common.R as commonR
import io.homeassistant.companion.android.launch.LaunchActivity

internal const val CALL_NOTIFICATION_ID = 49001
private const val CALL_CHANNEL_ID = "native_calls"
private const val REQUEST_END = 2
private const val REQUEST_ANSWER = 3
private const val REQUEST_MUTE = 4
private const val REQUEST_ROUTE = 5

@RequiresApi(Build.VERSION_CODES.O)
internal fun callNotification(context: Context, call: NativeCallState): Notification {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(
            CALL_CHANNEL_ID,
            context.getString(commonR.string.native_calls),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            // The call service owns the ringtone and stops it on answer or cancellation.
            setSound(null, null)
        },
    )
    check(manager.getNotificationChannel(CALL_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE) {
        "Call notifications are blocked"
    }
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val openApp = PendingIntent.getActivity(context, 0, LaunchActivity.newInstance(context), flags)
    val end = PendingIntent.getService(context, REQUEST_END, NativeCallService.endIntent(context, call), flags)
    val person = Person.Builder().setName(call.caller).setImportant(true).build()
    val style = if (call.phase == NativeCallPhase.Ringing) {
        val answer = PendingIntent.getService(
            context,
            REQUEST_ANSWER,
            NativeCallService.answerIntent(context, call),
            flags,
        )
        NotificationCompat.CallStyle.forIncomingCall(person, end, answer)
    } else {
        NotificationCompat.CallStyle.forOngoingCall(person, end)
    }
    val message = when (call.phase) {
        NativeCallPhase.Ringing -> commonR.string.native_call_incoming
        NativeCallPhase.Connecting -> commonR.string.native_call_connecting
        NativeCallPhase.Active -> commonR.string.native_call_active
    }
    return NotificationCompat.Builder(context, CALL_CHANNEL_ID)
        .setSmallIcon(commonR.drawable.ic_stat_ic_notification)
        .setContentTitle(call.caller)
        .setContentText(context.getString(message))
        .setStyle(style)
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setContentIntent(openApp)
        .apply { if (call.phase == NativeCallPhase.Active) addAudioActions(context, call, flags) }
        .build()
}

@RequiresApi(Build.VERSION_CODES.O)
private fun NotificationCompat.Builder.addAudioActions(context: Context, call: NativeCallState, flags: Int) {
    // Core-Telecom exposes the system mute as a read-only flow. Never override a system mute.
    if (!call.systemMuted) {
        val muted = call.microphoneMuted.value
        val label = if (muted) commonR.string.native_call_unmute else commonR.string.native_call_mute
        val intent = NativeCallService.muteIntent(context, call, !muted)
        addAction(0, context.getString(label), PendingIntent.getService(context, REQUEST_MUTE, intent, flags))
    }
    call.nextRoute?.let { route ->
        val intent = NativeCallService.routeIntent(context, call, route)
        addAction(0, route.name, PendingIntent.getService(context, REQUEST_ROUTE, intent, flags))
    }
}
