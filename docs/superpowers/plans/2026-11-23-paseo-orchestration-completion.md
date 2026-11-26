# Paseo Orchestration Completion Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Complete AntiGem's Paseo host configuration, official orchestration capabilities, and safe optional startup binding.

**Architecture:** Keep the Kotlin WebSocket adapter and add a typed protocol facade for official host/workspace/provider/profile/orchestration operations. The backend owns state and lifecycle; Compose only renders state and dispatches explicit actions. AntiGem startup calls a lifecycle coordinator only when the user enables Paseo management.

**Tech Stack:** Kotlin, Android, Jetpack Compose, OkHttp WebSocket, kotlinx.coroutines, org.json, existing local runtime helpers.

**Spec:** `docs/superpowers/specs/2026-11-23-paseo-orchestration-completion-design.md`

## Global Constraints

- No APK build.
- Do not modify AGY, Codex, Claude Code, OpenCode, Termux, Bridge or release flow.
- Do not overwrite existing Paseo config or silently bypass authentication.
- Default remains discovery/connection only; startup management is explicit and ownership-aware.
- Reuse official Paseo protocol/API semantics; do not create a parallel model registry.

## Tasks

### Task 1: Official protocol facade and state models

Modify `PaseoDaemonClient.kt` and add focused protocol/model tests. Add requests for host list/add/update/remove, workspace create/list/rename/archive, agent status/activity/update/detach/kill, send prompt, list profiles, inspect provider, and capability/config diagnostics. Preserve legacy message compatibility and classify unsupported operations.

### Task 2: Backend orchestration and persistence

Modify `PaseoChatBackend.kt`, `PaseoConnectionPreferences.kt`, and related domain models. Persist selected Host, workspace, provider/model/profile/features, and startup policy. Implement official orchestration actions and map all resulting events into existing conversations/timeline/permission state. Ensure child creation accepts an explicit prompt and selected settings.

### Task 3: Safe AntiGem/Paseo lifecycle binding

Add a Paseo lifecycle coordinator and integrate it after AntiGem's own local server startup. Implement explicit “随 AntiGem 启动” policy, existing-instance reuse, ownership record, manual-stop respect, and no-stop-on-exit default. Add static/unit tests for ownership and collision cases. Do not alter user Daemon configuration.

### Task 4: Complete settings and team UI

Expand `PaseoSettingsScreen.kt`, `SettingsDialog.kt`, and Paseo chat/team UI. Add Host management, startup policy, capability/tool injection diagnostics, workspace/worktree actions, team member activity/status, child prompt/provider/model/profile controls, and explicit execution verification. Keep the existing Paseo gear entry point.

### Task 5: Review and handoff

Run `git diff --check`, targeted static/test commands that do not build an APK, inspect the full diff and sensitive logging, commit only the intended changes, and push the independent repair branch. Report any device-only verification separately.
