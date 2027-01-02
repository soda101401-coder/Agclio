//! Pure UI projection for run phase, blocking attention IDs, MCP tool progress,
//! and legacy slash-command hydration. Native provider records remain authoritative.
use crate::session_runtime::types::{
    CanonicalTerminalReceipt,
    ApprovalItem, CanonicalMcpToolProgress, CanonicalRunProjection, ProviderId, RunPhase,
    SessionSnapshot, SlashCommand,
};
use serde_json::Value;

fn approval_blocks_composer(approval: &ApprovalItem) -> bool {
    let top = approval.payload.get("isBlocking").and_then(Value::as_bool);
    let nested = approval
        .payload
        .pointer("/presentation/isBlocking")
        .and_then(Value::as_bool);
    top != Some(false) && nested != Some(false)
}

fn json_scalar_string(obj: Option<&Value>, key: &str) -> String {
    match obj.and_then(|v| v.get(key)) {
        Some(Value::String(s)) => s.trim().to_owned(),
        Some(Value::Number(n)) => n.to_string(),
        Some(Value::Bool(b)) => b.to_string(),
        _ => String::new(),
    }
}

fn approval_alert_identity(
    snapshot: &SessionSnapshot,
    approval: &ApprovalItem,
    runtime_id: Option<&str>,
) -> String {
    let owner_key = match snapshot.key.provider {
        ProviderId::Agy => Some("agyHub"),
        ProviderId::Codex => Some("codexOwner"),
        ProviderId::Claude => Some("claudeOwner"),
        ProviderId::Dsh => Some("dshOwner"),
        _ => None,
    };
    let owner = owner_key.and_then(|k| snapshot.native_ext.get(k));
    let runtime = {
        let primary = json_scalar_string(Some(&snapshot.native_ext), "runtimeId");
        if !primary.is_empty() {
            primary
        } else {
            let oc = json_scalar_string(Some(&snapshot.native_ext), "openCodeRuntimeId");
            if !oc.is_empty() {
                oc
            } else {
                runtime_id.unwrap_or("").trim().to_owned()
            }
        }
    };
    let generation = json_scalar_string(owner, "generation");
    let execution = json_scalar_string(Some(&snapshot.native_ext), "executionId");
    let turn = if matches!(snapshot.key.provider, ProviderId::Acp | ProviderId::Codex) {
        snapshot
            .run_state
            .active_turn_id
            .as_deref()
            .unwrap_or("")
            .trim()
            .to_owned()
    } else {
        String::new()
    };
    let parts = [
        runtime.as_str(),
        generation.as_str(),
        execution.as_str(),
        turn.as_str(),
        approval.kind.as_str(),
        approval.request_id.as_str(),
    ];
    parts
        .iter()
        .map(|part| format!("{}:{}", part.encode_utf16().count(), part))
        .collect::<Vec<_>>()
        .join("|")
}

fn is_compacting_view(snapshot: &SessionSnapshot, compacting: bool) -> bool {
    if compacting {
        return true;
    }
    let ext = &snapshot.native_ext;
    if ext.get("compacting").and_then(Value::as_bool) == Some(true) {
        return true;
    }
    if snapshot.key.provider == ProviderId::Acp {
        if let Some(status) = ext
            .pointer("/compaction/status")
            .and_then(Value::as_str)
            .map(|s| s.trim().to_ascii_lowercase())
        {
            if matches!(
                status.as_str(),
                "started" | "in_progress" | "running" | "compacting"
            ) {
                return true;
            }
        }
    }
    false
}

fn agy_has_background_activity(snapshot: &SessionSnapshot) -> bool {
    snapshot.key.provider == ProviderId::Agy
        && snapshot.run_state.phase == RunPhase::Idle
        && snapshot
            .native_ext
            .get("fullyIdle")
            .and_then(Value::as_bool)
            == Some(false)
}

pub(super) fn derive_run_projection(
    snapshot: &SessionSnapshot,
    compacting: bool,
    runtime_id: Option<&str>,
) -> CanonicalRunProjection {
    let raw_phase = match snapshot.run_state.phase {
        RunPhase::Idle => "IDLE",
        RunPhase::Starting => "WAITING_MODEL",
        RunPhase::Running => "GENERATING",
        RunPhase::WaitingApproval => "WAITING_APPROVAL",
        RunPhase::Cancelling => "GENERATING",
        RunPhase::Error => "FAILED",
    };
    let dsh_blocking_questions = if snapshot.key.provider == ProviderId::Dsh {
        snapshot
            .pending_approvals
            .iter()
            .filter(|a| matches!(a.kind.as_str(), "dsh_question" | "dsh_plan_review"))
            .count()
    } else {
        0
    };
    let phase = if snapshot.key.provider == ProviderId::Dsh
        && snapshot.run_state.phase == RunPhase::WaitingApproval
        && !snapshot.pending_approvals.is_empty()
        && dsh_blocking_questions == snapshot.pending_approvals.len()
    {
        "WAITING_INPUT"
    } else if snapshot.run_state.phase != RunPhase::Cancelling
        && is_compacting_view(snapshot, compacting)
        && matches!(raw_phase, "GENERATING" | "WAITING_MODEL")
    {
        "COMPACTING"
    } else if agy_has_background_activity(snapshot) {
        "GENERATING"
    } else {
        raw_phase
    };
    let foreground_active = matches!(
        raw_phase,
        "WAITING_MODEL" | "GENERATING" | "WAITING_APPROVAL"
    );
    let all_tasks_idle = !matches!(
        phase,
        "WAITING_MODEL" | "GENERATING" | "COMPACTING" | "WAITING_APPROVAL" | "WAITING_INPUT"
    );
    let pending_approval_count = snapshot
        .pending_approvals
        .len()
        .saturating_sub(dsh_blocking_questions)
        .min(u32::MAX as usize) as u32;
    let pending_input_count = if snapshot.key.provider == ProviderId::Dsh {
        Some(dsh_blocking_questions.min(u32::MAX as usize) as u32)
    } else {
        None
    };
    let mut attention_request_ids = Vec::new();
    for approval in &snapshot.pending_approvals {
        if !approval_blocks_composer(approval) || approval.request_id.trim().is_empty() {
            continue;
        }
        let id = approval_alert_identity(snapshot, approval, runtime_id);
        if !attention_request_ids.contains(&id) {
            attention_request_ids.push(id);
        }
    }
    CanonicalRunProjection {
        phase: phase.to_owned(),
        foreground_active,
        all_tasks_idle,
        pending_approval_count,
        pending_input_count,
        attention_request_ids,
    }
}

pub(super) fn derive_mcp_tool_progress(ext: &Value) -> Vec<CanonicalMcpToolProgress> {
    let Some(progress_obj) = ext.get("mcpToolProgress").and_then(Value::as_object) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for (entry_key, raw) in progress_obj {
        let Some(obj) = raw.as_object() else { continue };
        let Some(message) = obj
            .get("message")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let item_id = obj
            .get("itemId")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .unwrap_or(entry_key.as_str())
            .to_owned();
        let turn_id = obj
            .get("turnId")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        out.push(CanonicalMcpToolProgress {
            item_id,
            message: message.to_owned(),
            turn_id,
        });
    }
    out
}

pub(super) fn hydrate_slash_commands(snapshot: &mut SessionSnapshot) {
    if !snapshot.slash_commands.is_empty() {
        return;
    }
    let Some(raw_array) = snapshot
        .native_ext
        .get("slashCommands")
        .and_then(Value::as_array)
        .or_else(|| {
            snapshot
                .native_ext
                .get("availableCommands")
                .and_then(Value::as_array)
        })
    else {
        return;
    };
    let mut hydrated = Vec::new();
    for elem in raw_array {
        match elem {
            Value::String(s) => {
                let name = s.trim().trim_start_matches('/');
                if !name.is_empty() {
                    hydrated.push(SlashCommand {
                        name: name.to_owned(),
                        description: String::new(),
                        argument_hint: None,
                        source: None,
                    });
                }
            }
            Value::Object(obj) => {
                let Some(name) = obj
                    .get("name")
                    .and_then(Value::as_str)
                    .map(|s| s.trim().trim_start_matches('/'))
                    .filter(|s| !s.is_empty())
                else {
                    continue;
                };
                let description = obj
                    .get("description")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_owned();
                let argument_hint = obj
                    .get("input")
                    .and_then(|v| v.get("hint"))
                    .and_then(Value::as_str)
                    .or_else(|| obj.get("argumentHint").and_then(Value::as_str))
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
                let source = obj
                    .get("source")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
                hydrated.push(SlashCommand {
                    name: name.to_owned(),
                    description,
                    argument_hint,
                    source,
                });
            }
            _ => {}
        }
    }
    if !hydrated.is_empty() {
        snapshot.slash_commands = hydrated;
    }
}


fn primitive_str(obj: Option<&serde_json::Map<String, Value>>, key: &str) -> Option<String> {
    match obj?.get(key)? {
        Value::String(s) => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        _ => None,
    }
}

/// Derives an owner-verified terminal turn receipt from `native_ext["teamTurnReceipt"]`.
pub(super) fn derive_terminal_receipt(
    provider: ProviderId,
    ext: &Value,
) -> Option<CanonicalTerminalReceipt> {
    let ext_obj = ext.as_object()?;
    let receipt = ext_obj.get("teamTurnReceipt")?.as_object()?;
    let turn_id = receipt
        .get("turnId")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())?
        .to_owned();
    let phase = match receipt.get("status").and_then(Value::as_str) {
        Some("COMPLETED") => "COMPLETED",
        Some("FAILED") => "FAILED",
        Some("CANCELLED") => "CANCELED",
        _ => return None,
    };
    let runtime = primitive_str(Some(receipt), "runtimeId");
    let generation = primitive_str(Some(receipt), "generation");
    let execution = primitive_str(Some(receipt), "executionId");
    let same_owner = |owner_key: &str| {
        let owner = ext_obj.get(owner_key).and_then(Value::as_object);
        owner.is_some()
            && runtime.is_some()
            && generation.is_some()
            && runtime == primitive_str(owner, "runtimeId")
            && generation == primitive_str(owner, "generation")
    };
    let owned = match provider {
        ProviderId::Agy => same_owner("agyHub"),
        ProviderId::Codex => same_owner("codexOwner"),
        ProviderId::Claude => same_owner("claudeOwner"),
        ProviderId::Dsh => {
            let owner = ext_obj.get("dshOwner").and_then(Value::as_object);
            generation.is_some()
                && generation == primitive_str(owner, "generation")
                && ((primitive_str(owner, "kind").as_deref() == Some("hosted")
                    && runtime.is_some()
                    && runtime == primitive_str(owner, "runtimeId"))
                    || (primitive_str(owner, "kind").as_deref() == Some("direct")
                        && runtime.is_none()))
        }
        ProviderId::Opencode => {
            let term = ext_obj.get("openCodeTerminal").and_then(Value::as_object);
            runtime.is_some()
                && generation.is_some()
                && runtime == primitive_str(Some(ext_obj), "openCodeRuntimeId")
                && generation == primitive_str(term, "generation")
                && Some(turn_id.as_str()) == primitive_str(term, "executionId").as_deref()
        }
        ProviderId::Acp => {
            runtime.is_some()
                && execution.is_some()
                && runtime == primitive_str(Some(ext_obj), "runtimeId")
                && execution == primitive_str(Some(ext_obj), "executionId")
        }
    };
    if !owned {
        return None;
    }
    let parts = [
        runtime.as_deref().unwrap_or(""),
        generation.as_deref().unwrap_or(""),
        execution.as_deref().unwrap_or(""),
        turn_id.as_str(),
    ];
    let identity = parts
        .iter()
        .map(|part| format!("{}:{}", part.len(), part))
        .collect::<Vec<_>>()
        .join("|");
    let summary = receipt
        .get("summary")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let counter = match provider {
        ProviderId::Dsh => ext_obj
            .get("dshTeamTerminal")
            .and_then(|v| v.get("counter"))
            .and_then(Value::as_u64),
        ProviderId::Opencode => ext_obj
            .get("openCodeTerminal")
            .and_then(|v| v.get("counter"))
            .and_then(Value::as_u64),
        _ => None,
    };
    Some(CanonicalTerminalReceipt {
        identity,
        turn_id,
        phase: phase.to_owned(),
        summary,
        counter,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{
        run_directory,
        store::SessionStore,
        types::{RunState, SessionCanonicalMeta, SessionDelta, SessionKey},
    };
    use serde_json::json;

    fn key(provider: ProviderId, id: &str) -> SessionKey {
        SessionKey::validated("default", provider, id).unwrap()
    }

    #[test]
    fn dsh_waiting_input_vs_mixed_approval_counts() {
        let store = SessionStore::new();
        let k = key(ProviderId::Dsh, "dsh-p2");
        store.apply_delta(
            &k,
            SessionDelta::ApprovalAdded {
                approval: ApprovalItem {
                    request_id: "q-1".to_owned(),
                    kind: "dsh_question".to_owned(),
                    title: "Question".to_owned(),
                    preview: None,
                    options: Vec::new(),
                    payload: json!({}),
                },
            },
        );
        let snap = store.snapshot(&k).unwrap();
        let proj = snap.canonical_meta.run_projection.as_ref().unwrap();
        assert_eq!(proj.phase, "WAITING_INPUT");
        assert!(proj.foreground_active);
        assert!(!proj.all_tasks_idle);
        assert_eq!(proj.pending_approval_count, 0);
        assert_eq!(proj.pending_input_count, Some(1));

        store.apply_delta(
            &k,
            SessionDelta::ApprovalAdded {
                approval: ApprovalItem {
                    request_id: "a-2".to_owned(),
                    kind: "command".to_owned(),
                    title: "Run shell".to_owned(),
                    preview: None,
                    options: Vec::new(),
                    payload: json!({}),
                },
            },
        );
        let snap2 = store.snapshot(&k).unwrap();
        let proj2 = snap2.canonical_meta.run_projection.as_ref().unwrap();
        assert_eq!(proj2.phase, "WAITING_APPROVAL");
        assert_eq!(proj2.pending_approval_count, 1);
        assert_eq!(proj2.pending_input_count, Some(1));
    }

    #[test]
    fn compacting_and_agy_background_active_phase_precedence() {
        let store = SessionStore::new();
        let acp_k = key(ProviderId::Acp, "acp-p2");
        store.apply_delta(
            &acp_k,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Running,
                    active_turn_id: Some("t-1".to_owned()),
                    status_text: None,
                    error: None,
                },
            },
        );
        store.apply_delta(
            &acp_k,
            SessionDelta::NativeExtPatched {
                patch: json!({ "compaction": { "status": "running" } }),
            },
        );
        let acp = store.snapshot(&acp_k).unwrap();
        assert_eq!(
            acp.canonical_meta.run_projection.as_ref().unwrap().phase,
            "COMPACTING"
        );
        // Cancelling must not be overridden by COMPACTING.
        store.apply_delta(
            &acp_k,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Cancelling,
                    active_turn_id: Some("t-1".to_owned()),
                    status_text: None,
                    error: None,
                },
            },
        );
        let acp_cancel = store.snapshot(&acp_k).unwrap();
        assert_eq!(
            acp_cancel
                .canonical_meta
                .run_projection
                .as_ref()
                .unwrap()
                .phase,
            "GENERATING"
        );

        let agy_k = key(ProviderId::Agy, "agy-p2");
        store.apply_delta(
            &agy_k,
            SessionDelta::NativeExtPatched {
                patch: json!({ "fullyIdle": false }),
            },
        );
        let agy = store.snapshot(&agy_k).unwrap();
        let agy_proj = agy.canonical_meta.run_projection.as_ref().unwrap();
        assert_eq!(agy_proj.phase, "GENERATING");
        assert!(!agy_proj.foreground_active);
        assert!(!agy_proj.all_tasks_idle);
        assert_eq!(agy_proj.pending_input_count, None);
    }

    #[test]
    fn attention_ids_filter_nonblocking_resist_forgery_and_propagate_to_run_directory() {
        let store = SessionStore::new();
        let k = key(ProviderId::Codex, "codex-p2");
        store.apply_delta(
            &k,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Running,
                    active_turn_id: Some("turn-9".to_owned()),
                    status_text: None,
                    error: None,
                },
            },
        );
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "runtimeId": "rt-1",
                    "codexOwner": { "generation": 4 },
                    "executionId": "exec-7"
                }),
            },
        );
        for (req_id, payload) in [
            ("req-1", json!({})),
            ("req-nonblock-top", json!({ "isBlocking": false })),
            (
                "req-nonblock-pres",
                json!({ "presentation": { "isBlocking": false } }),
            ),
        ] {
            store.apply_delta(
                &k,
                SessionDelta::ApprovalAdded {
                    approval: ApprovalItem {
                        request_id: req_id.to_owned(),
                        kind: "command".to_owned(),
                        title: "Allow".to_owned(),
                        preview: None,
                        options: Vec::new(),
                        payload,
                    },
                },
            );
        }
        let snap = store.snapshot(&k).unwrap();
        let proj = snap.canonical_meta.run_projection.as_ref().unwrap();
        assert_eq!(
            proj.attention_request_ids,
            vec!["4:rt-1|1:4|6:exec-7|6:turn-9|7:command|5:req-1".to_owned()]
        );

        let dir_row = run_directory::observation_without_voice(&snap);
        assert_eq!(
            dir_row.canonical_meta.run_projection,
            snap.canonical_meta.run_projection
        );

        // Caller-supplied CanonicalMetaUpdated must not forge run_projection.
        let mut forged = SessionCanonicalMeta::default();
        forged.run_projection = Some(CanonicalRunProjection {
            phase: "FAILED".to_owned(),
            foreground_active: false,
            all_tasks_idle: true,
            pending_approval_count: 99,
            pending_input_count: None,
            attention_request_ids: vec!["forged".to_owned()],
        });
        let ev = store.apply_delta(
            &k,
            SessionDelta::CanonicalMetaUpdated {
                canonical_meta: forged,
            },
        );
        let SessionDelta::CanonicalMetaUpdated { canonical_meta } = &ev.delta else {
            panic!("unexpected delta");
        };
        assert_eq!(canonical_meta.run_projection.as_ref().unwrap().phase, "WAITING_APPROVAL");
        assert_eq!(
            canonical_meta.run_projection.as_ref().unwrap().attention_request_ids,
            vec!["4:rt-1|1:4|6:exec-7|6:turn-9|7:command|5:req-1".to_owned()]
        );
    }

    #[test]
    fn mcp_tool_progress_and_slash_commands_hydrate_and_clear_explicitly() {
        let store = SessionStore::new();
        let k = key(ProviderId::Acp, "acp-hydrate");
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "mcpToolProgress": {
                        "fallback-key": { "message": "Indexing...", "turnId": "t-1" },
                        "k2": { "itemId": "tool-2", "message": "Querying..." }
                    },
                    "availableCommands": [
                        "/compact",
                        {
                            "name": "/review",
                            "description": "Review diff",
                            "input": { "hint": "[branch]" }
                        }
                    ]
                }),
            },
        );
        let snap = store.snapshot(&k).unwrap();
        let progress = snap.canonical_meta.mcp_tool_progress.as_ref().unwrap();
        assert_eq!(progress.len(), 2);
        assert!(progress.iter().any(|p| {
            p.item_id == "fallback-key"
                && p.message == "Indexing..."
                && p.turn_id.as_deref() == Some("t-1")
        }));
        assert!(progress.iter().any(|p| {
            p.item_id == "tool-2" && p.message == "Querying..." && p.turn_id.is_none()
        }));
        assert_eq!(snap.slash_commands.len(), 2);
        assert_eq!(snap.slash_commands[0].name, "compact");
        assert_eq!(snap.slash_commands[1].name, "review");
        assert_eq!(snap.slash_commands[1].description, "Review diff");
        assert_eq!(
            snap.slash_commands[1].argument_hint.as_deref(),
            Some("[branch]")
        );

        // Clearing mcpToolProgress leaves Some(empty) so clients clear stale progress.
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({ "mcpToolProgress": null }),
            },
        );
        let cleared = store.snapshot(&k).unwrap();
        assert_eq!(cleared.canonical_meta.mcp_tool_progress, Some(Vec::new()));
    }

    #[test]
    fn terminal_receipt_and_plan_active_project_into_canonical_meta() {
        let store = SessionStore::new();
        let k = SessionKey::validated("default", ProviderId::Codex, "term-1").unwrap();
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "codexOwner": { "runtimeId": "r", "generation": 7 },
                    "teamTurnReceipt": {
                        "runtimeId": "r",
                        "generation": "7",
                        "turnId": "turn-1",
                        "status": "COMPLETED"
                    },
                    "plan": { "active": true }
                }),
            },
        );
        let snap = store.snapshot(&k).unwrap();
        assert!(snap.canonical_meta.plan_mode);
        let receipt = snap.canonical_meta.terminal_receipt.as_ref().unwrap();
        assert_eq!(receipt.turn_id, "turn-1");
        assert_eq!(receipt.phase, "COMPLETED");
        assert_eq!(receipt.identity, "1:r|1:7|0:|6:turn-1");

        // Owner generation bump invalidates the stale receipt.
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({ "codexOwner": { "runtimeId": "r", "generation": 8 } }),
            },
        );
        let stale = store.snapshot(&k).unwrap();
        assert!(stale.canonical_meta.terminal_receipt.is_none());
    }

    #[test]
    fn terminal_receipt_projects_summary_and_provider_counters() {
        let store = SessionStore::new();
        let claude = key(ProviderId::Claude, "claude-summary");
        store.apply_delta(
            &claude,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "claudeOwner": { "runtimeId": "rt-c", "generation": 4 },
                    "teamTurnReceipt": {
                        "turnId": "turn-c1",
                        "status": "COMPLETED",
                        "runtimeId": "rt-c",
                        "generation": "4",
                        "summary": "Final Claude summary"
                    }
                }),
            },
        );
        let c_receipt = store
            .snapshot(&claude)
            .unwrap()
            .canonical_meta
            .terminal_receipt
            .unwrap();
        assert_eq!(c_receipt.turn_id, "turn-c1");
        assert_eq!(c_receipt.phase, "COMPLETED");
        assert_eq!(c_receipt.summary.as_deref(), Some("Final Claude summary"));
        assert_eq!(c_receipt.counter, None);

        let dsh = key(ProviderId::Dsh, "dsh-counter");
        store.apply_delta(
            &dsh,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "dshOwner": { "kind": "hosted", "runtimeId": "rt-d", "generation": "9" },
                    "dshTeamTerminal": { "counter": 3, "seq": 12, "kind": "completed", "generation": "9" },
                    "teamTurnReceipt": {
                        "turnId": "7",
                        "status": "COMPLETED",
                        "runtimeId": "rt-d",
                        "generation": "9"
                    }
                }),
            },
        );
        let d_receipt = store
            .snapshot(&dsh)
            .unwrap()
            .canonical_meta
            .terminal_receipt
            .unwrap();
        assert_eq!(d_receipt.phase, "COMPLETED");
        assert_eq!(d_receipt.counter, Some(3));
        assert_eq!(d_receipt.summary, None);

        let oc = key(ProviderId::Opencode, "oc-counter");
        store.apply_delta(
            &oc,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "openCodeRuntimeId": "rt-o",
                    "openCodeTerminal": { "kind": "cancelled", "counter": 5, "executionId": "ev-5", "generation": "g2", "seq": 8 },
                    "teamTurnReceipt": {
                        "turnId": "ev-5",
                        "status": "CANCELLED",
                        "runtimeId": "rt-o",
                        "generation": "g2"
                    }
                }),
            },
        );
        let o_receipt = store
            .snapshot(&oc)
            .unwrap()
            .canonical_meta
            .terminal_receipt
            .unwrap();
        assert_eq!(o_receipt.phase, "CANCELED");
        assert_eq!(o_receipt.counter, Some(5));
    }
}
