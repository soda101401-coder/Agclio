# Local external MCP (including XiaoAi)

The existing loopback Streamable HTTP gateway listens on 127.0.0.1, uses its own
Bearer pairing and separate opt-in inspection and drive permissions. No
automatic approval is introduced. A pairing grants only the currently selected,
installed **local** runtime/profile, not a remotely configured UI endpoint.

Android wakes/attaches the existing runtime owner and fences the selected
profile, runtime, installation identity, executor revision and owner. Private
Rust host-control authentication (not the external MCP Bearer) is required.
The gateway rechecks permissions before admission; no ChatViewModel or
focused conversation is consulted or changed.

Rust uses registered drivers and persisted provider selection/at-rest auth for
list_agents. list_sessions/get_session read confirmed, non-archived Rust
snapshots scoped to the selected runtime, including restored projections. No
native CLI discovery/wake occurs during observation; this is not a native
history import. run_agent resolves an existing session by provider/ID, or
creates a real native session in the installed projects directory with the
saved enabled new-chat provider preference or explicit agent. New ACP/Paseo
sessions require their real native target; the latter's initial prompt is sent
as part of native Create, never Create plus Send. Native permissions are not
overridden. Existing Send uses the established durable turn receipt and
generation-pinned native observation. The external intent record persists
request-to-creation/session/outcome binding, input digest only, and never
authorizes repeating an unconfirmed native create/send.

stop_session requires the exact current explicit session and a confirmed active
turn; rejects ambiguous IDs, changed owner, unknown/idle turns and queued work.
stopped=true confirms native cancellation was requested, not terminal exit.

MCP protocol/connection and old tools/arguments stay compatible. run_agent
accepts optional request_id (ASCII alphanumeric, underscore or hyphen, max
128) and target (required for new ACP/Paseo). Exact repeated request ID returns
the same receipt; conflicting intent refuses. Legacy callers derive a request
ID from gateway generation, RPC ID and intent; retries across restarts require
explicit request_id. get_session supports session_id + optional agent, or
request_id to query the exact external receipt; if provided together they must
match. stop_session accepts optional agent/expected turn_id. wait_seconds
remains 0–25. Starting/unknown is not completed; lost transport returns the
request_id for polling. After owner restart, an interrupted reservation is
unknown and never automatically re-executed. A new request_id is a new intent.
Session results include profile/runtime and actual native turn ID if available.

Source study: T3 Code 8ac4eb31593be4164d257f8b3fdbbb3d053e3693
apps/server/src/orchestration-v2/ProviderSessionManager.ts (server session owner,
MCP registry, idle lifetime); Jockey c74493573efd2a9e90ef98579cd6e71f09eceaaa
src-tauri/src/engine/service.rs (head validation, shared engine routing,
server-side reservation). No source transplanted; retain existing native
adapters and Android lifecycle/permission boundaries.

Validation: host JVM and Rust HTTP/native fixtures, Android ARM64 cross-check;
not actual XiaoAi/phone integration. Device acceptance: pair on Android,
cold owner wake, selected-profile fence, native login, run/reply/stop in
background, permission revocation and UI focus unchanged.
