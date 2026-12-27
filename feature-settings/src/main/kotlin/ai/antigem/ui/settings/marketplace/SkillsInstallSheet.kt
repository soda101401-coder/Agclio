package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.data.agent.extensions.marketplace.PinnedPlazaSkill
import ai.antigem.data.skills.AgentSkillsClient
import ai.antigem.data.skills.RepoSkillsInspectResponse
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal data class SkillsInstallSheetRequest(
    val title: String,
    val sourceRepo: String,
    val preselectSkillId: String? = null,
    val pinned: PinnedPlazaSkill? = null
)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun SkillsRepoInstallBottomSheet(
    request: SkillsInstallSheetRequest,
    skillsTarget: AgentSkillsClient.Target,
    onDismiss: () -> Unit,
    onInstalled: (Int) -> Unit,
    onOpenServers: () -> Unit = {}
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember(request.sourceRepo) { mutableStateOf(true) }
    var installing by remember(request.sourceRepo) { mutableStateOf(false) }
    var inspectError by remember(request.sourceRepo) { mutableStateOf<String?>(null) }
    var response by remember(request.sourceRepo) { mutableStateOf<RepoSkillsInspectResponse?>(null) }
    val selectedPaths = remember(request, skillsTarget) { mutableStateMapOf<String, Boolean>() }

    suspend fun runInspect() {
        loading = true
        inspectError = null
        selectedPaths.clear()
        response = null
        AgentSkillsClient.inspect(null, request.sourceRepo, skillsTarget)
            .mapCatching { result ->
                request.pinned?.let { pin ->
                    val entry = result.skills.singleOrNull()
                    check(entry != null && pin.matches(result.repo, result.ref, entry.path, entry.id)) {
                        context.getString(R.string.ext_plaza_skill_mismatch)
                    }
                }
                result
            }
            .onSuccess { res ->
                response = res
                val match = res.skills.singleOrNull {
                    ai.antigem.data.agent.extensions.marketplace.plazaSelectSkill(
                        request.preselectSkillId, it.id, it.name, it.path
                    )
                }
                if (match != null && !match.exists) selectedPaths[match.path] = true
            }
            .onFailure { err ->
                if (err is CancellationException) throw err
                inspectError = err.message ?: err.javaClass.simpleName
            }
        loading = false
    }

    LaunchedEffect(request.sourceRepo, skillsTarget) { runInspect() }

    val pickedPaths = selectedPaths.filterValues { it }.keys.toList()

    DsBottomSheet(onDismiss = onDismiss, dismissible = !installing) {
        DsSheetScrollColumn(
            contentPadding = PaddingValues(horizontal = AgclioDesign.spacing.xl, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Text(
                text = request.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = request.sourceRepo,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            when {
                loading -> DsLoadingRow(label = request.sourceRepo)
                inspectError != null -> {
                    DsHintBanner(
                        text = stringResource(R.string.skills_install_inspect_failed_summary),
                        tone = DsStatusTone.DANGER
                    )
                    DsButton(
                        text = stringResource(R.string.ext_plaza_retry),
                        onClick = { scope.launch { runInspect() } },
                        kind = DsButtonKind.SECONDARY,
                        size = DsButtonSize.COMPACT
                    )
                    var detailExpanded by remember { mutableStateOf(false) }
                    DsDisclosureHeader(
                        title = stringResource(R.string.skills_install_error_details_title),
                        expanded = detailExpanded,
                        onToggle = { detailExpanded = !detailExpanded },
                        compact = true
                    )
                    DsExpandableContent(expanded = detailExpanded) {
                        Text(
                            text = inspectError.orEmpty(),
                            style = AgclioDesign.typography.codeInline,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                response?.skills.isNullOrEmpty() -> {
                    DsEmptyState(
                        icon = DsRoundedIcons.Skills,
                        title = stringResource(R.string.ext_plaza_empty_results),
                        kind = DsEmptyStateKind.INLINE
                    )
                }
                else -> {
                    val skills = response?.skills.orEmpty()
                    Column(modifier = Modifier.fillMaxWidth()) {
                        skills.forEachIndexed { index, skill ->
                            if (index > 0) ai.antigem.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            val checked = selectedPaths[skill.path] == true
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !installing && !skill.exists) { selectedPaths[skill.path] = !checked }
                                    .semantics {
                                        role = Role.Checkbox
                                        toggleableState = ToggleableState(checked)
                                    }
                                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                            ) {
                                DsCheckbox(
                                    checked = checked,
                                    onCheckedChange = { selectedPaths[skill.path] = it },
                                    modifier = Modifier.semantics { hideFromAccessibility() },
                                    enabled = !installing && !skill.exists
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = skill.name.ifBlank { skill.id },
                                        style = AgclioDesign.typography.rowTitle,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (skill.description.isNotBlank()) {
                                        Text(
                                            text = skill.description,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            DsActionPair(
                secondaryLabel = stringResource(R.string.ext_plaza_cancel),
                primaryLabel = stringResource(R.string.ext_plaza_skills_install_all, pickedPaths.size),
                onSecondary = onDismiss,
                secondaryEnabled = !installing,
                primaryEnabled = !loading && !installing && pickedPaths.isNotEmpty(),
                primaryLoading = installing,
                onPrimary = submit@{
                    if (pickedPaths.isEmpty() || installing) return@submit
                    installing = true
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        AgentSkillsClient.install(
                            agent = null,
                            source = request.sourceRepo,
                            paths = pickedPaths,
                            replace = false,
                            target = skillsTarget
                        )
                            .onSuccess {
                                if (it.installed.isEmpty()) plazaToast(context.getString(R.string.ext_plaza_unconfirmed), ok = false)
                                else onInstalled(it.installed.size)
                            }
                            .onFailure { err ->
                                if (err is CancellationException) throw err
                                plazaToast(err.message ?: request.sourceRepo, ok = false)
                            }
                        installing = false
                    }
                }
            )
            Spacer(Modifier.height(AgclioDesign.spacing.sm))
        }
    }
}
