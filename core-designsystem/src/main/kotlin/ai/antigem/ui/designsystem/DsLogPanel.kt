package ai.antigem.ui.designsystem

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Embedded logs follow live output until the user scrolls back. The caller owns the log data. */
@Composable
fun DsLogPanel(
    lines: List<String>,
    modifier: Modifier = Modifier,
    minHeight: Dp = 60.dp,
    maxHeight: Dp = 240.dp,
    containerColor: Color = dsGroupedCanvasColor(),
    fillAvailableHeight: Boolean = false,
    lineContent: @Composable (String) -> Unit = { line ->
        Text(line, style = AgclioDesign.typography.codeBlock, color = MaterialTheme.colorScheme.onSurface)
    }
) {
    val state = rememberLazyListState()
    var following by remember { mutableStateOf(true) }
    val connection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f && state.canScrollBackward) {
                    following = false
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress to state.canScrollForward }.collect { (scrolling, canForward) ->
            if (!scrolling && !canForward) following = true
        }
    }
    LaunchedEffect(lines.size, lines.lastOrNull(), following) {
        if (following && lines.isNotEmpty() && !state.isScrollInProgress) {
            state.scrollToItem(lines.lastIndex)
            state.layoutInfo.visibleItemsInfo.lastOrNull()?.let { state.scrollBy(it.size.toFloat()) }
        }
    }
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxWidth()
                .then(if (fillAvailableHeight) Modifier.weight(1f) else Modifier)
                .heightIn(min = minHeight, max = maxHeight)
                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                .background(containerColor)
                .nestedScroll(connection),
            contentPadding = PaddingValues(AgclioDesign.spacing.sm)
        ) {
            items(lines) { line -> lineContent(line) }
        }
        DsExpandableContent(expanded = !following) {
            DsButton(stringResource(R.string.chat_screen_jump_to_bottom), onClick = { following = true },
                kind = DsButtonKind.TEXT)
        }
    }
}

/** Selectable text logs preserve full-text copying and optional horizontal reading. */
@Composable
fun DsTextLogPanel(
    text: String,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 240.dp,
    horizontal: Boolean = false
) {
    val state = rememberScrollState()
    val horizontalState = rememberScrollState()
    var following by remember { mutableStateOf(true) }
    val connection = remember(state) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f && state.canScrollBackward) {
                    following = false
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress to state.canScrollForward }.collect { (scrolling, canForward) ->
            if (!scrolling && !canForward) following = true
        }
    }
    LaunchedEffect(text, state.maxValue, following) {
        if (following && state.maxValue != Int.MAX_VALUE && !state.isScrollInProgress) {
            state.scrollTo(state.maxValue)
        }
    }
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Box(Modifier.fillMaxWidth().heightIn(max = maxHeight)
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(dsGroupedCanvasColor())
            .nestedScroll(connection)
            .verticalScroll(state)
            .then(if (horizontal) Modifier.horizontalScroll(horizontalState) else Modifier)
            .padding(AgclioDesign.spacing.sm)) {
            SelectionContainer {
                Text(text, style = AgclioDesign.typography.codeBlock,
                    color = MaterialTheme.colorScheme.onSurface, softWrap = !horizontal)
            }
        }
        DsExpandableContent(expanded = !following) {
            DsButton(stringResource(R.string.chat_screen_jump_to_bottom), onClick = { following = true },
                kind = DsButtonKind.TEXT)
        }
    }
}
