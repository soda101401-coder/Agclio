package ai.antigem.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.dsGroupedRowShape
import ai.antigem.theme.BuiltInThemes
import ai.antigem.theme.ThemeManager

object SettingsDesign {
    val PageGutter = 16.dp
    val GroupSpacing = 24.dp
    val ItemSpacing = 2.dp
    val LargeCorner = 22.dp
    val SmallCorner = 4.dp

    fun groupShape(
        index: Int,
        count: Int,
        outside: androidx.compose.ui.unit.Dp = LargeCorner,
        inside: androidx.compose.ui.unit.Dp = SmallCorner
    ): RoundedCornerShape = dsGroupedRowShape(index, count, outside, inside)

    fun colors(dark: Boolean, base: ColorScheme): ColorScheme {
        if (ThemeManager.themeFor(dark).id != BuiltInThemes.default(dark).id) return base

        val background = if (dark) Color(0xFF181818) else Color(0xFFF2F2F2)
        val surface = if (dark) Color(0xFF242424) else Color(0xFFFDFDFD)
        val foreground = if (dark) Color(0xFFFDFDFD) else Color.Black
        val secondary = if (dark) Color(0xFF9E9E9E) else Color(0xFF646464)
        return base.copy(
            background = background,
            onBackground = foreground,
            surface = surface,
            onSurface = foreground,
            surfaceVariant = background,
            onSurfaceVariant = secondary,
            surfaceContainerLowest = surface,
            surfaceContainerLow = surface,
            surfaceContainer = surface,
            surfaceContainerHigh = surface,
            surfaceContainerHighest = surface,
            primary = foreground,
            onPrimary = background
        )
    }
}

@Composable
internal fun SettingsTopBar(
    title: String,
    onBack: () -> Unit,
    close: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(
                if (close) Icons.Default.Close else Icons.AutoMirrored.Filled.ArrowBack,
                stringResource(if (close) R.string.browser_screen_dismiss else R.string.agent_approval_panel_back)
            )
        }
        Text(
            title,
            modifier = Modifier.weight(1f).padding(vertical = 12.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold
        )
        actions()
    }
}

@Composable
internal fun GroupedSettingsSurface(
    count: Int,
    color: Color,
    item: @Composable (Int) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing)) {
        repeat(count) { index ->
            Box(
                Modifier.fillMaxWidth()
                    .clip(SettingsDesign.groupShape(index, count))
                    .background(color)
            ) {
                item(index)
            }
        }
    }
}

@Composable
internal fun SettingsSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    val colors = MaterialTheme.colorScheme
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = colors.onPrimary,
            checkedTrackColor = colors.primary,
            uncheckedThumbColor = colors.onSurfaceVariant,
            uncheckedTrackColor = colors.onSurfaceVariant.copy(alpha = 0.16f),
            uncheckedBorderColor = Color.Transparent
        )
    )
}

@Composable
internal fun SettingsEditor(
    title: String,
    onBack: () -> Unit,
    onSave: () -> Unit,
    canSave: Boolean = true,
    content: @Composable () -> Unit
) {
    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        val background = MaterialTheme.colorScheme.background
        if (window != null) {
            SideEffect {
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                WindowCompat.getInsetsController(window, view).apply {
                    val useDarkIcons = background.luminance() > 0.179f
                    isAppearanceLightStatusBars = useDarkIcons
                    isAppearanceLightNavigationBars = useDarkIcons
                }
            }
        }
        Surface(Modifier.fillMaxSize(), color = background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                SettingsTopBar(title, onBack) {
                    Button(onClick = onSave, enabled = canSave, shape = CircleShape) {
                        Text(stringResource(R.string.claude_providers_page_save))
                    }
                }
                Column(
                    Modifier.fillMaxWidth().weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(SettingsDesign.PageGutter),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    content()
                }
            }
        }
    }
}

@Composable
internal fun <T> SettingsSegments(
    options: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit
) {
    val segmentOptions = remember(options) {
        options.mapIndexed { index, (_, label) ->
            ai.antigem.ui.designsystem.DsSegmentOption(value = index, label = label)
        }
    }
    val selectedIndex = remember(options, selected) {
        options.indexOfFirst { it.first == selected }
    }
    val useEqualWidth = options.size <= 6
    val selectorModifier = if (useEqualWidth) {
        Modifier.fillMaxWidth()
    } else {
        Modifier.horizontalScroll(rememberScrollState())
    }
    ai.antigem.ui.designsystem.DsSlidingSelector(
        options = segmentOptions,
        selected = selectedIndex,
        onSelect = { idx -> options.getOrNull(idx)?.let { onSelect(it.first) } },
        modifier = selectorModifier,
        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
        equalWidth = useEqualWidth,
        contentPadding = PaddingValues(4.dp),
        itemSpacing = 2.dp,
        itemContentPadding = PaddingValues(horizontal = if (useEqualWidth) 8.dp else 12.dp, vertical = 8.dp),
        minItemHeight = 38.dp,
        textStyle = MaterialTheme.typography.labelMedium.copy(
            fontSize = if (options.size >= 5) 12.sp else 13.sp,
            fontWeight = FontWeight.SemiBold
        )
    )
}

@Composable
fun SettingsSearch(
    query: String,
    onQueryChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    focusedBorderColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onSearch: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        placeholder = { Text(hint) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Clear, stringResource(R.string.custom_system_prompt_dialog_clear))
                }
            }
        },
        singleLine = true,
        keyboardOptions = if (onSearch == null) KeyboardOptions.Default else KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = if (onSearch == null) KeyboardActions.Default else KeyboardActions(onSearch = { onSearch() }),
        shape = CircleShape,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = colors.surface,
            unfocusedContainerColor = colors.surface,
            focusedBorderColor = focusedBorderColor,
            unfocusedBorderColor = Color.Transparent
        )
    )
}

@Composable
internal fun SettingsSectionTitle(title: String) {
    Text(
        title,
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
internal fun SettingsDetailRow(
    title: String,
    value: String? = null,
    description: String? = null,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: (() -> Unit)? = null,
    foreground: Color = MaterialTheme.colorScheme.onSurface,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    showChevron: Boolean = true,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick))
            .heightIn(min = if (description == null) 56.dp else 68.dp)
            .padding(horizontal = SettingsDesign.PageGutter, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(24.dp), tint = iconTint)
        Column(Modifier.weight(if (value == null) 1f else 1.5f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = foreground)
            if (description != null) Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (value != null) {
            Text(value, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium,
                color = valueColor, textAlign = androidx.compose.ui.text.style.TextAlign.End)
        }
        if (trailing != null) trailing()
        else if (onClick != null && showChevron) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun <T> SettingsRadioGroup(
    options: List<T>,
    selected: T,
    title: (T) -> String,
    description: (T) -> String,
    icon: (T) -> androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean = true,
    onSelect: (T) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(SettingsDesign.LargeCorner), color = colors.surface) {
        Column(Modifier.selectableGroup().padding(6.dp), verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing)) {
            options.forEach { option ->
                val checked = option == selected
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(if (checked) colors.onSurface.copy(alpha = 0.09f) else Color.Transparent)
                        .selectable(checked, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(option) })
                ) {
                    SettingsDetailRow(title(option), description = description(option), icon = icon(option), trailing = {
                        if (checked) Icon(Icons.Outlined.Check, null, Modifier.size(22.dp))
                        else Box(Modifier.size(22.dp))
                    })
                }
            }
        }
    }
}

@Composable
internal fun SettingsContentCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SettingsDesign.LargeCorner),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(Modifier.padding(SettingsDesign.PageGutter)) { content() }
    }
}

/** Flat surface for a settings group whose content owns its padding and layout. */
@Composable
internal fun SettingsGroupCard(
    color: Color,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SettingsDesign.LargeCorner),
        color = color
    ) {
        Column(content = content)
    }
}
