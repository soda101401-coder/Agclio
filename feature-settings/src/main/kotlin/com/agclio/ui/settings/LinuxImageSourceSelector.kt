package com.agclio.ui.settings
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Spacer
import com.agclio.ui.designsystem.DsHairlineDivider

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.agclio.core.resources.R
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.LinuxImageSourcePreference
import com.agclio.data.local.LinuxInstallPhase
import com.agclio.data.local.LinuxTerminalRuntime
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.agclio.ui.designsystem.DsInsetDivider
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role

@Composable
internal fun linuxImageSourceLabel(preference: LinuxImageSourcePreference): String = stringResource(
    when (preference) {
        LinuxImageSourcePreference.AUTO -> R.string.linux_image_source_auto
        LinuxImageSourcePreference.ALIYUN -> R.string.linux_image_source_aliyun
        LinuxImageSourcePreference.HUAWEI_CLOUD -> R.string.linux_image_source_huawei
        LinuxImageSourcePreference.TSINGHUA -> R.string.linux_image_source_tsinghua
        LinuxImageSourcePreference.BFSU -> R.string.linux_image_source_bfsu
        LinuxImageSourcePreference.DOCKER_HUB -> R.string.linux_image_source_docker_hub
        LinuxImageSourcePreference.GCR -> R.string.linux_image_source_gcr
        LinuxImageSourcePreference.CANONICAL -> R.string.linux_image_source_canonical
        LinuxImageSourcePreference.LINUX_CONTAINERS -> R.string.linux_image_source_lxc
    }
)

@Composable
internal fun LinuxImageSourceSelectorCard(
    distro: LinuxTerminalRuntime,
    selected: LinuxImageSourcePreference,
    enabled: Boolean,
    onSelect: (LinuxImageSourcePreference) -> Unit,
    modifier: Modifier = Modifier,
    onImportLocalArchive: ((LinuxTerminalRuntime, android.net.Uri) -> Unit)? = null,
) {
    var importDistro by rememberSaveable { mutableStateOf<LinuxTerminalRuntime?>(null) }
    val archivePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = importDistro
        importDistro = null
        if (target != null && uri != null) onImportLocalArchive?.invoke(target, uri)
    }
    val options = remember(distro) { LinuxEnvironmentManager.availableImageSources(distro) }
    val effectiveSelected = if (selected in options) selected else LinuxImageSourcePreference.AUTO
    var expanded by rememberSaveable(distro.name) { mutableStateOf(false) }

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        DsSettingsRow(
            title = stringResource(R.string.linux_image_source_title),
            subtitle = linuxImageSourceLabel(effectiveSelected),
            icon = DsRoundedIcons.Download,
            enabled = enabled,
            expanded = expanded && enabled,
            onClick = { if (enabled) expanded = !expanded },
        )
        DsExpandableContent(expanded = expanded && enabled) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
            ) {
                options.forEachIndexed { idx, option ->
                    val isSelected = option == effectiveSelected
                    DsInsetDivider(startIndent = if (idx == 0) 54.dp else 16.dp)
                    DsSettingsRow(
                        title = linuxImageSourceLabel(option),
                        modifier = Modifier.semantics {
                            role = Role.RadioButton
                            this.selected = isSelected
                        },
                        trailing = {
                            if (isSelected) {
                                Icon(
                                    imageVector = DsRoundedIcons.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurface,
                                )
                            } else {
                                Spacer(Modifier.size(24.dp))
                            }
                        },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        },
                    )
                }
                DsInsetDivider(startIndent = 16.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AgclioDesign.spacing.lg,
                            vertical = AgclioDesign.spacing.sm,
                        ),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (effectiveSelected == LinuxImageSourcePreference.AUTO) {
                        Hint(stringResource(R.string.linux_image_source_auto_subtitle))
                    }
                    Hint(stringResource(R.string.linux_image_source_verified_hint))
                }
            }
        }
        if (onImportLocalArchive != null) {
            DsInsetDivider(startIndent = 54.dp)
            DsSettingsRow(
                title = stringResource(R.string.linux_import_local_archive_title),
                subtitle = stringResource(R.string.linux_import_local_archive_subtitle),
                icon = DsRoundedIcons.Folder,
                enabled = enabled,
                onClick = {
                    importDistro = distro
                    archivePicker.launch(arrayOf("*/*"))
                },
            )
        }
    }
}
