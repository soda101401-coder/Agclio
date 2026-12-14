package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.files.ExplorerPrefs
import ai.antigem.data.files.ExplorerRoot
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.bounceWhenNotScrollable
import ai.antigem.ui.components.rememberBouncyOverscrollEffect
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged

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
    var places by remember(state.side) { mutableStateOf<Pair<String, List<ExplorerRoot>>?>(null) }
    var retry by remember(state.side) { mutableIntStateOf(0) }
    val roots = places?.second.orEmpty()
    val failed = places?.let { (home, entries) -> home.isBlank() && entries.isEmpty() } == true
    val projects = state.projects
    val recent = remember(roots, projects, state.path) {
        ExplorerPrefs.recentFolders().filter { r ->
            roots.none { it.path == r } && projects.none { it.path == r }
        }
    }
    val listState = rememberLazyListState()
    val listBounce = rememberBouncyOverscrollEffect()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val listBottomPadding = maxOf(bottomOverlayPadding, navBottom) + 16.dp

    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
            .distinctUntilChanged()
            .collect { state.contentScrolled = it }
    }

    LaunchedEffect(state.side, retry) {
        places = try {
            state.src().roots()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "" to emptyList()
        }
    }

    Box(modifier.fillMaxSize()) {
        DsMorphingContent(
            targetState = places == null && projects.isEmpty() && recent.isEmpty(),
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
                    overscrollEffect = listBounce,
                    modifier = Modifier
                        .fillMaxSize()
                        .bounceWhenNotScrollable(listBounce),
                    contentPadding = PaddingValues(
                        start = AgclioDesign.spacing.md,
                        end = AgclioDesign.spacing.md,
                        top = topOverlayPadding + AgclioDesign.spacing.xs,
                        bottom = listBottomPadding
                    ),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (failed) {
                        item(key = "places_error") {
                            DsHintBanner(
                                text = stringResource(R.string.explorer_places_load_failed),
                                tone = DsStatusTone.DANGER,
                                actionLabel = stringResource(R.string.shared_tools_retry),
                                onAction = {
                                    places = null
                                    retry++
                                }
                            )
                        }
                    } else if (places != null && roots.isEmpty() && projects.isEmpty() && recent.isEmpty()) {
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
