package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsSectionHeader

import ai.antigem.ui.designsystem.DsSettingsRow

import ai.antigem.ui.designsystem.DsSettingsGroup

import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.app.ActivityManager
import android.app.usage.StorageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.storage.StorageManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.isSystemInDarkThemeRobust
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ManageSpaceActivity : ComponentActivity() {

    private val authPreferences: AuthPreferences by lazy { AuthPreferences.getInstance(applicationContext) }

    companion object {
        fun getComponentName(context: Context): ComponentName {
            return ComponentName(context, ManageSpaceActivity::class.java)
        }

        fun isShieldEnabled(context: Context): Boolean {
            return try {
                val state = context.packageManager.getComponentEnabledSetting(getComponentName(context))
                state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                        state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            } catch (_: Exception) {
                true
            }
        }

        fun setShieldEnabled(context: Context, enabled: Boolean) {
            try {
                val newState = if (enabled) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                context.packageManager.setComponentEnabledSetting(
                    getComponentName(context),
                    newState,
                    PackageManager.DONT_KILL_APP
                )
            } catch (e: Exception) {
                android.util.Log.e("ManageSpaceActivity", "Failed to update ManageSpaceActivity enabled state: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val initialThemeMode = remember { authPreferences.getThemeModeSync() }
            val themeMode by authPreferences.themeMode.collectAsState(initial = initialThemeMode)
            val isSystemDark = isSystemInDarkThemeRobust()
            val useDarkTheme = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> isSystemDark
            }

            GeminiTheme(darkTheme = useDarkTheme) {
                ai.antigem.ui.components.AppNotificationHost {
                ManageSpaceScreen(
                    onBack = { finish() },
                    onFactoryReset = {
                        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                        am?.clearApplicationUserData()
                    }
                )
                }
            }
        }
    }
}

@Composable
internal fun ManageSpaceScreen(
    onBack: () -> Unit,
    onFactoryReset: () -> Unit,
    showHeader: Boolean = true
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    var cacheBytes by remember { mutableLongStateOf(0L) }
    var totalDataBytes by remember { mutableLongStateOf(0L) }
    var isCalculating by remember { mutableStateOf(true) }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var showResetPasswordDialog by remember { mutableStateOf(false) }
    var resetPasswordInput by remember { mutableStateOf("") }

    fun refreshSizes() {
        scope.launch(Dispatchers.IO) {
            isCalculating = true
            var cache = 0L
            var total = 0L
            var calculatedViaStats = false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val storageStatsManager = context.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager
                    if (storageStatsManager != null) {
                        val stats = storageStatsManager.queryStatsForPackage(
                            StorageManager.UUID_DEFAULT,
                            context.packageName,
                            Process.myUserHandle()
                        )
                        cache = stats.cacheBytes
                        total = stats.dataBytes + stats.appBytes
                        calculatedViaStats = true
                    }
                } catch (e: Exception) {
                    android.util.Log.w("ManageSpaceActivity", "StorageStatsManager query failed: ${e.message}")
                }
            }

            if (!calculatedViaStats) {
                fun dirSize(dir: File?): Long {
                    if (dir == null || !dir.exists()) return 0L
                    var s = 0L
                    try {
                        dir.walkTopDown()
                            .onEnter { file ->
                                try {
                                    !java.nio.file.Files.isSymbolicLink(file.toPath())
                                } catch (_: Exception) {
                                    true
                                }
                            }
                            .forEach { file ->
                                try {
                                    if (file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath())) {
                                        s += file.length()
                                    }
                                } catch (_: Exception) {}
                            }
                    } catch (_: Exception) {}
                    return s
                }

                try {
                    cache = dirSize(context.cacheDir) + dirSize(context.codeCacheDir)
                    val dataDir = context.dataDir
                    total = if (dataDir != null && dataDir.exists()) {
                        dirSize(dataDir)
                    } else {
                        dirSize(context.filesDir) + cache
                    }
                } catch (_: Exception) {}
            }

            withContext(Dispatchers.Main) {
                cacheBytes = cache
                totalDataBytes = total
                isCalculating = false
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshSizes()
    }

    val scroll = rememberScrollState()
    val content: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll)
                .then(if (showHeader) Modifier.padding(SettingsDesign.PageGutter) else Modifier),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
        ) {
            DsSectionHeader(stringResource(R.string.manage_space_activity_total_app_footprint))
            DsSettingsGroup(2) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_total_app_footprint),
                        icon = Icons.Outlined.Storage,
                        trailingText = if (isCalculating) stringResource(R.string.manage_space_activity_calculating_storage)
                            else Formatter.formatFileSize(context, totalDataBytes)
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_temporary_cache),
                        icon = Icons.Outlined.CleaningServices,
                        trailingText = if (isCalculating) null else Formatter.formatFileSize(context, cacheBytes)
                    )
                }
            }
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.manage_space_activity_clear_temporary_cache),
                    icon = Icons.Outlined.CleaningServices,
                    enabled = !isCalculating,
                    onClick = {
                        isCalculating = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                context.cacheDir.deleteRecursively()
                                context.codeCacheDir.deleteRecursively()
                            } catch (_: Exception) {}
                            refreshSizes()
                        }
                    }
                )
            }
            Hint(stringResource(R.string.manage_space_activity_safe_to_clear_removes_temporary_logs_and))
            DsSectionHeader(stringResource(R.string.manage_space_activity_danger_zone_factory_reset))
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.manage_space_activity_wipe_all_app_data),
                    icon = Icons.Outlined.DeleteForever,
                    destructive = true,
                    showChevron = true,
                    onClick = { showResetConfirmation = true }
                )
            }
            Hint(stringResource(R.string.manage_space_activity_performs_a_complete_wipe_of_all_app))
        }
    }
    if (showHeader) DsPageFrame(
        header = { SettingsTopBar(stringResource(R.string.settings_dialog_open_space_manager_preview), onBack, scrolled = scroll.value > 0) }
    ) { content() }
    else content()

    if (showResetConfirmation) {
        DsConfirmDialog(
            title = stringResource(R.string.manage_space_activity_confirm_full_reset),
            message = stringResource(R.string.manage_space_activity_are_you_sure_you_want_to_wipe),
            confirmLabel = stringResource(R.string.manage_space_activity_proceed_to_confirmation),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                showResetConfirmation = false
                resetPasswordInput = ""
                showResetPasswordDialog = true
            },
            onDismiss = { showResetConfirmation = false },
            destructive = true
        )
    }

    if (showResetPasswordDialog) {
        val isMatch = resetPasswordInput.trim() == "iknowwhatiamdoing"
        DsConfirmDialog(
            title = stringResource(R.string.manage_space_activity_confirm_destruction),
            message = stringResource(R.string.manage_space_activity_to_confirm_and_permanently_wipe_all_app),
            confirmLabel = stringResource(R.string.manage_space_activity_delete_everything),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                if (isMatch) {
                    showResetPasswordDialog = false
                    resetPasswordInput = ""
                    onFactoryReset()
                }
            },
            onDismiss = {
                showResetPasswordDialog = false
                resetPasswordInput = ""
            },
            destructive = true,
            confirmEnabled = isMatch
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = "iknowwhatiamdoing",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            DsTextField(
                value = resetPasswordInput,
                onValueChange = { resetPasswordInput = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                isError = resetPasswordInput.isNotEmpty() && !isMatch
            )
        }
    }
}
