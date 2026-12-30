package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind

/** Ordinary local chat has no project picker. Cloud and actual remote project
 * routes retain their native controls; file browsing is always a separate action. */
internal fun showNativeProjectCapsule(remote: Boolean, cloud: Boolean): Boolean = remote || cloud

internal fun openNativeProjectPicker(
    remote: Boolean, cloud: Boolean, agent: AgentKind, acp: Boolean, agyCloudEnabled: Boolean,
): Boolean = remote || cloud || (!acp && (agent == AgentKind.CODEX ||
    agent == AgentKind.CLAUDE || (agent == AgentKind.AGY && agyCloudEnabled)))
