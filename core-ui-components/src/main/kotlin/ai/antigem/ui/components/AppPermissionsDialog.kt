package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import ai.antigem.data.local.TermuxStorageSetupManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import ai.antigem.theme.*
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusTone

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
        TermuxStorageSetupManager.hasStoragePermission(context)

    fun hasAudioPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
}

@Composable
fun rememberStoragePermission(): State<Boolean> {
    val context = LocalContext.current
    val granted = remember(context) { mutableStateOf(TermuxStorageSetupManager.hasStoragePermission(context)) }
    LifecycleResumeEffect(context) {
        granted.value = TermuxStorageSetupManager.hasStoragePermission(context)
        onPauseOrDispose {}
    }
    return granted
}

@Composable
fun AppPermissionsDialog(
    onDismissOrCompleted: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isDark = isAppInDarkTheme() || isSystemInDarkTheme()

    var hasNotification by remember { mutableStateOf(PermissionUtils.hasNotificationPermission(context)) }
    var hasStorage by remember { mutableStateOf(PermissionUtils.hasStoragePermission(context)) }
    var hasAudio by remember { mutableStateOf(PermissionUtils.hasAudioPermission(context)) }

    BackHandler(enabled = hasNotification) {
        onDismissOrCompleted()
    }

    // Re-check permissions when returning from system settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotification = PermissionUtils.hasNotificationPermission(context)
                hasStorage = PermissionUtils.hasStoragePermission(context)
                hasAudio = PermissionUtils.hasAudioPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Permission launchers
    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotification = granted || PermissionUtils.hasNotificationPermission(context)
        if (!granted && !PermissionUtils.hasNotificationPermission(context)) {
            try {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (_: Exception) {
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (_: Exception) {}
            }
        }
    }

    val audioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasAudio = granted || PermissionUtils.hasAudioPermission(context)
    }

    val storageLegacyLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasStorage = PermissionUtils.hasStoragePermission(context)
    }

    fun requestStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            TermuxStorageSetupManager.requestStoragePermission(context)
        } else {
            storageLegacyLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    val textPrimary = MaterialTheme.colorScheme.onSurface
    val textSecondary = MaterialTheme.colorScheme.onSurfaceVariant
    val allowedCount = listOf(hasNotification, hasStorage, hasAudio).count { it }
    val progress by animateFloatAsState(
        allowedCount / 3f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AntiGemDesign.reducedMotion),
        label = "permProgress"
    )

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(48.dp))

                Icon(
                    imageVector = DsRoundedIcons.Security,
                    contentDescription = null,
                    tint = DsRoundedIcons.foreground(),
                    modifier = Modifier.size(48.dp)
                )

                Spacer(modifier = Modifier.height(24.dp))

                Text(
                    text = stringResource(R.string.app_permissions_dialog_welcome_to_antigem),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    color = textPrimary,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.app_permissions_dialog_allow_a_few_things_so_antigem_can),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = textSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )

                Spacer(modifier = Modifier.height(32.dp))

                // progress
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.app_permissions_dialog_permissions),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = stringResource(R.string.app_permissions_dialog_of_3_allowed, allowedCount.toString()),
                        fontSize = 12.5.sp,
                        color = textSecondary
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                DsProgress(
                    progress = progress,
                    tone = DsStatusTone.SUCCESS,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(16.dp))

                DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                    PermissionRow(
                        icon = DsRoundedIcons.Notifications,
                        title = stringResource(R.string.app_permissions_notifications_title),
                        subtitle = stringResource(R.string.app_permissions_notifications_subtitle),
                        required = true,
                        isGranted = hasNotification,
                        onAllow = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                hasNotification = PermissionUtils.hasNotificationPermission(context)
                            }
                        }
                    )
                    DsInsetDivider()
                    PermissionRow(
                        icon = DsRoundedIcons.Folder,
                        title = stringResource(R.string.app_permissions_files_title),
                        subtitle = stringResource(R.string.app_permissions_files_subtitle),
                        required = false,
                        isGranted = hasStorage,
                        onAllow = { requestStorage() }
                    )
                    DsInsetDivider()
                    PermissionRow(
                        icon = DsRoundedIcons.Mic,
                        title = stringResource(R.string.app_permissions_microphone_title),
                        subtitle = stringResource(R.string.app_permissions_microphone_subtitle),
                        required = false,
                        isGranted = hasAudio,
                        onAllow = { audioLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.app_permissions_dialog_you_can_change_these_anytime_in_android),
                    fontSize = 12.sp,
                    color = textSecondary.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(24.dp))
            }

            // continue
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                ai.antigem.ui.designsystem.DsExpandableContent(expanded = !hasNotification) {
                    Text(
                        text = stringResource(R.string.app_permissions_dialog_allow_notifications_to_continue),
                        fontSize = 12.5.sp,
                        color = textSecondary,
                        modifier = Modifier.padding(bottom = 10.dp)
                    )
                }
                DsButton(
                    text = stringResource(R.string.app_permissions_dialog_continue),
                    onClick = onDismissOrCompleted,
                    enabled = hasNotification,
                    modifier = Modifier.fillMaxWidth(),
                    minHeight = AntiGemDesign.sizes.primaryPillHeight
                )
            }
        }
    }
}

/** One permission: icon, title, a short line, and an Allow button (a check once it is allowed). */
@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    required: Boolean,
    isGranted: Boolean,
    onAllow: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(imageVector = icon, contentDescription = null,
            tint = DsRoundedIcons.foreground(), modifier = Modifier.size(DsRoundedIcons.settingsSize))
        Spacer(modifier = Modifier.width(AntiGemDesign.spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (required && !isGranted) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.app_permissions_dialog_required),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        if (isGranted) {
            Icon(
                imageVector = DsRoundedIcons.Check,
                contentDescription = stringResource(R.string.app_permissions_dialog_allowed),
                tint = AppColors.success,
                modifier = Modifier.size(DsRoundedIcons.settingsSize)
            )
        } else {
                DsButton(
                    text = stringResource(R.string.app_permissions_dialog_allow),
                    onClick = onAllow,
                    kind = DsButtonKind.SECONDARY,
                    minHeight = AntiGemDesign.sizes.touchTarget
                )
        }
    }
}
