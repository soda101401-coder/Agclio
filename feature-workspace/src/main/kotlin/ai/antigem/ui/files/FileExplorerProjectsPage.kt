package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.files.ExplorerPrefs
import ai.antigem.data.files.ExplorerSide
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.rememberBouncyLazyScroll
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Full-screen sibling tab page for the bottom dock's "Projects" tab.
 * Renders inside the explorer's material source so the floating top bar and bottom dock capsule
 * stay persistent while switching between Home and Projects.
 */
@Composable
internal fun FileExplorerProjectsPage(
    state: FileExplorerState,
    topOverlayPadding: Dp,
    bottomOverlayPadding: Dp,
    onOpenPath: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val (roots, loading, failed, retry) = rememberExplorerPlaces(state)
    val projects = state.projects
    val recent = remember(roots, projects, state.path) {
        ExplorerPrefs.recentFolders().filter { r ->
            roots.none { it.path == r } && projects.none { it.path == r }
        }
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val listBounce = rememberBouncyLazyScroll(listState)
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val listBottomPadding = maxOf(bottomOverlayPadding, navBottom) + 16.dp
    val showNewProjectCard = state.newProjectOpen && state.onProjectCreated != null && state.side == ExplorerSide.BRIDGE
    var newProjectName by remember(showNewProjectCard) { mutableStateOf("") }
    var newProjectTemplate by remember(showNewProjectCard) { mutableStateOf("python") }
    var creatingProject by remember(showNewProjectCard) { mutableStateOf(false) }
    var createProjectError by remember(showNewProjectCard) { mutableStateOf<String?>(null) }
    val projectTemplates = listOf(
        "python" to "Python",
        "node" to "Node.js",
        "web" to "Web",
        "kotlin" to "Kotlin",
        "cpp" to "C++",
        "blank" to stringResource(R.string.agclio_file_ui_blank_project)
    )

    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
            .distinctUntilChanged()
            .collect { state.contentScrolled = it }
    }

    Box(modifier.fillMaxSize()) {
        DsMorphingContent(
            targetState = loading && projects.isEmpty() && recent.isEmpty(),
            modifier = Modifier.fillMaxSize(),
            label = "file_explorer_projects_page_state"
        ) { loadingPlaces ->
            if (loadingPlaces) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = topOverlayPadding, bottom = bottomOverlayPadding),
                    contentAlignment = Alignment.Center
                ) {
                    DsLoadingRow(label = stringResource(R.string.explorer_dialogs_loading_places))
                }
            } else {
                LazyColumn(
                    state = listState,
                    overscrollEffect = listBounce.overscrollEffect,
                    userScrollEnabled = listBounce.userScrollEnabled,
                    modifier = Modifier
                        .fillMaxSize()
                        .then(listBounce.modifier),
                    contentPadding = PaddingValues(
                        start = AgclioDesign.spacing.md,
                        end = AgclioDesign.spacing.md,
                        top = topOverlayPadding + AgclioDesign.spacing.xs,
                        bottom = listBottomPadding
                    ),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    item(key = "new_project_card") {
                        DsTopBarExpandCard(
                            expanded = showNewProjectCard,
                            title = stringResource(R.string.explorer_dialogs_new_project),
                            onScrollToTop = { listState.animateScrollToItem(0) },
                            modifier = Modifier.padding(bottom = if (showNewProjectCard) AgclioDesign.spacing.sm else 0.dp),
                            label = "file_explorer_new_project_card"
                        ) {
                            DsTextField(
                                value = newProjectName,
                                onValueChange = { newProjectName = it; createProjectError = null },
                                label = stringResource(R.string.agy_cloud_ui_project_name),
                                singleLine = true,
                                isError = createProjectError != null,
                                supportingText = createProjectError ?: localStorageHint(context, state.side),
                                modifier = Modifier.fillMaxWidth()
                            )
                            DsAnchoredChoiceRow(
                                title = stringResource(R.string.new_project_dialog_choose_template),
                                options = projectTemplates.map { (value, label) -> DsSegmentOption(value, label) },
                                selected = newProjectTemplate,
                                onSelect = { newProjectTemplate = it },
                            )
                            DsActionPair(
                                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                                primaryLabel = if (creatingProject) stringResource(R.string.explorer_dialogs_creating)
                                    else stringResource(R.string.explorer_dialogs_create_open),
                                onSecondary = { if (!creatingProject) state.newProjectOpen = false },
                                onPrimary = {
                                    val callback = state.onProjectCreated ?: return@DsActionPair
                                    creatingProject = true
                                    scope.launch {
                                        val created = IdeApiClient.createProject(
                                            name = newProjectName.trim(),
                                            template = newProjectTemplate,
                                            path = state.path
                                        )
                                        if (created != null) {
                                            state.newProjectOpen = false
                                            callback(created)
                                        } else {
                                            createProjectError = context.getString(R.string.workspace_file_create_project_failed)
                                        }
                                        creatingProject = false
                                    }
                                },
                                secondaryEnabled = !creatingProject,
                                primaryEnabled = newProjectName.isNotBlank() && !creatingProject && !newProjectName.contains('/'),
                                primaryLoading = creatingProject
                            )
                        }
                    }
                    if (failed) {
                        item(key = "places_error") {
                            DsHintBanner(
                                text = stringResource(R.string.explorer_places_load_failed),
                                tone = DsStatusTone.DANGER,
                                actionLabel = stringResource(R.string.shared_tools_retry),
                                onAction = retry
                            )
                        }
                    } else if (!loading && roots.isEmpty() && projects.isEmpty() && recent.isEmpty()) {
                        item(key = "places_empty") {
                            DsEmptyState(
                                icon = DsRoundedIcons.Folder,
                                title = stringResource(R.string.explorer_places_empty)
                            )
                        }
                    }
                    if (projects.isNotEmpty()) {
                        item(key = "section_projects") {
                            SectionLabel(stringResource(R.string.agy_cloud_ui_projects))
                        }
                        items(projects, key = { "p_" + it.path }) { p ->
                            PlaceRow(
                                icon = DsRoundedIcons.Folder,
                                name = p.name,
                                path = p.path,
                                active = state.path.trimEnd('/') == p.path.trimEnd('/')
                            ) { onOpenPath(p.path) }
                        }
                    }
                    if (roots.isNotEmpty()) {
                        item(key = "section_roots") {
                            SectionLabel(stringResource(R.string.explorer_components_places))
                        }
                        items(roots, key = { "r_" + it.path }) { r ->
                            PlaceRow(
                                icon = rootIcon(r.kind),
                                name = r.name,
                                path = r.path,
                                active = state.path.trimEnd('/') == r.path.trimEnd('/'),
                                total = r.total,
                                free = r.free
                            ) { onOpenPath(r.path) }
                        }
                    }
                    if (recent.isNotEmpty()) {
                        item(key = "section_recent") {
                            SectionLabel(stringResource(R.string.explorer_places_recent))
                        }
                        items(recent, key = { "h_$it" }) { p ->
                            PlaceRow(
                                icon = DsRoundedIcons.History,
                                name = p.trimEnd('/').substringAfterLast('/').ifBlank { p },
                                path = p,
                                active = state.path.trimEnd('/') == p.trimEnd('/')
                            ) { onOpenPath(p) }
                        }
                    }
                }
            }
        }
    }
}
