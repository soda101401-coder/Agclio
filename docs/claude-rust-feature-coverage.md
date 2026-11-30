# Claude Code Rust migration — native capability coverage

Baseline: `e6664aa`. Production Android and remote Go remain unchanged in phase 1.

## Sources

- [Claude CLI reference](https://code.claude.com/docs/en/cli-reference): native print-mode stream-json, session ID/resume, model, permissions, effort, authentication commands.
- [Claude Agent SDK](https://code.claude.com/docs/en/agent-sdk/overview) and [official Python client](https://github.com/anthropics/claude-agent-sdk-python/blob/main/src/claude_agent_sdk/client.py): subprocess transport and control requests; no separate model or tool runner.
- [Community Go protocol reference](https://github.com/Roasbeef/claude-agent-sdk-go/blob/main/docs/cli-protocol.md) and existing `agy_ide_bridge/pkg/claude/{manager,control,handlers}.go`: raw control request/response, one process per chat, replay and resume. The stdio permission callback is an SDK transport detail, not a stable public RPC specification; validate against installed CLI versions.

## Coverage

| Area | Phase 1 | Remaining |
| --- | --- | --- |
| Runtime | Source implementation: one CLI per session, existing stdio-v1 owned_tree, explicit plan, generation, stop/reap | Android environment mapping, actual process cleanup, idle reaping, existing-session handoff |
| Conversation | Source implementation: native new/resume flags, raw bidirectional stream-json, bounded generation-scoped replay | Existing WebSocket wire format, history offset/cut, command_lifecycle busy state, reconnect, native init and session identity verification |
| Approval | Source implementation: correlate CLI request IDs per generation, reject stale/duplicate/cancelled replies | Native question/elicitation, exact control cancellation and SDK-version fixtures, UI integration, pending snapshot if replay gap |
| Account/models/usage | Launch model/effort/permission flags only | Native login/status/logout, account and quota, initialization response, settings/sandbox |
| MCP, skills, plugins, hooks, agents | Native CLI settings sources preserved | Management and dynamic control, existing private config compatibility |
| Subagents/tasks/history/diff/rewind | Raw event relay only | Native history, task lifecycle, checkpoints, fork and file rewind |
| Attachments/context/token/errors | Raw native messages/results, transport failure status | Attachment path mapping, native error details, usage accounting and context UI |
| Compatibility | Opt-in local host routes only; existing Go untouched | Kotlin routing and existing frontend contract, remote compatibility regression |

## Preview boundary

Only the authenticated standalone Rust host can mount the new routes, with explicit `AGCLIO_CLAUDE_PREVIEW=1`. Android does not enable this in phase 1. No Go process is stopped automatically. Do not bind a session concurrently with a Go or TUI owner; cross-owner exclusion and environment identity must precede production cutover.

Routes: `/api/local/claude/{id}/{bind,send,events,stop,forget}`. The bind accepts a trusted runtime argv prefix, cwd, environment and native options; it does not search host PATH. Native session ID is a UUID. Generation is required on subsequent operations; replay reports a gap rather than silently dropping events. A successful send means pipe write only, not task success. The CLI's system init is observed separately from launch. Forget only discards in-memory replay after confirmed reaping, not transcripts.

Preview bounds: eight retained sessions, 8 MiB frame, 16 MiB replay per session, 256 outstanding control IDs and 16,384 unique inbound request IDs per generation (fail closed on exhaustion). Pending correlation retains IDs only. No automatic replay/retry after ambiguous input write. Existing Android client uses `/api/claude/session` WebSocket and REST; it has not been redirected.

Static source only. No compilation, test execution, APK build or device validation. Added unit test source for approval correlation and replay cursor; neither run. Next phase should first cover ownership handoff, native transcript/WS compatibility and exact initialization/control fixtures, not add independent persistent services.
