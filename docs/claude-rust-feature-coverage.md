# Claude Code Rust migration — native capability coverage

Baseline: `e6664aa`. Production Android and remote Go remain unchanged in phase 1.

## Sources

- [Claude CLI reference](https://code.claude.com/docs/en/cli-reference): native print-mode stream-json, session ID/resume, model, permissions, effort, authentication commands.
- [Claude Agent SDK](https://code.claude.com/docs/en/agent-sdk/overview) and [official Python client](https://github.com/anthropics/claude-agent-sdk-python/blob/main/src/claude_agent_sdk/client.py): subprocess transport and control requests; no separate model or tool runner.
- [Community Go protocol reference](https://github.com/Roasbeef/claude-agent-sdk-go/blob/main/docs/cli-protocol.md) and existing `agy_ide_bridge/pkg/claude/{manager,control,handlers}.go`: raw control request/response, one process per chat, replay and resume. The stdio permission callback is an SDK transport detail, not a stable public RPC specification; validate against installed CLI versions.

## Coverage

| Area | Phase 1–2 | Remaining |
| --- | --- | --- |
| Runtime | Source implementation: one CLI per session, existing stdio-v1 owned_tree, explicit plan, generation, stop/reap | Android environment mapping, actual process cleanup, idle reaping, existing-session handoff; idle restart now stops only after writer-serialized busy check |
| Conversation | Source implementation: native new/resume flags, raw bidirectional stream-json, bounded generation-scoped replay | Bound preview WebSocket wire envelopes, command UUID lifecycle, native init session-ID check, mapped transcript offset and read-only parent graph; production lazy binding/reconnect, history cut/fork, native version fixtures |
| Approval | Source implementation: correlate CLI request IDs per generation, reject stale/duplicate/cancelled replies | Native question/elicitation, exact control cancellation and SDK-version fixtures, UI integration, pending snapshot if replay gap |
| Account/models/usage | Launch model/effort/permission flags only | Native login/status/logout, account and quota, initialization response, settings/sandbox |
| MCP, skills, plugins, hooks, agents | Native CLI settings sources preserved | Management and dynamic control, existing private config compatibility |
| Subagents/tasks/history/diff/rewind | Raw event relay only | Native history, task lifecycle, checkpoints, fork and file rewind |
| Attachments/context/token/errors | Raw native messages/results, transport failure status | Attachment path mapping, native error details, usage accounting and context UI |
| Compatibility | Opt-in local host routes only; existing Go untouched | Kotlin routing, generation-aware reconnect and legacy REST compatibility, remote compatibility regression |

## Preview boundary

Only the authenticated standalone Rust host can mount the new routes, with explicit `AGCLIO_CLAUDE_PREVIEW=1`. Android does not enable this in phase 1. No Go process is stopped automatically. Do not bind a session concurrently with a Go or TUI owner; cross-owner exclusion and environment identity must precede production cutover.

Routes: `/api/local/claude/{id}/{bind,send,events,stop,forget}`. The bind accepts a trusted runtime argv prefix, cwd, environment and native options; it does not search host PATH. Native session ID is a UUID. Generation is required on subsequent operations; replay reports a gap rather than silently dropping events. A successful send means pipe write only, not task success. The CLI's system init is observed separately from launch. Forget only discards in-memory replay after confirmed reaping, not transcripts.

Preview bounds: eight retained sessions, 8 MiB frame, 16 MiB replay per session, 256 outstanding control IDs and 16,384 unique inbound request IDs per generation (fail closed on exhaustion). Pending correlation retains IDs only. No automatic replay/retry after ambiguous input write. Existing Android client uses `/api/claude/session` WebSocket and REST; it has not been redirected.

Static source only. No compilation, test execution, APK build or device validation. Added unit test source for approval correlation and replay cursor; neither run. Next phase should first cover ownership handoff, native transcript/WS compatibility and exact initialization/control fixtures, not add independent persistent services.

## Phase 2 — bound conversation transport and history

Baseline `794373d`. The new local `/{id}/socket?generation=...&since=...` uses the existing Android `bridge_line`, `bridge_state` envelopes, with cursor-gap detection and notification-driven replay; socket disconnect does not kill the CLI or cancel admitted writes. One CLI generation stays fixed for the socket. Reject config/restart frames requiring new launch options, rather than silently changing live settings. `/{id}/restart` only stops an idle process; a new bind is required. The existing Android auto-spawn and automatic reconnect are not yet switched to the preview routes.

Track prompt UUID admission and native command_lifecycle completed/cancelled (legacy result fallback); do not equate pipe write with task completion. Native system/init must match the bound session ID. Community reference: [Go SDK v4](https://pkg.go.dev/github.com/Flohs/claude-agent-sdk-go/v4@v4.11.0), which also recognizes the older system/command_lifecycle shape; official [Python SDK query transport](https://github.com/anthropics/claude-agent-sdk-python/blob/main/src/claude_agent_sdk/_internal/query.py) and [CLI reference](https://code.claude.com/docs/en/cli-reference). These are source references, not installed-version verification.

Optional trusted host `transcript_dir` in the launch plan maps a single native project directory to the session UUID's existing JSONL file. Capture pre-launch byte offset, refuse accidental new-session overwrite, expose generation-scoped read-only `/{id}/history?generation=...&full=true`. Parent chain and sibling tool results follow the old Go History algorithm, no transcript mutation; bounded reads, file type and final-component symlink checks. Directory mapping must come from Android, not guest cwd guessing. No general filesystem service changes. Subagent history, session indexing, transcript owner handoff, rewind/cut and archive remain unimplemented. No builds/tests run; added lifecycle and history graph fixture source.