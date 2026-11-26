# Paseo Settings and Execution Fix Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Build a usable Paseo settings page and route its saved connection and execution choices through the existing Android Paseo backend.

**Architecture:** Keep the existing Kotlin WebSocket adapter and chat timeline. Add a single configuration/credential store, expose official daemon discovery results through `PaseoChatBackend`, and render a sibling settings section that invokes backend actions.

**Tech Stack:** Kotlin, Android Keystore, Jetpack Compose, OkHttp WebSocket, kotlinx.coroutines, JUnit/Android test sources.

**Spec:** `docs/superpowers/specs/2026-11-23-paseo-settings-execution-design.md`

## Global Constraints

- Preserve automatic discovery as the default, but support direct manual WebSocket connections.
- Use official Local Credential/password hello authentication; never silently bypass missing credentials.
- Keep credentials out of ordinary preferences/logs.
- Do not affect AGY, Codex, Claude Code, OpenCode, Termux, Bridge, release flow, Jarvis, or legacy team UI.
- Do not build an APK.

## Review Focus

- Manual endpoint with no `.verified-install` must connect directly — `PaseoConnectionPreferencesTest` and client configuration tests.
- Missing/invalid credentials must fail explicitly without no-auth fallback — `PaseoDaemonClientTest`.
- HTTP open without hello/workspace/provider responses must not be reported as connected — `PaseoDaemonClientTest` and backend sync test.
- Empty workspace/provider/model results must be distinct from daemon offline — backend diagnostic tests.
- Selected provider/model/profile must appear in create request and execution verification must be user-triggered — backend tests.

### Task 1: Configuration and credential storage

**Files:**
- Create: `app/src/main/java/ai/antigem/data/agent/paseo/PaseoConnectionPreferences.kt`
- Test: `app/src/test/java/ai/antigem/data/agent/paseo/PaseoConnectionPreferencesTest.kt`

- [ ] Write failing tests for defaults, persisted non-sensitive fields, auth mode, and redacted summaries.
- [ ] Implement local preference storage and explicit `LOCAL_CREDENTIAL`, `PASSWORD`, `NONE` modes.
- [ ] Run the focused test and the existing data tests.

### Task 2: Config-driven transport and official discovery

**Files:**
- Modify: `app/src/main/java/ai/antigem/data/agent/paseo/PaseoDaemonClient.kt`
- Modify: `app/src/main/java/ai/antigem/data/agent/paseo/PaseoLocalDaemonAccess.kt`
- Test: `app/src/test/java/ai/antigem/data/agent/paseo/PaseoDaemonClientTest.kt`

- [ ] Add failing tests for manual endpoint, all auth modes, explicit authentication failure, handshake rejection, and required directory queries.
- [ ] Remove destructive preference cleanup, accept a connection config, and expose classified handshake/server info state.
- [ ] Keep auto discovery first for AUTO mode and allow manual mode to skip install markers/pid locks while reading the configured local credential directory.
- [ ] Run focused tests and static Kotlin compilation for the affected source set.

### Task 3: Backend provider/model/profile state and execution verification

**Files:**
- Modify: `app/src/main/java/ai/antigem/data/agent/paseo/PaseoChatBackend.kt`
- Modify: `app/src/main/java/ai/antigem/ui/chat/ChatViewModel.kt`
- Modify: `app/src/main/java/ai/antigem/domain/model/Models.kt`
- Test: `app/src/test/java/ai/antigem/data/agent/paseo/PaseoChatBackendTest.kt`

- [ ] Write failing tests proving sync requires hello plus workspaces/agents/providers and that create uses selected `provider/model/profile`.
- [ ] Expose diagnostic, provider/model/profile flows and draft selection methods; make child agents inherit the parent selection.
- [ ] Add an explicit execution-verification action that creates a real agent with a read-current-directory prompt and routes its timeline through the existing adapter.
- [ ] Preserve permission approval, stop, resume, reconnection, and timeline behavior.

### Task 4: Settings page and chat entry points

**Files:**
- Create: `app/src/main/java/ai/antigem/ui/settings/PaseoSettingsScreen.kt`
- Modify: `app/src/main/java/ai/antigem/ui/settings/SettingsDialog.kt`
- Modify: `app/src/main/java/ai/antigem/ui/chat/ChatScreen.kt`
- Modify: `app/src/main/res/values/ui_settings_strings.xml`
- Modify: `app/src/main/res/values-b+zh+Hans/ui_settings_strings.xml`

- [ ] Add UI tests or stable state tests for navigation, save/test/reconnect actions, status classifications, and provider/model/workspace/profile selectors.
- [ ] Add sibling Paseo section and page, pass the existing backend into settings, and make the chat gear open that page.
- [ ] Show target/mode, online state, handshake/auth/protocol/workspace/agent state, save/test/reconnect, and explicit execution verification.
- [ ] Run resource/static checks and the full project test command.

### Task 5: Verification and handoff

- [ ] Inspect the final diff for unrelated changes and sensitive logging.
- [ ] Run the full non-APK verification suite, record exact commands/results, commit the branch, and push it to `origin`.
- [ ] Report limitations that require a real Android/Daemon device test separately from static evidence.
