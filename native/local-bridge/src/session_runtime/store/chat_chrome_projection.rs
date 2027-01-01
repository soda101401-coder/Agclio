//! Pure UI projection for chat chrome, AGY queue client IDs, DSH internal
//! subagent directory IDs, and cloud account binding.
//! Native provider records remain authoritative.
use crate::session_runtime::types::{
    CanonicalChatChrome, ProviderId, RunPhase, SessionQueueEntry, SessionSnapshot,
};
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

    CanonicalChatChrome {
        can_resume_dsh_queue,
        dsh_internal_subagent_ids,
        agy_queued_client_ids,
        cloud_account,
        acp_steer_receipts,
        dsh_direct_owner_generation,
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
}
