# Unified Memory MCP Attachment Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make Agclio's existing Rust shared-memory MCP visible to every supported local CLI session through one consistent auto-attachment policy.

**Architecture:** Keep `native/local-bridge` as the single memory service and `/api/mcp/memory` as the single Streamable HTTP endpoint. Kotlin owns the opt-in policy and resolves the authenticated runtime endpoint; each native CLI receives the same server under its own already-supported MCP configuration API, while generic ACP continues to receive the standard `session/new` MCP entry. No model-specific memory protocol or second memory store is introduced.

**Tech Stack:** Rust/Axum/serde_json, Kotlin/JVM Android, kotlinx.serialization JSON, existing CLI bridge APIs, JUnit, Cargo tests.

**Spec:** User request in the current chat: connect the unified Agclio memory MCP so models can discover and call it without per-model memory implementations.

## Global Constraints

- `native/local-bridge` remains the unique Rust backend and owns the shared Markdown memory service.
- The local memory endpoint remains authenticated and runtime-scoped; remote connections must not auto-attach a local memory server.
- Existing user MCP configuration is never overwritten when `agclio-memory` is present with a different configuration.
- The existing memory auto-attach setting remains the user-controlled opt-in switch.
- Native MCP configuration is a projection of the one shared endpoint; no per-model memory database or prompt-only transport is added.
- Do not change AGY ACP's explicit native ownership of its MCP tool lifecycle without a verified protocol capability.

## Review Focus

- A user-installed server already named `agclio-memory` must not be overwritten; the owning CLI should report/skip the conflict.
- A stale loopback URL or auth header must be refreshed for a managed Agclio registration without changing its enabled state.
- Remote mode must not expose the local Rust memory endpoint.
- ACP and native CLI registrations must describe the same endpoint and headers despite different JSON shapes.
- The model-facing MCP instructions must explain when to search, read, save/update, and delete durable memory.

### Task 1: Shared memory MCP projection helper

**Files:**
- Create: `agent-providers/src/main/kotlin/ai/antigem/data/agent/extensions/MemoryMcp.kt`
- Test: `agent-providers/src/test/kotlin/ai/antigem/data/agent/extensions/MemoryMcpTest.kt`

**Interfaces:**
- Consumes: `RustPublicServices.MemoryMcpEndpoint`, `AgentKind`, and existing `nativeMcpConfig`/`matchesMcpConfig` conventions.
- Produces: `AGCLIO_MEMORY_MCP_NAME`, `memoryMcpConfig(endpoint, agent)`, `memoryMcpAcpEntry(endpoint)`, and `memoryMcpMatches(endpoint, agent, actual)`.

- [ ] **Step 1: Write failing tests** for the canonical server name, provider-native config shapes, ACP JSON projection, matching of current endpoint credentials, and rejection of stale/conflicting config.
- [ ] **Step 2: Run the focused JUnit test** and verify it fails because the helper does not exist.
- [ ] **Step 3: Implement the smallest pure helper** and keep all endpoint resolution outside it.
- [ ] **Step 4: Run the focused JUnit test** and verify it passes.

### Task 2: Make the Rust MCP contract explicit

**Files:**
- Modify: `native/local-bridge/src/services/mcp_memory.rs:521-600`
- Test: `native/local-bridge/src/services/mcp_memory.rs` unit tests

**Interfaces:**
- Consumes: existing `memory_search`, `memory_read`, `memory_save`, and `memory_delete` handlers.
- Produces: unchanged JSON-RPC transport and tool names, with explicit server instructions describing the model-facing read/write behavior.

- [ ] **Step 1: Write a failing Rust unit test** asserting that `tools/list` exposes all four operations and `initialize.instructions` names the durable-memory decision rules.
- [ ] **Step 2: Run the focused Cargo test** and verify it fails on the missing explicit contract text.
- [ ] **Step 3: Update only the MCP instruction/schema text**; retain the existing handlers and storage semantics.
- [ ] **Step 4: Run the focused Cargo test** and verify it passes.

### Task 3: Apply the shared policy to generic ACP and DSH

**Files:**
- Modify: `agent-providers/src/main/kotlin/ai/antigem/data/agent/acp/AcpChatBackend.kt:719-747`
- Modify: `agent-providers/src/main/kotlin/ai/antigem/data/agent/dsh/DshBackendService.kt:1265-1312`
- Test: `agent-providers/src/test/kotlin/ai/antigem/data/agent/extensions/MemoryMcpTest.kt`

**Interfaces:**
- Consumes: Task 1 projection helpers and the existing `RustPublicServices.localMemoryMcpEndpoint` resolver.
- Produces: one shared endpoint projection for ACP and DSH, preserving existing enabled-state and conflict behavior.

- [ ] **Step 1: Extend the failing projection tests** to pin ACP and DSH to the same endpoint/headers.
- [ ] **Step 2: Run the focused JUnit test** and verify the duplicated/old projection behavior is exposed.
- [ ] **Step 3: Replace duplicated JSON construction with Task 1 helpers**, without changing the opt-in or remote checks.
- [ ] **Step 4: Run the focused JUnit test** and verify it passes.

### Task 4: Attach the same MCP to native Claude, Codex, and OpenCode sessions

**Files:**
- Modify: `agent-providers/src/main/kotlin/ai/antigem/data/agent/claude/ClaudeChatBackend.kt`
- Modify: `agent-providers/src/main/kotlin/ai/antigem/data/agent/codex/CodexChatBackend.kt`
- Modify: `agent-providers/src/main/kotlin/ai/antigem/data/agent/opencode/OpenCodeChatBackend.kt`
- Test: `agent-providers/src/test/kotlin/ai/antigem/data/agent/extensions/MemoryMcpTest.kt`

**Interfaces:**
- Consumes: Task 1 helpers, the existing per-CLI MCP management calls, and the current runtime endpoint resolver.
- Produces: best-effort, idempotent attachment before a new native session/thread starts; stale Agclio registrations refresh, user conflicts are not overwritten, and active sessions are not restarted implicitly.

- [ ] **Step 1: Add tests for idempotent/current, stale, and conflicting registration decisions** using the pure helper contract.
- [ ] **Step 2: Run the focused JUnit test** and verify the new decision cases fail before integration.
- [ ] **Step 3: Implement the three native attachment calls at their session-creation boundaries**, passing the exact runtime target and preserving existing errors/ownership.
- [ ] **Step 4: Run the focused provider test suite** and verify it passes.

### Task 5: Align the settings copy and verify the whole change

**Files:**
- Modify: `core-ui-resources/src/main/res/values/ui_settings_strings.xml:46-48`
- Modify: `core-ui-resources/src/main/res/values-b+zh+Hans/ui_settings_strings.xml:46-48`

- [ ] **Step 1: Update the setting description** to say it covers supported local ACP and native CLI sessions.
- [ ] **Step 2: Run the complete relevant test commands** (`./gradlew :agent-providers:test`, `cargo test --manifest-path native/local-bridge/Cargo.toml`) and inspect all output.
- [ ] **Step 3: Run repository UI/static checks required by `AGENTS.md` if the changed resource is included.**
- [ ] **Step 4: Review the diff and Git state, then commit and push to `main` only if the repository object database permits normal Git operations; otherwise report the exact Git limitation without resetting it.**
