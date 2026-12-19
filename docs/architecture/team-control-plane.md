# Headless Rust Team Control Plane (`team_control`)

> **Status**: Live end-to-end (`team-control-v1`) across `native/local-bridge/src/services/team_control/`, `NativeTeamRuntime`/`TeamOrchestrator` (`TeamControlBridge`), and Local Team UI.  
> **Goal**: Provide a durable, crash-safe, headless orchestration and lifecycle management plane inside `local-bridge` so Android UI, Kotlin runtimes, and future feature contributors can build on top of a single authoritative state machine without re-implementing persistence, concurrency, or coordination invariants.

---

## 1. Architectural Ownership Boundary

| Concern | Owner | Notes |
| --- | --- | --- |
| Canonical Team Tree, Node Lifecycle, Durable Mailbox, Wakeup Coalescer, WaitingOn / Loop Suppression, Task DAG, Checkpoint Refs, `{epoch, seq}` Event Replay | **Rust `local-bridge` (`services::team_control`)** | Survives Android Activity/ViewModel teardown and bridge restarts via atomic disk persistence. |
| Live Model Execution (Codex / Claude / AGY / OpenCode / DSH / ACP), Permission Prompts, UI Rendering | **Android / Kotlin Host (`NativeTeamRuntime`, ViewModels)** | Consumes `/api/local/team/control/*` and `/ws` (`team_control_event`) gated on capability `"team-control-v1"`. |
| MCP Tool Transport (`/api/mcp/team`, `/api/local/team/{tokens,pending,respond}`) | **Rust `services::mcp_team`** | Untouched and 100% backwards-compatible; model processes never receive the App's bridge auth credential. |

---

## 2. Module Layout (`native/local-bridge/src/services/team_control/`)

- **`model.rs`** — Canonical schema (`SCHEMA_VERSION = 1`), explicit state enums (`TeamNodeStatus`, `DeliveryMode`, `MailboxStatus`, `TaskStatus`), `TeamProviderCapabilities`, `TeamCheckpointRef`, `TeamNodeRecord`, `MailboxMessage`, `PendingWakeupBatch`, `SubscriptionEdge`, `TaskDagNode`, `ControlEvent`, `RecoveryStats`, `ControlHealthSnapshot`, `PersistedControlState`.
- **`store.rs`** — Atomic crash-safe persistence at `<home_dir>/.antigem_bridge/team-control/state.json`:
  - Directory mode `0o700`, lock/temp file mode `0o600`.
  - Advisory file lock (`libc::flock`) on `.lock` opened with `O_NOFOLLOW`; `state.json` also opened with `O_NOFOLLOW`.
  - Write-temp (`create_new`) -> `sync_all()` -> atomic `rename()` -> directory `fsync`.
  - Corrupt JSON quarantine (`state.corrupt-{now_ms}.json`) so startup never hard-crashes on a torn file.
  - **Startup Crash Reconciliation (`load_and_recover`)**:
    - Any node left in `Pending`, `Running`, `WaitingApproval`, `WaitingInput`, or `CancelRequested` from a dead process transitions to `Interrupted` (with `last_summary = "Interrupted by bridge restart"`).
    - Any mailbox message left in `Dispatching` transitions back to `Queued` for safe redelivery.
    - Any Task DAG node left in `InProgress` whose `assigned_session_id` is absent or interrupted transitions back to `Pending` with `assigned_session_id = None`.
- **`mailbox.rs`** — Durable per-recipient mailbox & Paseo-grade wakeup coalescer:
  - Bounded queue (`MAX_MAILBOX_PER_RECIPIENT = 100`).
  - Capability-aware delivery fallback: requesting `Interrupt` or `Steer` against a provider lacking that capability automatically downgrades `effective_mode` to `Queue` (recording `degraded_to_queue = true`).
  - **Stop-Hold Semantics**: `hold_queued_for_recipient` transitions `Queued -> Held` so an explicit Stop does not immediately re-trigger queued work; `resume_held_for_recipient` transitions `Held -> Queued`.
  - **Two-Phase Delivery**: `claim_next_queued` (`Queued -> Dispatching`) followed by `resolve_dispatching` (strictly guarded on `status == Dispatching`, transitioning to `Delivered` or back to `Queued`).
  - **2s Quiet / 10s Max Wakeup Coalescer**: child completion/failure notices accumulate in `PendingWakeupBatch` per parent and flush into a single merged `MailboxMessage` once `2000ms` of quiet time elapses or `10000ms` since the first notice passes (or immediately on graceful shutdown drain; retained for retry if recipient mailbox is at cap).
- **`graph.rs`** — Dependency graph & Task DAG invariants:
  - Cycle-checked subscription edges (`add_subscription` rejects blank IDs, self-loops, and transitive cycles).
  - Paseo-style completion loop suppression (`should_suppress_completion_notice`): suppresses completion notices when `target.last_triggered_by == Some(subscriber_session_id)` and `target.status` is not `Failed`, `Cancelled`, or `Interrupted`.
  - `compute_waiting_on`: summarizes active non-terminal children, active subscriptions, and pending mailbox messages.
  - Cycle-checked Task DAG (`upsert_task` rejects dependency cycles) + deterministic priority-ordered `ready_tasks`.
- **`events.rs`** — Monotonic `{epoch, seq}` ring buffer (`MAX_EVENT_RING_SIZE = 1024`) + `WsHub` broadcast (`type: "team_control_event"`):
  - `query_since(epoch, after_seq, root_filter)` returns `Current`, `Replay { events }`, or `ResyncRequired { reason }`.
  - Clients reconnecting after a process restart (new `epoch`) or ring-buffer eviction immediately receive `resync_required` and fetch `/api/local/team/control/snapshot`.
- **`mod.rs`** — `TeamControlPlane`, `TeamControlHandle`, monotonic `dirty_gen` / `saved_gen` write tracking, background 500ms supervisor (`start_supervisor(watch::Receiver<bool>)` offloading disk saves via `spawn_blocking`), graceful shutdown drain (`shutdown_flush`), non-blocking `health_snapshot_json()` (`try_lock()`), and Axum 0.8 router.
- **`tests.rs`** — Unit tests covering crash recovery, corrupt quarantine, Stop-hold, capability downgrade, two-phase `resolve_dispatching` guards, 2s/10s wakeup batching & full-mailbox retention, subscription cycle rejection, loop suppression, Task DAG readiness, and `{epoch, seq}` replay/resync.

---

## 3. Lifecycle Integration in `local-bridge`

1. **Startup**: Inside the loopback `host_core` gate (`main.rs`), `TeamControlPlane::new(home_dir, ws_hub)` runs `load_and_recover()` synchronously **before** printing the `Ready` JSON line, then spawns the 500ms supervisor bound to `shutdown_requested.subscribe()` and advertises capability `"team-control-v1"`.
2. **Inventory**: `/api/local/services/inventory` includes `"teamControl": plane.health_snapshot_json()` using non-blocking `try_lock()`, so inventory probes never stall behind disk I/O.
3. **Graceful Shutdown**: On bridge teardown, `TeamControlHandle::shutdown()` joins the supervisor (5s timeout) and runs `shutdown_flush()` on `spawn_blocking` (force-flushing pending wakeup batches and atomically saving `state.json`) within the bridge's concurrent 15s shutdown `tokio::join!`.

---

## 4. Protected HTTP & WebSocket API Contract

All HTTP endpoints require the bridge's App auth header and return `{ "ok": true, "success": true, ... }` or `{ "ok": false, "success": false, "error": "..." }`.

- `GET /api/local/team/control/health` — Non-blocking health & recovery counters.
- `GET /api/local/team/control/snapshot?root_id=...` — Authoritative snapshot (`epoch`, `seq`, `nodes`, `mailbox`, `pending_wakeups`, `subscriptions`, `tasks`, `recovery`).
- `GET /api/local/team/control/events?epoch=...&after_seq=...&root_id=...` — Cursor replay (`status`: `"current" | "replay" | "resync_required"`).
- `POST /api/local/team/control/nodes` — Tagged `action`: `upsert`, `phase`, `heartbeat`, `turn_finished`, `close_root`.
- `POST /api/local/team/control/mailbox` — Tagged `action`: `enqueue`, `claim`, `ack`, `hold`, `resume`, `flush_wakeups`.
- `POST /api/local/team/control/subscriptions` — Tagged `action`: `subscribe`, `unsubscribe`, `waiting_on`.
- `POST /api/local/team/control/tasks` — Tagged `action`: `upsert`, `transition`, `ready`, `list`.
- `POST /api/local/team/control/checkpoints` — Tagged `action`: `record`, `list`.
- `POST /api/local/team/control/rooms` — Tagged `action`: `upsert`, `post_message`, `set_speaker`, `update_member_cursor`, `clear_messages`, `delete`.
- `WS /ws` — Emits `{ "type": "team_control_event", "epoch": "...", "seq": N, "kind": "...", "root_session_id": "...", "payload": {...}, "timestamp_ms": ... }`.

---

## 5. Extension Contract for Future Contributors

1. **Add new domain actions as tagged enum variants** in `mod.rs` rather than inventing ad-hoc endpoints; every mutation must call `inner.mark_dirty()` and emit a typed `ControlEvent`.
2. **Never hold `inner` Mutex across disk I/O or `.await`**: clone `(dirty_gen, state)` under the lock, drop the guard, run `store.save(&snapshot)` off Tokio worker threads (`spawn_blocking`), then advance `saved_gen = saved_gen.max(captured_gen)` only on `Ok(())`.
3. **Keep Kotlin callers capability-gated**: always check `"team-control-v1" in host.capabilities` (via `RustPublicServices.teamControl*` and `localTeamControlEvents`) so older bridges degrade cleanly.
4. **Bump `SCHEMA_VERSION` only for breaking persisted layout changes**; additive fields must carry `#[serde(default)]` so existing `state.json` files load cleanly across upgrades.
---

## 6. Kotlin Runtime & UI Integration (`TeamControlBridge` — Single Source of Truth Cutover)

- **Clean Layering (Zero Duplicate Management)**:
  - **APP / Kotlin owns model providers**: Model catalogs, custom Anthropic-compatible `@provider/model` endpoints (`ClaudeTeamProvider`), built-in ACP, and custom ACP backends (`AcpTeamAdapter`) live solely in the app layer. Rust `team_control` maintains zero provider registries and treats `agent_kind` / `model_id` as opaque labels.
  - **Rust `team-control-v1` owns local team state**: When active on a local bridge, Rust is the sole durable source of truth for node lifecycle, crash recovery (`INTERRUPTED`), and wakeup coalescing.
- **`TeamControlBridge.kt` & `TeamOrchestrator.kt`**:
  - Provides capability-gated (`"team-control-v1"`) non-blocking FIFO writes via `RustTeamControlBridge` (`Channel.UNLIMITED` single consumer) outside `registryMutex` / `rootLifecycleMutex`.
  - When `controlPlane.isActive()`:
    - `mirrorTurnFinished` sends `immediate_wake = false, suppress_wakeup = false`, letting Rust's supervisor coalesce child completions (2s quiet / 10s max wait) and emit `wakeup_batch_flushed`.
    - `TeamOrchestrator.onChildTurnFinished` skips direct parent wake-ups (preventing double-wakes) and skips unkeyed `team-attempts.json` dual-writes (retaining `TeamAttemptJournal` only for explicit `idempotency_key` claims or remote/legacy fallback).
    - `TeamOrchestrator.deliverCoalescedWakeup` delivers Rust-flushed wakeup batches under `laneFor(recipientSessionId)` and updates settled children's receipts to `QUEUED`.
- **`NativeTeamRuntime.kt`**:
  - Exposes `isControlPlaneActive`, `controlHealth`, and `recoveredNodes`.
  - Handles `wakeup_batch_flushed` WS events (and reconnect resyncs) with per-recipient deduplication and two-phase `claim` -> `deliverCoalescedWakeup` (for `fromSubscription = true`) -> `ack(delivered)`.
  - Returns `emptyList()` from `recoveredAttempts(scope)` when `team-control-v1` is active.
- **UI Surfacing**:
  - `AgentTeamManagementScreen`: displays live `team-control-v1` engine status (`Active`/`Standby`, active/queued/recovered counts) in the Guardrails section.
  - `ChatLocalTeamMode`: strictly single-source recovery — renders only Rust `recoveredNodes` when `isControlPlaneActive` is true, falling back to `team-attempts.json` only on remote/legacy bridges.

## Unified Process-Wide Control Plane Channel
- `core-platform/.../TeamControlClient.kt` (`TeamControlChannel.get(context)`) is the sole process-wide `team-control-v1` channel shared by `agent-providers` and `feature-chat`.

---

## 7. Multi-Model Group Chat Runtime (`TeamGroupChatCoordinator`)

Group Chat runs as a first-class mode (`TeamRoomMode::GroupChat`) on the exact same `team-control-v1` control plane and `TeamControlChannel` — zero duplicate state stores or WebSocket connections:

- **Rust Control Plane (`rooms` + `room_messages`)**:
  - `TeamRoomRecord` stores room metadata, `TeamRoomMode` (`SUPERVISOR | GROUP_CHAT`), `RoomRoutingPolicy` (`ROUND_ROBIN | MENTION_ONLY | AUTO_RELAY`), `max_auto_rounds` (clamped `1..=20`, default `6`), member roster with per-member `session_id` / `last_seen_seq` / `muted`, `active_speaker_id`, and monotonic `next_message_seq`.
  - `TeamRoomMessage` stores capped (`MAX_ROOM_MESSAGES_PER_ROOM = 500`) shared room history.
  - Emits `room_updated`, `room_message_posted`, and `room_deleted` events over `/ws` (`team_control_event`), and clears stale `active_speaker_id` during startup crash recovery (`store.rs`).
- **Kotlin Runtime (`agent-providers/.../TeamGroupChatCoordinator.kt` + `NativeTeamRuntime.kt`)**:
  - `GroupChatRouter`: pure-JVM speaker selection (`ROUND_ROBIN`, `MENTION_ONLY`, `AUTO_RELAY`), `@mention` / `@all` resolution, consecutive-speaker loop guard, `[PASS]` silence sentinel, `[TERMINATE]` consensus stop, and incremental delta context projection (`roomSeq > member.lastSeenSeq`) with unique `[Round #N | seq M]` headers.
  - `NativeGroupChatDriver`: drives persistent `NativeTeamChild` sessions across all 5 native providers (AGY, Codex, Claude, OpenCode, DSH) + generic ACP, honoring `readOnly = provider.capabilities.supportsReadOnly`, `CoroutineStart.UNDISPATCHED` `awaitNextTurn` pre-subscription before `message(..., QUEUE)`, transparent re-prepare on dead sessions, and `TeamControlNode` mirroring.
  - `NativeTeamRuntime.openGroupChatRoom(...)` / `discoverGroupChatMembers(...)` / `groupChat`: ready-to-plug backend API for UI screens to recruit user-selected models or default to all enabled team models.
