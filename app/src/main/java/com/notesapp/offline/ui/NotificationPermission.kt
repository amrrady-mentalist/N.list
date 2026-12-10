package com.notesapp.offline.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/**
 * The app declares POST_NOTIFICATIONS but never asked for it at runtime, which
 * on Android 13+ leaves notifications switched off until the user grants it by
 * hand. Delete Peek's push half was therefore silently dead: the notification
 * was built and posted to a channel the system drops.
 */
object NotificationPermission {

    fun isGranted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            true
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
}

/**
 * Returns a request function. Calling it asks for the notification permission
 * at the moment it's actually needed (when Delete Peek is switched on) and
 * reports the answer, so a denial can be shown as a hint instead of looking
 * like a broken effect. Below Android 13 it reports "granted" immediately.
 */
@Composable
fun rememberNotificationPermissionRequest(onResult: (Boolean) -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> onResult(granted) }
    return {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || NotificationPermission.isGranted(context)) {
            onResult(NotificationPermission.isGranted(context))
        } else {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
