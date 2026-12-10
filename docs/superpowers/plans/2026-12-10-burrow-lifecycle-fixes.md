# Burrow Lifecycle Fixes Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make Burrow restartable after creating its own `.l2s` store, allow executor changes on clear rootfs metadata, and keep AUTO selection consistent without selecting experimental Burrow.

**Architecture:** Extend the existing Linux executor owner/metadata contract with an explicit Burrow owner value. Keep `.l2s` classification tied to the recorded owner, while treating `CLEAR` as format-neutral for executor switching. Share the existing AUTO/explicit candidate calculation between selection and `canLaunchExecutor()`.

**Tech Stack:** Kotlin, existing `core-platform` unit tests, Android Gradle build through the repository GitHub Actions workflow.

**Spec:** `docs/superpowers/specs/2026-12-10-burrow-linux-executor-design.md` and the user-requested lifecycle corrections.

## Global Constraints

- Do not add an environment manager, process state machine, persistence system, or duplicate probing path.
- Do not treat Burrow metadata as PRoot metadata before bidirectional compatibility is verified.
- Keep Burrow out of automatic executor selection.
- Allow switching when hardlink metadata is `CLEAR`; update the existing owner marker only after the environment lease has stopped active users.
- Do not modify chat, attachments, account, or persistence architecture.

## Review Focus

- Burrow creates `.l2s` during package installation, exits, and starts again: the owner and metadata must remain Burrow-compatible.
- A stale Crest/PRoot owner with no `.l2s` entries: explicit executor switching must be allowed after the existing exclusive lease.
- AUTO selection and `canLaunchExecutor(AUTO)`: both must enumerate only Crest/PRoot.
- Burrow must reject PRoot-owned non-empty `.l2s` metadata and must never write a PRoot owner marker.

### Task 1: Executor format and candidate semantics

**Files:**
- Modify: `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxSystemBindings.kt`
- Modify: `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxExecutorSelection.kt`
- Modify: `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxEnvironmentManager.kt`
- Test: `core-platform/src/test/kotlin/ai/antigem/data/local/LinuxExecutorSelectionTest.kt`
- Test: `core-platform/src/test/kotlin/ai/antigem/data/local/LinuxSystemBindingsTest.kt`

- [ ] Write failing tests for Burrow-owned `.l2s` restart, clear-rootfs owner replacement, and AUTO candidates.
- [ ] Run the focused tests and observe the current failures.
- [ ] Add Burrow metadata classification and make clear metadata owner-neutral for explicit switching.
- [ ] Centralize candidate enumeration and use it from selection and `canLaunchExecutor()`.
- [ ] Run focused tests and the full `core-platform` test suite.
- [ ] Commit the lifecycle fix.

### Task 2: Verification and delivery

**Files:**
- No production files beyond Task 1 unless verification exposes a concrete defect.

- [ ] Run static checks and inspect the final diff.
- [ ] Push the tested commit directly to `main`.
- [ ] Trigger the authorized test APK workflow from the exact pushed SHA.
- [ ] Report build/device limitations separately; do not call static checks device validation.
