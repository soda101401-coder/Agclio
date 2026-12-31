package com.agclio.ui.team

import com.agclio.data.session.ToolRecord
import com.agclio.data.session.UnifiedToolTimelineMapper
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.ToolType

internal fun isDotTerminalTool(tool: ToolRecord): Boolean =
    UnifiedToolTimelineMapper.resolveToolType(tool.kind, tool.name) == ToolType.BASH

/**
 * DOT work chat uses conversations and actual task progress rather than CLI terminal statuses.
 * Preserve unsuccessful terminal results for inspection and keep all native receipts untouched.
 * Apply this at the UI boundary for both live and restored execution records.
 */
internal fun visibleDotExecutionTools(tools: List<ToolRecord>): List<ToolRecord> =
    tools.filter { tool ->
        if (!isDotTerminalTool(tool)) return@filter true
        val phase = ExecutionState.fromLegacyStatus(tool.status)
        phase.isTerminal && phase != ExecutionState.SUCCESS
    }
