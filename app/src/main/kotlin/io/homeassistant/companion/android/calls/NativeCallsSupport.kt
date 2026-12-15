package io.homeassistant.companion.android.calls

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.common.util.isAutomotive
import io.homeassistant.companion.android.util.QuestUtil

@Suppress("DEPRECATION") // FEATURE_TELECOM replaced FEATURE_CONNECTION_SERVICE in Android 13.
internal fun Context.supportsNativeCalls(): Boolean = SdkVersion.isAtLeast(Build.VERSION_CODES.O) &&
    !isAutomotive() &&
    !QuestUtil.isQuest &&
    packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) &&
    packageManager.hasSystemFeature(
        if (SdkVersion.isAtLeast(Build.VERSION_CODES.TIRAMISU)) {
            PackageManager.FEATURE_TELECOM
        } else {
            PackageManager.FEATURE_CONNECTION_SERVICE
        },
    )

internal fun Context.canReceiveNativeCalls(): Boolean = supportsNativeCalls() &&
    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
    getSystemService(NotificationManager::class.java).areNotificationsEnabled()
