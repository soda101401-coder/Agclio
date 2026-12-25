# Desktop-style workflows — frontend/backend integration contracts

The server and Android host own the actual work and authoritative receipts; the UI displays these contracts and sends explicit user intents. Capability absence means unsupported. These are API contracts, not a separate UI or a claim of real-device verification.

## Native offline Outbox / frontend contract
The UI can use queueOffline=true, queueDisplayText=originalEditorText, submissionTxnId=<stable existing pendingSubmissionId>, and onQueued(intentId) -> Boolean on RustAgentChatBackend.sendMessageWithAttachments. OnQueued is durable local admission only; return true only after the matching draft recovery row is durably removed. The local journal remains non-dispatchable until editor transfer acknowledgement, including process restart: transfer the staged editor draft to the queue, clear its editor/draft recovery entry once, and show Pending; do not call nativeAccepted/onAccepted or insert a fabricated transcript row. Defaults for online send and voice/native slash stay unchanged. A draft needs an authoritative native conversation ID and canonical runtime owner first; retain existing durable draft, not a second optimistic create/send. Direct/global remote and external Paseo with unproven local runtime cannot be implicitly replayed.
- offlineOutbox: StateFlow<List<OfflineOutboxEntry>> (intentId, SessionKey, createdAtMs, phase, visible original text, attachment count, error), offlineOutboxError: StateFlow<String?>, refreshOfflineOutbox(), retryOfflineIntent(id), cancelOfflineIntent(id).
- PENDING local stored/not dispatched; DISPATCHING atomic admission barrier; UNKNOWN after interruption only reconciles exact receipt, never retry/cancel as though unsent even if Missing; REJECTED certified no-dispatch can explicitly retry same intent or cancel; ACCEPTED durable Rust native acceptance, not completed turn; attachment owner receipt distinct.
- Rust POST /api/v2/sessions/receipt with exact frozen send envelope/profile/runtimeId returns accepted/unconfirmed/missing. Old host must advertise turn-receipt-query-v1 before send. Never send receipt-only flag to /command.
- App-private 32MiB total/16MiB row/128 rows, FIFO per exact active native key. Same original runtime and physical HOME identity must be proven in current view; no silent scope switch. Hidden body/settings/base64 not exposed in summary. Mutable external attachments refused. Accepted rows drop raw body and retain only metadata+keys until authenticated existing GET /api/v2/resources?profile=...&provider=...&conversationId=...&runtimeId=... confirms all keys for same canonical runtime owner. Never replay accepted.
- Queue admission errors surface onNotSent/offlineOutboxError. After receipt Rust projection produces transcript, not local queue.


---

## github-ci-repair-v1 frontend contract

Backend capability: `github-ci-repair-v1` on the existing session runtime. Do not expose this feature if the capability is absent. Use the same authenticated bridge/profile and routing headers as the selected existing session (including any existing provider generation headers). No separate account or token is needed.

POST `/api/v2/github/ci/preview`

```json
{
  "profile": "work",
  "provider": "codex",
  "conversationId": "existing-session-id",
  "runtimeId": "app:linux:debian",
  "repository": "owner/repo",
  "pullRequest": 7,
  "headSha": "0123456789abcdef0123456789abcdef01234567",
  "checkId": 42,
  "includeLogs": false
}
```

- The existing session must have a confirmed runtime owner (standalone may be null), unarchived state and confirmed workspace cwd. Android must still have the same selected installed environment/profile. The backend validates the GitHub repository/current open PR head SHA, actual completed failed check and, when logs are requested and available, Actions job ID/run ID/head/check ownership. Synthetic merge-SHA checks are not treated as PR head checks.
- Returns `success:true`, `sent:false`, `confirmationRequired:true`, `target` (profile/provider/conversationId/runtimeId/cwd), `source` (repository/pullRequest/pullUrl/headSha/checkId/checkUrl/checkBrowserUrl/checkName/conclusion/job), `evidence` (checkSummary/checkDetails and truncation flags, logs.status/text/truncated), `prompt`, `previewHash`, `redaction:"bestEffort"`, `localCheckoutVerified:false`. Local Git checkout is deliberately not claimed verified; user selects and confirms the actual target workspace and the prompt asks the model to verify repo/commit first.
- `logs.status`: notRequested / available / notAvailableForCheck / unavailable. Fetch only when the user opts in; metadata may still contain bounded check output. Capture is limited (128 KiB actual job logs, 8192-byte redacted preview tail, 256 KiB per metadata response). Logs, check output, and arbitrary secrets are untrusted; best-effort redaction cannot guarantee detection of all secrets. Show exact preview and target to user before any send. Never send from this endpoint.
- Save the original request, exact returned prompt, and previewHash until confirmation. Redaction and provenance come from the backend, not UI-supplied fake logs.

POST `/api/v2/github/ci/confirm`

```json
{
  "request": {"profile":"work","provider":"codex","conversationId":"existing-session-id","runtimeId":"app:linux:debian","repository":"owner/repo","pullRequest":7,"headSha":"0123456789abcdef0123456789abcdef01234567","checkId":42,"includeLogs":false},
  "previewHash":"<exact returned hash>",
  "reviewedPrompt":"<exact returned prompt>",
  "clientTxnId":"<unique stable ID for this confirmed user intent>",
  "confirmed":true
}
```

- Only send in response to explicit user confirmation. Existing Rust Send ledger is authority: accepted duplicate returns `deduplicated:true,receiptRecovered:true` and prior receipt without reading GitHub or dispatch again; reserved/unknown/mismatch never resend. Missing receipt causes real evidence/target revalidation before ordinary SessionCommand.Send. Changes cause 409; no hidden fallback. Target cwd/owner is rechecked inside the ordinary Send admission lock and product marker stripped before provider dispatch.
- Success/accepted means native admission, not completion. Preserve exact same clientTxnId and prompt for recovery. Do not mint a new ID automatically after timeouts, 409, or absence of outcome (UNKNOWN). Existing error shape: success:false, code, error, optional outcome. Only existing Send receipt outcome:notDispatched denotes confirmed rejection of that particular send; don't infer it from transport failure. Preview errors/403/401/503 must be shown, not converted into success. Confirmation refresh failures suppress notDispatched because a concurrent/earlier delivery could have succeeded. Re-review changed evidence before any separate new user intent. Do not auto-approve, push, merge, re-run a check, or upload raw CI logs.
- Existing bridge auth required; Android physical gh/account are reused with explicitly pinned profile storage and GH_CONFIG_DIR; no ambient token override, no credential extraction. Standalone uses native gh on the current host. If gh not installed/not authenticated or network unavailable, return real error.

Implementation notes: Orca's pinned b7888bb confirmation dialog is the interaction inspiration (select failure, visible task before send); validation/redaction, host scope and durable receipt recovery are Agclio-specific additions. Actual private PR/Actions logs were not fetched during development. 


---

## Workspace comparisons v1

Community reference: Orca fixed commit b7888bb9a3a69a0c8971f1081e965a692adb7d27, docs/site/content/docs/recipes/parallel-agents.mdx. Shared task/ref, independent worktrees, explicit comparison and selected continuation are comparable concepts. Agclio's durable receipt/verification safeguards are its own implementation.

Transport: when server capability `workspace-comparisons-v1` is present, use authenticated POST /api/v2/workspaces/comparisons. Every body carries profile, runtimeId (required for Android managed runtime), comparisonId (client-generated, stable alphanumeric/-/_ up to 80 chars), and operation. Scope also honors the existing profile header. HTTP 409 means refresh or resolve the existing record; never swap scope. Return is {success:true,comparison:{...}}; errors follow SessionRuntime's normal error wire.

## Flow

1. Existing POST /api/v2/workspaces/worktrees with operation=list supplies real project root, repositoryId, head. Confirm base with the user. Send prepare, e.g.

```json
{
  "operation":"prepare","profile":"default","runtimeId":"app:linux:ubuntu","comparisonId":"job-1",
  "project":"/opt/agclio/projects/my-app","repositoryId":"<real 64 hex ID>","baseSha":"<real HEAD SHA>",
  "task":"Fix the failing test","dispatchMode":"serial",
  "checks":[{"label":"Tests","argv":["cargo","test"],"timeoutSeconds":90}]
}
```

Rust creates two distinct branches/worktrees from that exact HEAD using the existing Git registry, with no force, reset, auto-commit or merge. It persists intent before creates, records each real path, and rechecks both clean base identities. Retry prepare with exactly the same immutable inputs to recover a known partial creation; a changed plan or branch/base conflicts. If external work changes original HEAD after only one creation, do not silently change base.

2. For each slot 0/1, select a provider/model/settings using existing native controls. Use existing /api/v2/sessions/command Create/Resume as appropriate to obtain a FRESH native session with that returned worktree path as cwd (provider-specific native creation fields stay native). A created session's canonical cwd/runtime must be confirmed by SessionRuntime. Bind each using the exact native key:

```json
{"operation":"bind","profile":"default","runtimeId":"app:linux:ubuntu","comparisonId":"job-1","slot":0,"provider":"codex","conversationId":"<actual native id>"}
```

Bind rejects same session in both slots, non-fresh user messages, changed runtime/profile/CWD/base, main worktree, stale or absent native snapshot, and missing worktree receipts. It does not synthesize a session or start a model implicitly. Paseo cannot create an empty native session (requires initialPrompt/attachment), so **fresh two-step comparison is unsupported for Paseo**, explicitly indicated by paseoFreshCreateSupported:false and 501 on bind; do not send its initial prompt twice. Other providers still need actual fresh canonical workspace receipts (e.g. Claude draft not yet prepared cannot pass bind). Creation remains the existing single SessionRuntime contract, not a second orchestration path. Platform/provider control headers use the existing session transport. Do not invent a provider owner.

3. Dispatch slot = 0 then 1 via operation=dispatch. Rust sends the immutable task through precisely the existing SessionRuntime dispatcher and turn_receipts ledger with deterministic clientTxnId per slot; no approval is automated. The immutable plan accepts `dispatchMode` = `serial` (default, including legacy records/requests) or explicitly selected `parallel`. Serial requires the other slot idle and either never dispatched or confirmed complete. For a confirmed non-Android standalone/remote bridge with a local native projects root and no managed host broker, projection `parallelDispatchSupported:true` allows the second slot to dispatch while the first has fresh, scope-bound native active-turn evidence. Android, Android bootstrap, any managed broker of uncertain platform, and missing native owner reject an explicit parallel plan; a client runtimeId or header cannot opt in. The existing provider transport may still serialize its own work. Parallel admission durably reserves each slot before releasing only the comparison state lock; response processing reloads the latest record and updates only its own slot. There are exactly two alternatives and no blind replays. Verification remains serial, and both must finish before checks/selection. Read ordinary session stream to show approvals, tools, thinking and native activity. Cancel/approve via existing scoped session commands. A durable accepted receipt is not a completed turn. Projection includes nativeSessionBound/nativeTaskComplete; do not infer it from Idle. Completion requires the original native epoch's real completion evidence and accepted native turn ID/terminal receipt, no interrupted marker, matching fresh task, sealed outputs. Missing evidence (provider/remote) is not success. Reserved/unconfirmed receipt is never blindly replayed; inspect the session and its original turn receipt. Confirmed non-dispatch can be retried by explicit dispatch.

4. After both nativeTaskComplete, display the fixed exact argv checks to the user, obtain user confirmation (actual UI consent; no model tool output fed here), and POST operation=verify with slot, distinct stable requestId and confirm:true. Each slot runs its immutable checks serially on its exact worktree. Android uses existing private WorkspaceGitHost/runtime ownership; standalone uses existing projects root. No shell string interpolated by Agclio. The explicitly authorized argv can itself contain a shell command, so this is a normal OS-host developer operation, NOT a security sandbox. No stdin, no caller-controlled environment, strips bridge credentials, bounded 1..90s and 64 KiB output per check. The real exit code (nonzero is a real failed check), elapsedMs, checkedHead, checkedTrackedFingerprint, captured text/truncation, and available native usage or null are receipts. Timeout, scope change, failed process launch or lost receipt is unconfirmed, never counted passed. A background native work lease keeps the host from idling while verification runs.

Poll operation=get with the same scope/id; immutable plan and alternatives are durable. Each verification has state running/complete/unconfirmed, passCount/checkCount, elapsedMs (null if missing timings), usage (actual session cumulative usage, null if not available), and results containing actual test exit/status/output. Complete means all requested tests returned actual exits, not that all passed. A retry with same verification requestId returns its record; a stale prior ID is refused, a new explicit ID can re-run, no automatic retry following bridge restart. A persisted running receipt without live worker is displayed unconfirmed. No UI rebuild required. The UI may remember the comparisonId as a navigation pointer, never as an authority.

Tracked staged and working changes are fingerprinted before and after each test and rechecked at selection. Untracked filenames and counts are observed; content of untracked files, ignored outputs and submodule working-tree contents are not fully certified (untrackedContentCovered:false). Do not label this cryptographic reproducible source certification; commit or track important new source before final verification. Normal tests generating untracked output are not treated as tracked code modifications. Changing tracked source during a test invalidates its comparison status.

5. When both complete, user chooses one with operation=select and slot. The backend rechecks both real worktree identities/base ancestry, session completion and current observed fingerprints. Stale verification returns conflict; re-run checks explicitly. Selected slot is then recorded durably, and UI resumes the actual key/path/provider with existing session API. No checkout elsewhere, pick winner automatically, merge, commit, push, remove or abandon the other branch. User owns those decisions.

## Validation evidence

The initial candidate was compiled with Rust 1.99.1 via real whole local-bridge test binary; 2/2 focused tests passed, including actual HTTP route/native Git two worktree creation, idempotent replays, fixture provider invoking original session dispatch ledger, actual standalone verification exit 7, duration/usage and persisted selected receipt, stale source rejection, synthetic idle rejection (comparison-tests-2.log). Final hardening adds stale prior verify request IDs, both-side fingerprint selection, dynamic completion projection/Paseo exclusion and Android environment filtering; central integrated rebuild/test required. No Android device verification, no real external model call, no desktop Windows/macOS run claimed. Exact user front-end not written.

