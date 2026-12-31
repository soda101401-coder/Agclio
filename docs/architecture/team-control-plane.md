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
    - An in-flight `Dispatching` mailbox after process loss becomes `Uncertain`; it is never automatically replayed.
    - Any Task DAG node left in `InProgress` whose `assigned_session_id` is absent or interrupted transitions back to `Pending` with `assigned_session_id = None`.
- **`mailbox.rs`** — Durable per-recipient mailbox & wakeup coalescer:
  - Bounded queue (`MAX_MAILBOX_PER_RECIPIENT = 100`).
  - Capability-aware delivery fallback: requesting `Interrupt` or `Steer` against a provider lacking that capability automatically downgrades `effective_mode` to `Queue` (recording `degraded_to_queue = true`).
  - **Stop-Hold Semantics**: `hold_queued_for_recipient` transitions `Queued -> Held` so an explicit Stop does not immediately re-trigger queued work; `resume_held_for_recipient` transitions `Held -> Queued`.
  - **Two-Phase Delivery**: `claim_next_queued` (`Queued -> Dispatching`) followed by `resolve_dispatching` (strictly guarded on `status == Dispatching`, transitioning to `Delivered` or `Uncertain`).
  - **Wakeup delivery**: terminal results, failures and actionable blocks flush immediately. Low-priority progress alone may use the existing 2s quiet / 10s maximum coalescer. Pending mail is retained if the recipient mailbox is full.
- **`graph.rs`** — Dependency graph & Task DAG invariants:
  - Cycle-checked subscription edges (`add_subscription` rejects blank IDs, self-loops, and transitive cycles).
  - Completion loop suppression (`should_suppress_completion_notice`): suppresses completion notices when `target.last_triggered_by == Some(subscriber_session_id)` and `target.status` is not `Failed`, `Cancelled`, or `Interrupted`.
  - `compute_waiting_on`: summarizes active non-terminal children, active subscriptions, and pending mailbox messages.
  - Cycle-checked Task DAG (`upsert_task` rejects dependency cycles) + deterministic priority-ordered `ready_tasks`.
- **`events.rs`** — Monotonic `{epoch, seq}` ring buffer (`MAX_EVENT_RING_SIZE = 1024`) + `WsHub` broadcast (`type: "team_control_event"`):
  - `query_since(epoch, after_seq, root_filter)` returns `Current`, `Replay { events }`, or `ResyncRequired { reason }`.
  - Clients reconnecting after a process restart (new `epoch`) or ring-buffer eviction immediately receive `resync_required` and fetch `/api/local/team/control/snapshot`.
- **`mod.rs`** — `TeamControlPlane`, `TeamControlHandle`, monotonic `dirty_gen` / `saved_gen` write tracking, non-blocking `health_snapshot_json()` (`try_lock()`), and Axum 0.8 router.
- **`supervisor.rs`** — Event-driven native run observation and deadline-based dirty saves/wakeup flushing via `spawn_blocking`; no periodic task while the plane has no work. Dirty saves and retained full-mailbox/failed-write retries keep the 500ms bound; the existing 2s quiet / 10s maximum wakeup coalescing and graceful forced shutdown drain remain.
- **`tests.rs`** — Unit tests covering crash recovery, corrupt quarantine, Stop-hold, capability downgrade, two-phase `resolve_dispatching` guards, 2s/10s wakeup batching & full-mailbox retention, subscription cycle rejection, loop suppression, Task DAG readiness, and `{epoch, seq}` replay/resync.

---

## 3. Lifecycle Integration in `local-bridge`

1. **Startup**: Inside the loopback `host_core` gate (`main.rs`), `TeamControlPlane::new(home_dir, ws_hub)` runs `load_and_recover()` synchronously **before** printing the `Ready` JSON line, then spawns the event-driven supervisor bound to `shutdown_requested.subscribe()` and advertises capability `"team-control-v1"`.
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
- `POST /api/local/team/control/subagent-schedule` — Rust-owned delegation preparation, follow-up formatting, and binding-scoped MCP status rendering. Android consumes the actual receipt; no local formatter or graph fallback.
- `POST /api/local/team/control/rooms/chat-routing` — Stateless speaker plan for the current Dot room.
- `POST /api/local/team/control/rooms/chat-context` — Stateless prompt/context projection from the Dot transcript.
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
  - Reports native lifecycle observations directly to the pinned Rust authority through `RustTeamControlBridge`; only confirmed native-owner/epoch receipts update local callback records. There is no second live Team graph Flow or asynchronous lifecycle mirror queue.
  - AGY and Codex Team/Dot observe the same session-runtime-v2 snapshot stream as regular chat. Only a new `teamTurnReceipt` for the exact native owner settles a turn; AGY text comes from the echoed user step and subsequent full assistant messages, Codex from the native turn's final answer. The bounded control-plane summary is not substituted for the displayed reply.
  - Native completion reports are evidence only. Rust verifies the correlated native receipt, reconciles it from SessionRuntime even if the Android report does not arrive, and coalesces wakeups (2s quiet / 10s max wait). Android does not wake the parent directly when the bridge is unavailable.
  - `create_child_agent`, `send_to_agent`, and `get_agent_status` consume the Rust subagent scheduling receipt. A missing or rejected receipt is reported, never re-created locally. Active-descendant/retirement decisions read the binding-scoped Rust admission graph, including reservations. Android retains prepared native callbacks and observes their receipts, not a second business state owner. If Rust cannot confirm the graph, status is unavailable and unknown active work is not treated as finished.
  - `TeamOrchestrator.deliverCoalescedWakeup` delivers only the batch claimed from Rust under `laneFor(recipientSessionId)`. A claimed batch with an unknown native delivery is not a successful wake.
- **`NativeTeamRuntime.kt`**:
  - Exposes `isControlPlaneActive`, `controlHealth`, and `recoveredNodes`.
  - Handles `wakeup_batch_flushed` WS events (and reconnect resyncs) with per-recipient deduplication and two-phase `claim` -> `deliverCoalescedWakeup` (for `fromSubscription = true`) -> `ack(delivered)`.
- **UI Surfacing**:
  - `AgentTeamManagementScreen`: displays live `team-control-v1` engine status (`Active`/`Standby`, active/queued/recovered counts) in the Guardrails section.
  - `ChatLocalTeamMode` renders recovered Team nodes from Rust.

## Unified Process-Wide Control Plane Channel
- `core-platform/.../TeamControlClient.kt` (`TeamControlChannel.get(context)`) is the sole process-wide `team-control-v1` channel shared by `agent-providers` and `feature-chat`.

---

## 7. Team Dot Group Chat

The Android Dot conversation store holds the current Solo and Group transcripts. It does not import older conversation formats on open. Each speaker receives a bounded excerpt of the current topic and the user message that triggered the turn. The transcript serves both the UI and the speaker context. Group routing and model settings live in Dot preferences.

`GroupChatRouter` consumes the Rust speaker plan for mentions, round robin, autonomous routing and capped auto relay. Multiple user messages are handled in submission order. `DotGroupRuntime` reuses live native member sessions. Resetting a room or topic closes its sessions. A delivery attempt with an unknown result ends that turn without submitting it to a replacement session.

Solo and Group publish reply text after the native turn reports completion. Pending bubbles indicate activity. Cancelled and failed turns do not promote interim text into the transcript or voice output. Codex selects its completed final-answer item, with a fallback to completed assistant items from older clients that omit the phase. Internal thought and tool markup is removed from Dot replies while fenced examples remain content.

The explicit `PURE_CHAT` / `WORK` selection is carried to both the native member session and the Rust per-turn context. A mode change retires the old bindings while retaining the visible transcript; historical chat text is not current execution authority. WORK uses the profile's existing group workspace and provider-native tools/permissions; it does not award unrestricted filesystem access or override native approvals. PURE_CHAT uses native tool restrictions where the provider exposes them. A work-mode Codex group member may enroll the existing scoped native Team root with verified write permissions; if enrollment is unavailable, direct native work remains available. Other providers can run their native tasks and participate through the existing group routing or as scoped children of a verified Team root.

WORK turns observe the exact member native session's v2 snapshot and event stream, pinned to its profile, runtime, provider, conversation, execution/generation and bridge epoch. The group displays native tool progress and uses the existing request panels; an answer is dispatched only to the still-current request publication on that member's native route. The local transcript keeps display summaries, not permission state or complete tool logs. WORK waits for a native terminal result or user cancellation rather than the short IM reply timeout.

The obsolete mutating `/rooms` API and the redundant room fields in live control-plane snapshots are retired. The three legacy persisted room fields are inert and still round-trip on disk so normal saves do not erase historical data. Current Dot group turns use the Android transcript directly through the existing stateless routing and context APIs; neither the group transcript nor CLI-native histories are removed. Dot coordinator teams continue using the existing Team Control channel for native team state, approvals, mailbox operations, and wakeups.

### Cross-model workspace and status projection
A delegated child uses its immediate parent's admitted native working directory by default. `worktree_path` retains the existing-path contract; the explicit `workspace_strategy: new_worktree` alone asks the shared Rust Git manager to create an isolated checkout from the parent's actual HEAD. Rust records the returned path on the existing reservation before native session preparation, then on the committed child. Nested delegations inherit the actual child working directory. Uncommitted edits stay in the source checkout. Neither completion nor cancellation merges or deletes a working tree. The public chat/Dot task capsule consumes scoped attempts, native graph nodes and mailbox receipts; delivery acceptance is not a running or successful turn. An ambiguous outcome is not replayed or shown as successful.
