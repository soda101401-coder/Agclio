package com.agclio.ui.settings.marketplace

import com.agclio.theme.AgclioDesign
import com.agclio.core.resources.R
import com.agclio.data.agent.extensions.marketplace.SkillsDirectoryItem
import com.agclio.data.agent.extensions.marketplace.SkillsPlazaCatalog
import com.agclio.data.agent.extensions.marketplace.SkillsPlazaCategory
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsKeyValueItem
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.agclio.data.agent.extensions.marketplace.PlazaPicks
import com.agclio.data.agent.extensions.marketplace.PinnedPlazaSkill
import com.agclio.data.agent.extensions.marketplace.SkillsPlazaRepoPreset

private fun PinnedPlazaSkill.asPreset(title: String, description: String, category: SkillsPlazaCategory) =
    SkillsPlazaRepoPreset(id, repo, title, description, category, skillCountHint = 1, pinnedSkill = this)

@Composable
internal fun PlazaSkills(
    q: String,
    skillsSource: SkillsPlazaSource,
    skillsRegion: SkillsRegionFilter,
    installedSkillIds: Set<String>,
    trendingSkills: List<SkillsDirectoryItem>,
    trendingError: String?,
    trendingLoading: Boolean,
    onRetry: () -> Unit,
    showDetail: (PlazaItemDetailSpec?) -> Unit,
    onInspectSkillRepo: (SkillsInstallSheetRequest) -> Unit,
    onNavigateToInstalled: () -> Unit
) {
    val context = LocalContext.current
    when (skillsSource) {
        SkillsPlazaSource.CURATED -> {
            val picks = listOf(
                PlazaPicks.frontendDesign.asPreset("Frontend Design", stringResource(R.string.ext_plaza_frontend), SkillsPlazaCategory.OFFICIAL),
                PlazaPicks.verifyWork.asPreset("Verification Before Completion", stringResource(R.string.ext_plaza_verify), SkillsPlazaCategory.COMMUNITY),
                PlazaPicks.chineseEditing.asPreset("Humanizer-zh", stringResource(R.string.ext_plaza_humanizer), SkillsPlazaCategory.CN_DEV),
                PlazaPicks.htmlSlides.asPreset("Guizang HTML PPT", stringResource(R.string.ext_plaza_html_ppt), SkillsPlazaCategory.CN_DEV),
                PlazaPicks.marpSlides.asPreset("Marp Slide", stringResource(R.string.ext_plaza_marp_slide), SkillsPlazaCategory.COMMUNITY),
                PlazaPicks.posterGenerator.asPreset("Poster Generator", stringResource(R.string.ext_plaza_poster_generator), SkillsPlazaCategory.CN_DEV),
                PlazaPicks.uiUxProMax.asPreset("UI/UX Pro Max", stringResource(R.string.ext_plaza_ui_ux_pro_max), SkillsPlazaCategory.COMMUNITY)
            )
            val matchedSkills = (picks + SkillsPlazaCatalog.curatedRepos).filter { repo ->
                val regionOk = when (skillsRegion) {
                    SkillsRegionFilter.ALL -> true
                    SkillsRegionFilter.CN -> repo.category == SkillsPlazaCategory.CN_DEV
                    SkillsRegionFilter.OFFICIAL -> repo.category == SkillsPlazaCategory.OFFICIAL
                }
                val queryOk = q.isEmpty() || repo.title.lowercase().contains(q) || repo.id.contains(q) ||
                    repo.repo.lowercase().contains(q) || repo.description.lowercase().contains(q)
                regionOk && queryOk
            }
            if (matchedSkills.isEmpty()) {
                DsEmptyState(DsRoundedIcons.Skills, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
            } else {
                DsGroupedCard(Modifier.fillMaxWidth()) {
                    matchedSkills.forEachIndexed { idx, repo ->
                        if (idx > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                        val pin = repo.pinnedSkill
                        val installed = pin != null && pin.id in installedSkillIds
                        val launch = {
                            if (installed) onNavigateToInstalled()
                            else onInspectSkillRepo(SkillsInstallSheetRequest(
                                title = repo.title,
                                sourceRepo = pin?.source ?: repo.repo,
                                preselectSkillId = pin?.id,
                                pinned = pin
                            ))
                        }
                        UnifiedSkillRepoRow(
                            repo = repo,
                            installed = installed,
                            onInstall = launch,
                            onOpenDetail = {
                                showDetail(PlazaItemDetailSpec(
                                    title = repo.title,
                                    subtitle = repo.repo,
                                    description = repo.description,
                                    brandHint = "${repo.id} ${repo.repo} ${repo.title}",
                                    fallbackKind = "skills",
                                    metadata = listOf(
                                        DsKeyValueItem(context.getString(R.string.ext_plaza_detail_type), context.getString(R.string.ext_plaza_type_skill)),
                                        DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), repo.repo, monospace = true)
                                    ),
                                    docsUrl = pin?.source ?: "https://github.com/${repo.repo}",
                                    primaryLabel = context.getString(if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action),
                                    onPrimaryClick = {
                                        if (installed) showDetail(null)
                                        launch()
                                    }
                                ))
                            }
                        )
                    }
                }
            }
        }

        SkillsPlazaSource.TRENDING -> {
            trendingError?.let {
                DsHintBanner(
                    text = it,
                    tone = DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.ext_plaza_retry),
                    onAction = { onRetry() }
                )
            }
            if (trendingLoading && trendingSkills.isEmpty()) {
                DsLoadingRow(stringResource(R.string.ext_plaza_skills_filter_trending))
            } else if (trendingSkills.isEmpty() && !trendingLoading) {
                DsEmptyState(DsRoundedIcons.Skills, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
            } else {
                DsGroupedCard(Modifier.fillMaxWidth()) {
                    trendingSkills.forEachIndexed { i, item ->
                        if (i > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                        val installed = item.skillId.lowercase() in installedSkillIds || item.name.lowercase() in installedSkillIds
                        val installReq = SkillsInstallSheetRequest(
                            title = item.name.ifBlank { item.skillId },
                            sourceRepo = item.sourceRepo,
                            preselectSkillId = item.skillId
                        )
                        TrendingSkillRow(
                            item = item,
                            installed = installed,
                            onInstall = { onInspectSkillRepo(installReq) },
                            onConfigure = onNavigateToInstalled,
                            onOpenDetail = {
                                showDetail(PlazaItemDetailSpec(
                                    title = item.name.ifBlank { item.skillId },
                                    subtitle = item.sourceRepo,
                                    description = "",
                                    brandHint = "trending skills.sh ${item.sourceRepo}",
                                    fallbackKind = "skills",
                                    metadata = listOf(
                                        DsKeyValueItem(context.getString(R.string.ext_plaza_detail_source), "skills.sh"),
                                        DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), item.sourceRepo, monospace = true)
                                    ),
                                    docsUrl = "https://github.com/${item.sourceRepo}",
                                    primaryLabel = context.getString(if (installed) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action),
                                    onPrimaryClick = {
                                        if (installed) {
                                            showDetail(null)
                                            onNavigateToInstalled()
                                        } else {
                                            onInspectSkillRepo(installReq)
                                        }
                                    }
                                ))
                            }
                        )
                    }
                }
            }
        }
    }
}
