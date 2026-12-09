package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.*
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
private fun presetLabel(preset: ChatPalettePreset): String = stringResource(when (preset) {
    ChatPalettePreset.FOCUSED -> R.string.chat_palette_focused
    ChatPalettePreset.CLASSIC -> R.string.chat_palette_classic
    ChatPalettePreset.SPECTRUM -> R.string.chat_palette_spectrum
    ChatPalettePreset.VIVID -> R.string.chat_palette_vivid
})

@Composable
private fun roleLabel(role: ChatColorRole): String = stringResource(when (role) {
    ChatColorRole.ACTIVITY -> R.string.chat_palette_activity
    ChatColorRole.READING -> R.string.chat_palette_reading
    ChatColorRole.SEARCHING -> R.string.chat_palette_searching
    ChatColorRole.EXECUTION -> R.string.chat_palette_execution
    ChatColorRole.EDITING -> R.string.chat_palette_editing
    ChatColorRole.COLLABORATION -> R.string.chat_palette_collaboration
    ChatColorRole.INTERACTION -> R.string.chat_palette_interaction
    ChatColorRole.SUCCESS -> R.string.chat_palette_success
    ChatColorRole.ERROR -> R.string.chat_palette_error
    ChatColorRole.WARNING -> R.string.chat_palette_warning
    ChatColorRole.LINK -> R.string.chat_palette_link
})

@Composable
internal fun ChatPaletteControls() {
    val manager = ChatPaletteSettings
    val currentDark = isAppInDarkTheme()
    var dark by remember(currentDark) { mutableStateOf(currentDark) }
    var role by remember { mutableStateOf(ChatColorRole.EXECUTION) }
    val presets = ChatPalettePreset.entries.map { it to presetLabel(it) }
    val selected = if (manager.custom) "custom" else manager.preset.name
    SettingsSegments(
        presets.map { it.first.name to it.second } + ("custom" to stringResource(R.string.chat_palette_custom)),
        selected,
        { choice ->
            if (choice == "custom") manager.enableCustom()
            else manager.select(ChatPalettePreset.valueOf(choice))
        }
    )
    SettingsSegments(
        listOf(false to stringResource(R.string.chat_palette_light), true to stringResource(R.string.chat_palette_dark)),
        dark, { dark = it }
    )
    val palette = manager.colors(dark)
    val previewBg = if (dark) Color(0xFF171717) else Color.White
    if (manager.custom) {
        Text(stringResource(R.string.chat_palette_base), style = AntiGemDesign.typography.rowTitle)
        SettingsSegments(presets, manager.preset, manager::setBase)
        DsAnchoredChoiceRow(
            stringResource(R.string.chat_palette_role),
            ChatColorRole.entries.map { DsSegmentOption(it, roleLabel(it)) },
            role, { role = it }
        )
        val current = palette[role]
        var hex by remember(dark, role, manager.preset, current) { mutableStateOf(ChatContentColors.hex(current)) }
        val parsed = ChatContentColors.parseHex(hex)
        val lowContrast = parsed != null && ChatContentColors.contrast(
            Color(parsed), if (dark) Color(0xFF282828) else Color(0xFFF5F5F5)
        ) < 4.5f
        DsTextField(
            value = hex, onValueChange = { hex = it },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.chat_palette_hex),
            isError = parsed == null,
            supportingText = when {
                parsed == null -> stringResource(R.string.chat_palette_invalid)
                lowContrast -> stringResource(R.string.chat_palette_contrast)
                else -> null
            },
            leadingIcon = {
                Box(Modifier.size(20.dp).clip(CircleShape).background(parsed?.let { Color(it) } ?: current))
            },
            placeholder = "#RRGGBB"
        )
        Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            DsButton(stringResource(R.string.chat_palette_apply), {
                parsed?.let { manager.setColor(dark, role, it) }
            }, enabled = parsed != null, kind = DsButtonKind.TEXT)
            DsButton(stringResource(R.string.chat_palette_reset), manager::reset, kind = DsButtonKind.TEXT)
        }
    }
    Text(stringResource(R.string.chat_palette_preview), style = AntiGemDesign.typography.rowSubtitle)
    Surface(shape = RoundedCornerShape(AntiGemDesign.radii.lg), color = previewBg, modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(AntiGemDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                ChatColorRole.entries.forEach { item ->
                    Box(Modifier.weight(1f).height(16.dp).clip(RoundedCornerShape(3.dp)).background(palette[item]))
                }
            }
            ChatColorRole.entries.forEach { item ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(palette[item]))
                    Text(roleLabel(item), style = AntiGemDesign.typography.rowSubtitle, color = palette[item])
                }
            }
        }
    }
}
