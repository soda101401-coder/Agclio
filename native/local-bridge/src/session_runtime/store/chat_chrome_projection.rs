//! Pure UI projection for chat chrome, AGY queue client IDs, DSH internal
//! subagent directory IDs, and cloud account binding.
//! Native provider records remain authoritative.
use crate::session_runtime::types::{
    CanonicalAgyHubOwner, CanonicalAgyQuotaRefresh, CanonicalChatChrome, ProviderId, RunPhase,
    SessionQueueEntry, SessionSnapshot,
};

fn scalar_string(value: Option<&Value>) -> Option<String> {
    match value? {
        Value::String(s) => {
            let trimmed = s.trim();
            (!trimmed.is_empty()).then(|| trimmed.to_owned())
        }
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}
use serde_json::Value;
use std::collections::{BTreeMap, HashSet};

pub(super) fn derive(
    snapshot: &SessionSnapshot,
    queued_items: &[SessionQueueEntry],
) -> CanonicalChatChrome {
    let ext = &snapshot.native_ext;
    let can_resume_dsh_queue = snapshot.key.provider == ProviderId::Dsh
        && snapshot.run_state.phase == RunPhase::Idle
        && ext
            .get("dshQueue")
            .and_then(Value::as_array)
            .is_some_and(|arr| {
                arr.iter()
                    .any(|row| row.get("placement").and_then(Value::as_str) == Some("queued"))
            });

    let mut dsh_internal_subagent_ids = Vec::new();
    if snapshot.key.provider == ProviderId::Dsh {
        if let Some(catalog) = ext.get("dshSubagentCatalog").and_then(Value::as_array) {
            for row in catalog {
                let Some(obj) = row.as_object() else { continue };
                if obj.get("mode").and_then(Value::as_str) == Some("external") {
                    continue;
                }
                if let Some(id) = obj
                    .get("id")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                {
                    let owned = id.to_owned();
                    if !dsh_internal_subagent_ids.contains(&owned) {
                        dsh_internal_subagent_ids.push(owned);
                    }
                }
            }
        }
    }

    let agy_queued_client_ids = if snapshot.key.provider == ProviderId::Agy {
        let observed_epoch = ext
            .get("agyQueueObservedEpoch")
            .and_then(|v| v.as_u64().or_else(|| v.as_i64().and_then(|i| u64::try_from(i).ok())));
        if observed_epoch == Some(snapshot.bridge_epoch) {
            let queue_ids: HashSet<&str> = queued_items.iter().map(|q| q.id.as_str()).collect();
            let mut client_ids = Vec::new();
            if let Some(slots) = ext.get("agyQueuedSlots").and_then(Value::as_array) {
                for slot in slots {
                    let Some(obj) = slot.as_object() else { continue };
                    let Some(slot_id) = obj.get("id").and_then(Value::as_str) else { continue };
                    if !queue_ids.contains(slot_id) {
                        continue;
                    }
                    if let Some(cid) = obj
                        .get("clientMessageId")
                        .and_then(Value::as_str)
                        .filter(|s| !s.is_empty())
                    {
                        let owned = cid.to_owned();
                        if !client_ids.contains(&owned) {
                            client_ids.push(owned);
                        }
                    }
                }
            }
            Some(client_ids)
        } else {
            None
        }
    } else {
        None
    };

    let cloud_account = ext
        .get("cloudAccount")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);

    let mut acp_steer_receipts = BTreeMap::new();
    if snapshot.key.provider == ProviderId::Acp {
        if let Some(execution_id) = ext.get("executionId").and_then(Value::as_str).filter(|s| !s.is_empty()) {
            if let Some(receipts) = ext.get("acpSteerReceipts").and_then(Value::as_object) {
                for (txn, row) in receipts {
                    let Some(obj) = row.as_object() else { continue };
                    if obj.get("executionId").and_then(Value::as_str) != Some(execution_id) {
                        continue;
                    }
                    if let Some(reason) = obj.get("stopReason").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                        acp_steer_receipts.insert(txn.clone(), reason.to_owned());
                    }
                }
            }
        }
    }

    let dsh_direct_owner_generation = if snapshot.key.provider == ProviderId::Dsh {
        ext.get("dshOwner")
            .and_then(Value::as_object)
            .filter(|o| o.get("kind").and_then(Value::as_str) == Some("direct"))
            .and_then(|o| o.get("generation"))
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
    } else {
        None
    };

    let agy_hub_owner = if snapshot.key.provider == ProviderId::Agy {
        ext.get("agyHub").and_then(Value::as_object).and_then(|hub| {
            let runtime_id = scalar_string(hub.get("runtimeId"));
            let generation = scalar_string(hub.get("generation"));
            if runtime_id.is_some() || generation.is_some() {
                Some(CanonicalAgyHubOwner { runtime_id, generation })
            } else {
                None
            }
        })
    } else {
        None
    };

    let agy_quota_refresh = if snapshot.key.provider == ProviderId::Agy {
        ext.get("agyQuotaRefresh").and_then(Value::as_object).and_then(|receipt| {
            let runtime_id = scalar_string(receipt.get("runtimeId"));
            let generation = scalar_string(receipt.get("generation"));
            let turn_id = scalar_string(receipt.get("turnId"));
            let updated_at_ms = receipt.get("updatedAtMs").and_then(Value::as_i64);
            if runtime_id.is_some() || generation.is_some() || turn_id.is_some() || updated_at_ms.is_some() {
                Some(CanonicalAgyQuotaRefresh {
                    runtime_id,
                    generation,
                    turn_id,
                    updated_at_ms,
                })
            } else {
                None
            }
        })
    } else {
        None
    };

    let claude_quota_signal = if snapshot.key.provider == ProviderId::Claude {
        let owner = ext.get("claudeOwner").filter(|v| !v.is_null());
        let rate_limit = ext.get("rateLimit").filter(|v| !v.is_null());
        if owner.is_some() || rate_limit.is_some() {
            serde_json::to_string(&(owner, rate_limit)).ok()
        } else {
            None
        }
    } else {
        None
    };

    let claude_owner_signal = if snapshot.key.provider == ProviderId::Claude {
        ext.get("claudeOwner")
            .filter(|v| !v.is_null())
            .and_then(|v| serde_json::to_string(v).ok())
    } else {
        None
    };

    let dsh_active_permission = if snapshot.key.provider == ProviderId::Dsh {
        ext.get("permissions")
            .and_then(Value::as_object)
            .and_then(|p| scalar_string(p.get("currentValue")))
    } else {
        None
    };

    let dsh_reasoning_effort = if snapshot.key.provider == ProviderId::Dsh {
        ext.get("modelSelection")
            .and_then(Value::as_object)
            .and_then(|ms| ms.get("next"))
            .and_then(Value::as_object)
            .and_then(|n| scalar_string(n.get("reasoningEffort")))
    } else {
        None
    };

    let dsh_owner_runtime_id = if snapshot.key.provider == ProviderId::Dsh {
        ext.get("dshOwner")
            .and_then(Value::as_object)
            .and_then(|o| scalar_string(o.get("runtimeId")))
    } else {
        None
    };

    let dsh_owner_generation = if snapshot.key.provider == ProviderId::Dsh {
        ext.get("dshOwner")
            .and_then(Value::as_object)
            .and_then(|o| scalar_string(o.get("generation")))
    } else {
        None
    };

    CanonicalChatChrome {
        can_resume_dsh_queue,
        dsh_internal_subagent_ids,
        agy_queued_client_ids,
        cloud_account,
        acp_steer_receipts,
        dsh_direct_owner_generation,
        agy_hub_owner,
        agy_quota_refresh,
        claude_quota_signal,
        claude_owner_signal,
        dsh_active_permission,
        dsh_reasoning_effort,
        dsh_owner_runtime_id,
        dsh_owner_generation,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{
        store::SessionStore,
        types::{RunState, SessionCanonicalMeta, SessionDelta, SessionKey},
    };
    use serde_json::json;

    fn key(provider: ProviderId, id: &str) -> SessionKey {
        SessionKey::validated("default", provider, id).unwrap()
    }

    #[test]
    fn dsh_queue_resume_and_internal_subagent_ids_project_and_track_run_phase() {
        let store = SessionStore::new();
        let k = key(ProviderId::Dsh, "dsh-chrome");
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "dshQueue": [{ "id": "q1", "placement": "queued" }],
                    "dshSubagentCatalog": [
                        { "id": "sub-int", "mode": "internal" },
                        { "id": "sub-ext", "mode": "external" }
                    ]
                }),
            },
        );
        let idle = store.snapshot(&k).unwrap();
        let chrome = idle.canonical_meta.chat_chrome.as_ref().unwrap();
        assert!(chrome.can_resume_dsh_queue);
        assert_eq!(chrome.dsh_internal_subagent_ids, vec!["sub-int".to_owned()]);

        // Running phase clears can_resume_dsh_queue without touching dshQueue.
        store.apply_delta(
            &k,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Running,
                    active_turn_id: Some("t1".to_owned()),
                    status_text: None,
                    error: None,
                },
            },
        );
        let running = store.snapshot(&k).unwrap();
        assert!(!running.canonical_meta.chat_chrome.as_ref().unwrap().can_resume_dsh_queue);
    }

    #[test]
    fn cloud_account_and_agy_queued_client_ids_require_exact_epoch_and_resist_forgery() {
        let store = SessionStore::new();
        let k = key(ProviderId::Agy, "agy-chrome");
        let epoch = store.snapshot_or_empty(&k).bridge_epoch;
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "cloudAccount": "acct-42",
                    "agyQueueObservedEpoch": epoch,
                    "agyQueuedSlots": [
                        { "id": "slot-1", "text": "hello", "clientMessageId": "cid-1" },
                        { "id": "slot-2", "text": "world", "clientMessageId": "cid-2" }
                    ]
                }),
            },
        );
        let snap = store.snapshot(&k).unwrap();
        let chrome = snap.canonical_meta.chat_chrome.as_ref().unwrap();
        assert_eq!(chrome.cloud_account.as_deref(), Some("acct-42"));
        assert_eq!(
            chrome.agy_queued_client_ids.as_deref(),
            Some(&["cid-1".to_owned(), "cid-2".to_owned()][..])
        );

        // Stale epoch produces None for agy_queued_client_ids.
        store.apply_delta(
            &k,
            SessionDelta::NativeExtPatched {
                patch: json!({ "agyQueueObservedEpoch": epoch.saturating_add(99) }),
            },
        );
        assert_eq!(
            store
                .snapshot(&k)
                .unwrap()
                .canonical_meta
                .chat_chrome
                .as_ref()
                .unwrap()
                .agy_queued_client_ids,
            None
        );

        // Caller-supplied CanonicalMetaUpdated cannot forge chat_chrome.
        let mut forged = SessionCanonicalMeta::default();
        forged.chat_chrome = Some(CanonicalChatChrome {
            can_resume_dsh_queue: true,
            dsh_internal_subagent_ids: vec!["forged".to_owned()],
            agy_queued_client_ids: Some(vec!["forged".to_owned()]),
            cloud_account: Some("forged".to_owned()),
            acp_steer_receipts: BTreeMap::new(),
            dsh_direct_owner_generation: Some("forged".to_owned()),
            agy_hub_owner: None,
            agy_quota_refresh: None,
            claude_quota_signal: None,
            claude_owner_signal: None,
            dsh_active_permission: None,
            dsh_reasoning_effort: None,
            dsh_owner_runtime_id: None,
            dsh_owner_generation: None,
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
        assert_eq!(
            canonical_meta
                .chat_chrome
                .as_ref()
                .unwrap()
                .cloud_account
                .as_deref(),
            Some("acct-42")
        );
        assert_eq!(
            canonical_meta
                .chat_chrome
                .as_ref()
                .unwrap()
                .agy_queued_client_ids,
            None
        );
    }

    #[test]
    fn acp_steer_receipts_and_dsh_direct_owner_generation_project_strictly() {
        let store = SessionStore::new();
        let acp = key(ProviderId::Acp, "acp-steer");
        store.apply_delta(
            &acp,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "executionId": "exec-1",
                    "acpSteerReceipts": {
                        "txn-ok": { "executionId": "exec-1", "stopReason": "end_turn" },
                        "txn-stale": { "executionId": "exec-old", "stopReason": "end_turn" }
                    }
                }),
            },
        );
        let acp_chrome = store.snapshot(&acp).unwrap().canonical_meta.chat_chrome.unwrap();
        assert_eq!(acp_chrome.acp_steer_receipts.get("txn-ok").map(String::as_str), Some("end_turn"));
        assert!(!acp_chrome.acp_steer_receipts.contains_key("txn-stale"));

        let dsh = key(ProviderId::Dsh, "dsh-owner");
        store.apply_delta(
            &dsh,
            SessionDelta::NativeExtPatched {
                patch: json!({ "dshOwner": { "kind": "direct", "generation": "gen-9" } }),
            },
        );
        assert_eq!(
            store.snapshot(&dsh).unwrap().canonical_meta.chat_chrome.unwrap().dsh_direct_owner_generation.as_deref(),
            Some("gen-9")
        );
    }

    #[test]
    fn agy_hub_quota_refresh_and_claude_quota_signal_project_numeric_and_object_fields() {
        let store = SessionStore::new();
        let agy = key(ProviderId::Agy, "agy-hub-quota");
        store.apply_delta(
            &agy,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "agyHub": { "runtimeId": "rt-1", "generation": 42 },
                    "agyQuotaRefresh": { "runtimeId": "rt-1", "generation": 42, "turnId": "t-7", "updatedAtMs": 123456 }
                }),
            },
        );
        let chrome = store.snapshot(&agy).unwrap().canonical_meta.chat_chrome.unwrap();
        assert_eq!(chrome.agy_hub_owner.as_ref().and_then(|h| h.runtime_id.as_deref()), Some("rt-1"));
        assert_eq!(chrome.agy_hub_owner.as_ref().and_then(|h| h.generation.as_deref()), Some("42"));
        assert_eq!(chrome.agy_quota_refresh.as_ref().and_then(|r| r.turn_id.as_deref()), Some("t-7"));
        assert_eq!(chrome.agy_quota_refresh.as_ref().and_then(|r| r.updated_at_ms), Some(123456));

        let claude = key(ProviderId::Claude, "claude-quota");
        store.apply_delta(
            &claude,
            SessionDelta::NativeExtPatched {
                patch: json!({ "claudeOwner": { "runtimeId": "c1" }, "rateLimit": { "remaining": 50 } }),
            },
        );
        let sig1 = store.snapshot(&claude).unwrap().canonical_meta.chat_chrome.unwrap().claude_quota_signal;
        assert!(sig1.is_some());
        store.apply_delta(
            &claude,
            SessionDelta::NativeExtPatched {
                patch: json!({ "rateLimit": { "remaining": 40 } }),
            },
        );
        let sig2 = store.snapshot(&claude).unwrap().canonical_meta.chat_chrome.unwrap().claude_quota_signal;
        assert_ne!(sig1, sig2);
    }

    #[test]
    fn facade_dsh_and_claude_owner_fields_project_cleanly() {
        let store = SessionStore::new();
        let dsh = key(ProviderId::Dsh, "dsh-facade");
        store.apply_delta(
            &dsh,
            SessionDelta::NativeExtPatched {
                patch: json!({
                    "permissions": { "currentValue": "auto" },
                    "modelSelection": { "next": { "reasoningEffort": "high" } },
                    "dshOwner": { "runtimeId": "rt-dsh", "generation": 12 }
                }),
            },
        );
        let dsh_chrome = store.snapshot(&dsh).unwrap().canonical_meta.chat_chrome.unwrap();
        assert_eq!(dsh_chrome.dsh_active_permission.as_deref(), Some("auto"));
        assert_eq!(dsh_chrome.dsh_reasoning_effort.as_deref(), Some("high"));
        assert_eq!(dsh_chrome.dsh_owner_runtime_id.as_deref(), Some("rt-dsh"));
        assert_eq!(dsh_chrome.dsh_owner_generation.as_deref(), Some("12"));

        let claude = key(ProviderId::Claude, "claude-facade");
        store.apply_delta(
            &claude,
            SessionDelta::NativeExtPatched {
                patch: json!({ "claudeOwner": { "runtimeId": "rt-c", "generation": 3 } }),
            },
        );
        let claude_chrome = store.snapshot(&claude).unwrap().canonical_meta.chat_chrome.unwrap();
        assert!(claude_chrome.claude_owner_signal.as_deref().is_some_and(|s| s.contains("rt-c")));
    }
}
