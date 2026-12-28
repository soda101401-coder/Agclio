package com.agclio.ui.components

import com.agclio.data.local.AppStoragePermissionManager
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect

object PermissionUtils {

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }

    fun hasStoragePermission(context: Context): Boolean =
        AppStoragePermissionManager.hasStoragePermission(context)
}

@Composable
fun rememberStoragePermission(): State<Boolean> {
    val context = LocalContext.current
    val granted = remember(context) { mutableStateOf(AppStoragePermissionManager.hasStoragePermission(context)) }
    LifecycleResumeEffect(context) {
        granted.value = AppStoragePermissionManager.hasStoragePermission(context)
        onPauseOrDispose {}
    }
    return granted
}
