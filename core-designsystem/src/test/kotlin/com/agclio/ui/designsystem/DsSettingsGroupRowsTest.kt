package com.agclio.ui.designsystem

import com.agclio.domain.model.AgentKind
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DsSettingsGroupRowsTest {
    private class NoopApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun onClear() {}
    }

    // Same child slot and initial Animatable as the public group and glass switch.
    @Composable private fun Slot(content: @Composable () -> Unit) { content() }

    @Test fun nativeInventoryRegroupDoesNotAnimateUntouchedProviderButOwnToggleKeepsState() = runBlocking {
        val recomposer = Recomposer(coroutineContext)
        var composition = Composition(NoopApplier(), recomposer)
        val values = mutableMapOf<AgentKind, Pair<Float, Boolean>>()
        val all = listOf(AgentKind.AGY, AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.OPENCODE, AgentKind.DSH)
        fun render(rows: List<AgentKind>, enabled: Set<AgentKind>) {
            composition.setContent {
                DsSettingsGroupRows(rows.size, { rows[it] }) { index ->
                    val kind = rows[index]
                    Slot {
                        val checked = kind in enabled
                        val anim = remember { Animatable(if (checked) 1f else 0f) }
                        SideEffect { values[kind] = anim.value to checked }
                    }
                }
            }
        }
        try {
            val enabled = setOf(AgentKind.AGY, AgentKind.CODEX)
            render(all, enabled)
            assertEquals(1f to true, values[AgentKind.CODEX])
            render(all.filterNot { it == AgentKind.CLAUDE }, enabled)
            assertEquals(1f to true, values[AgentKind.CODEX])
            assertEquals(0f to false, values[AgentKind.OPENCODE])
            // Actual user toggle in the same provider retains its own animation and changes its target.
            render(all.filterNot { it == AgentKind.CLAUDE }, enabled + AgentKind.OPENCODE)
            assertEquals(0f to true, values[AgentKind.OPENCODE])
            // Returning to the full inventory must not animate another provider's old switch value.
            render(all, enabled + AgentKind.OPENCODE)
            assertEquals(1f to true, values[AgentKind.CODEX])
            assertEquals(0f to true, values[AgentKind.OPENCODE])
            composition.dispose()
            composition = Composition(NoopApplier(), recomposer)
            render(all, enabled + AgentKind.OPENCODE)
            assertEquals(1f to true, values[AgentKind.OPENCODE]) // fresh entry uses actual persisted option
        } finally {
            composition.dispose()
            recomposer.cancel()
        }
    }
}
