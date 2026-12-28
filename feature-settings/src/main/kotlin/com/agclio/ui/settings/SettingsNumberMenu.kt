package com.agclio.ui.settings




import com.agclio.ui.designsystem.DsAnchoredChoiceRow
import com.agclio.ui.designsystem.DsSegmentOption
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
internal fun SettingsNumberMenu(
    title: String,
    selected: Int,
    values: List<Int>,
    label: (Int) -> String,
    onSelect: (Int) -> Unit
) {
    DsAnchoredChoiceRow(
        title = title,
        options = values.map { DsSegmentOption(it, label(it)) },
        selected = selected,
        onSelect = onSelect
    )
}
