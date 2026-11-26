package ai.antigem.ui.models

import ai.antigem.core.resources.R
import ai.antigem.domain.model.QuotaWindowUi
import kotlinx.coroutines.launch
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Close
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsSearch
import ai.antigem.ui.settings.SettingsTopBar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.ui.graphics.vector.ImageVector
import ai.antigem.ui.components.ModelBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ModelCorner = 22.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelChoiceSheet(
    onDismiss: () -> Unit,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    modelCount: Int,
    actions: @Composable RowScope.() -> Unit = {},
    content: LazyListScope.(query: String, noMatches: String, choose: (() -> Unit) -> Unit) -> Unit
) {
    val colors = SettingsDesign.colors(isAppInDarkTheme(), MaterialTheme.colorScheme)
    var query by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val canSearch = modelCount > 15
    LaunchedEffect(canSearch) {
        if (!canSearch) {
            searchOpen = false
            query = ""
        }
    }
    val noMatches = stringResource(R.string.model_choice_no_matches)
    val composerWidth = ai.antigem.ui.components.LocalChatComposerWidth.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    var closing by remember { mutableStateOf(false) }
    val choose: (() -> Unit) -> Unit = { applySelection ->
        if (!closing) {
            closing = true
            applySelection()
            scope.launch {
                sheetState.hide()
                if (!sheetState.isVisible) dismiss() else closing = false
            }
        }
    }
    MaterialTheme(colorScheme = colors) {
        ModalBottomSheet(
            modifier = if (composerWidth != null) Modifier else Modifier.padding(horizontal = SettingsDesign.PageGutter),
            sheetMaxWidth = composerWidth ?: 640.dp,
            onDismissRequest = { if (!closing) dismiss() },
            sheetState = sheetState,
            containerColor = colors.background,
            contentColor = colors.onBackground,
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(ai.antigem.theme.AntiGemDesign.radii.composer),
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) }
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .fillMaxHeight(0.86f)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = SettingsDesign.PageGutter)
            ) {
                SettingsTopBar(
                    title = stringResource(R.string.main_ui_select_model),
                    onBack = { choose {} }
                ) {
                    actions()
                    if (canSearch) {
                        IconButton(onClick = {
                            searchOpen = !searchOpen
                            if (!searchOpen) query = ""
                        }, enabled = !closing) {
                            Icon(
                                if (searchOpen) Icons.Outlined.Close else Icons.Outlined.Search,
                                stringResource(R.string.open_code_model_sheet_search_models_or_providers),
                                tint = colors.onSurfaceVariant
                            )
                        }
                    }
                    IconButton(onClick = onRefresh, enabled = !refreshing && !closing) {
                        if (refreshing) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Outlined.Refresh, stringResource(R.string.agent_sheet_ui_refresh),
                                tint = colors.onSurfaceVariant)
                        }
                    }
                }
                if (canSearch && searchOpen) {
                    SettingsSearch(
                        query, { query = it },
                        hint = stringResource(R.string.open_code_model_sheet_search_models_or_providers),
                        modifier = Modifier.padding(bottom = 12.dp),
                        focusedBorderColor = Color.Transparent
                    )
                }
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f).selectableGroup(),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    content(if (canSearch && searchOpen) query.trim() else "", noMatches, choose)
                }
            }
        }
    }
}

internal fun modelMatches(query: String, vararg fields: String): Boolean =
    query.isEmpty() || fields.any { it.contains(query, ignoreCase = true) }

@Composable
internal fun ModelChoiceGroupLabel(
    title: String,
    count: Int,
    first: Boolean,
    windows: List<QuotaWindowUi> = emptyList(),
    footer: (@Composable () -> Unit)? = null
) {
    Column(
        Modifier.fillMaxWidth().padding(top = if (first) 0.dp else SettingsDesign.GroupSpacing, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            Text(title, Modifier.weight(1f), color = color, fontSize = 14.sp)
            Text(stringResource(R.string.main_ui_models, count), color = color, fontSize = 13.sp)
        }
        if (windows.isNotEmpty() || footer != null) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                windows.forEach { QuotaMeter(it) }
                if (windows.isNotEmpty() && footer != null) {
                    ai.antigem.ui.designsystem.DsHairlineDivider()
                }
                footer?.invoke()
            }
        }
    }
}

@Composable
internal fun ModelChoiceRow(
    title: String,
    description: String,
    index: Int,
    count: Int,
    selected: Boolean,
    onSelect: () -> Unit,
    enabled: Boolean = true,
    warning: Boolean = false,
    expandable: Boolean = false,
    expanded: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    extra: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val haptic = LocalHapticFeedback.current
    val reducedMotion = AntiGemDesign.reducedMotion
    val selectedFill by animateColorAsState(
        targetValue = if (selected) dsSoftSelectedFill() else Color.Transparent,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "model_selection_fill"
    )
    // Zero inner radius and zero row gap preserve a continuous lazy-list group.
    Column(
        Modifier.fillMaxWidth()
            .clip(SettingsDesign.groupShape(index, count, ModelCorner, 0.dp))
            .background(colors.surface)
            .padding(top = if (index == 0) 4.dp else 0.dp, bottom = if (index == count - 1) 4.dp else 0.dp)
    ) {
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 1.dp)
                .pressScaleFeedback(interaction, pressedScale = 0.98f)
                .clip(RoundedCornerShape(16.dp))
                .background(selectedFill)
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    interactionSource = interaction,
                    indication = null,
                    onClick = {
                        if (!selected) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect()
                    }
                )
                .heightIn(min = if (description.isBlank()) 56.dp else 64.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (leading != null) leading()
            else ModelBrandLogo(modelId = title, displayName = title, size = 24.dp, tone = BrandLogoTone.BrandColor)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = colors.onSurface, fontSize = 15.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, lineHeight = 20.sp)
                if (description.isNotBlank()) Text(
                    description, color = if (warning) ai.antigem.theme.QuotaAmber else colors.onSurfaceVariant,
                    fontSize = 12.5.sp, lineHeight = 17.sp
                )
            }
            when {
                selected -> Icon(Icons.Outlined.Check, null, Modifier.size(20.dp), tint = colors.onSurface)
                expandable -> Icon(
                    if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                    null,
                    Modifier.size(20.dp),
                    tint = colors.onSurfaceVariant
                )
            }
        }
        if (extra != null) Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) { extra() }
    }
}

@Composable
internal fun ModelChoiceAction(label: String, icon: ImageVector = Icons.Outlined.Add, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = SettingsDesign.GroupSpacing)
            .clip(RoundedCornerShape(ModelCorner)).background(MaterialTheme.colorScheme.surface)
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp)
            .padding(horizontal = SettingsDesign.PageGutter, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, Modifier.size(24.dp))
        Text(label, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 21.sp)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ModelChoiceMessage(message: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Text(
        message, color = if (error) colors.error else colors.onSurfaceVariant,
        fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.padding(vertical = 12.dp)
    )
}
