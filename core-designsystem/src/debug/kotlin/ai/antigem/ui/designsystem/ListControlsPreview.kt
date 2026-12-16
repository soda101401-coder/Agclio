package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.GeminiTheme
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "List controls · Light", widthDp = 400, heightDp = 780, showBackground = true)
@Preview(name = "List controls · Dark", widthDp = 400, heightDp = 780, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun ListControlsPreview() {
    val dark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = dark) {
        val initial = listOf("projects", "Agclio", "toolchains", "config.json", "README.md", "AGENTS.md")
        var files by remember { mutableStateOf(initial) }
        var selecting by remember { mutableStateOf(false) }
        var selected by remember { mutableStateOf(setOf<String>()) }
        var menu by remember { mutableStateOf<String?>(null) }
        var searching by remember { mutableStateOf(false) }
        var query by remember { mutableStateOf("") }
        var confirm by remember { mutableStateOf(false) }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        val visibleFiles = files.filter { it.contains(query, ignoreCase = true) }
        Surface(color = dsGroupedCanvasColor()) {
            Column(Modifier.fillMaxSize()) {
                DsTopBar(
                    title = if (selecting) "已选择 ${selected.size} 项" else "主目录",
                    navigationIcon = if (selecting) DsIconKind.Close.vector else DsIconKind.Back.vector,
                    navigationDescription = if (selecting) "退出多选" else "返回",
                    onNavigateBack = { selecting = false; selected = emptySet(); searching = false; query = "" },
                    scrolled = listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
                ) {
                    if (selecting) {
                        DsIconButton(DsIconKind.SelectAll.vector, "全选", onClick = {
                            selected = if (selected.containsAll(visibleFiles)) emptySet() else visibleFiles.toSet()
                        })
                    } else {
                        DsIconButton(DsIconKind.Search.vector, "搜索", onClick = { searching = !searching; query = "" })
                        DsIconButton(DsIconKind.SelectAll.vector, "进入多选", onClick = { selecting = true })
                    }
                }
                if (searching && !selecting) DsSearchField(query, { query = it }, "搜索文件", "清空搜索",
                    modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(), state = listState,
                    contentPadding = PaddingValues(AgclioDesign.spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    item {
                        DsSectionHeader(
                            "文件与文件夹",
                            "${visibleFiles.size} 项",
                            modifier = Modifier.padding(bottom = AgclioDesign.spacing.sm)
                        )
                    }
                    itemsIndexed(visibleFiles, key = { _, file -> file }) { index, file ->
                        DsGroupedListRow(
                            index = index,
                            count = visibleFiles.size,
                            modifier = dsObjectItemMotion()
                        ) {
                            DsObjectRow(
                                title = file, subtitle = if ('.' in file) "2.4 KB · 今天" else "8 个项目",
                                onClick = { menu = file },
                                onLongClick = { selecting = true; selected = setOf(file) },
                                selectionMode = selecting, selected = file in selected,
                                onSelectedChange = { value -> selected = if (value) selected + file else selected - file },
                                leading = { DsIcon(if ('.' in file) DsIconKind.File else DsIconKind.Folder, size = AgclioDesign.iconSizes.lg) },
                                trailing = {
                                    Box {
                                        DsIconButton(DsIconKind.More.vector, "更多", onClick = { menu = file })
                                        DsAnchoredPopup(expanded = menu == file, onDismissRequest = { menu = null }) {
                                            DsActionItem(text = { Text("选择") }, onClick = {
                                                menu = null; selecting = true; selected = setOf(file)
                                            })
                                        }
                                    }
                                }
                            )
                        }
                    }
                    item {
                        Spacer(Modifier.height(AgclioDesign.spacing.lg))
                        DsSectionHeader("紧凑列表")
                        DsGroupedCard {
                            DsCompactRow("src", onClick = {}, leading = { DsIcon(DsIconKind.Folder) })
                            DsCompactRow("MainActivity.kt", onClick = {}, leading = { DsIcon(DsIconKind.File) })
                        }
                    }
                }
                DsSelectionToolbar(
                    visible = selecting,
                    actions = listOf(
                        DsSelectionAction(DsIconKind.Copy, "复制", { selecting = false; selected = emptySet() }, enabled = selected.isNotEmpty()),
                        DsSelectionAction(DsIconKind.Delete, "删除", { confirm = true }, destructive = true, enabled = selected.isNotEmpty())
                    ),
                    modifier = Modifier.padding(AgclioDesign.spacing.lg)
                )
            }
            if (confirm) DsConfirmDialog(
                title = "删除文件？", message = "删除选中的 ${selected.size} 个示例文件。",
                confirmLabel = "删除", dismissLabel = "取消", destructive = true,
                onDismiss = { confirm = false },
                onConfirm = { files = files.filterNot { it in selected }; selected = emptySet(); selecting = false; confirm = false }
            )
        }
    }
}
