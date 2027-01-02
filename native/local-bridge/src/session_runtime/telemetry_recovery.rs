//! Keep previously observed telemetry when a native history read omits it.
//! The durable SessionSnapshot is the only receipt store; native updates win.
use super::types::{ProviderId, RunPhase, SessionMessage, SessionSnapshot};
use serde_json::{Map, Value};
use std::collections::HashMap;

pub(super) fn has_reply_telemetry(row: &SessionMessage) -> bool {
    row.role == "assistant"
        && !row.streaming
        && (row.meta["turnUsage"].is_object()
            || row.meta["responseDurationMs"]
                .as_u64()
                .is_some_and(|ms| ms > 0))
}

fn same_reply(a: &SessionMessage, b: &SessionMessage) -> bool {
    a.role == "assistant"
        && b.role == "assistant"
        && !a.streaming
        && !b.streaming
        && a.id == b.id
        && a.turn_id == b.turn_id
        && a.text == b.text
}

// AGY sends the client identity in both userInput.clientMessageId and
// client_msg: tags. History can retain either representation; conflicting
// identities must never authorize recovery on its reusable step IDs.
fn agy_client_id(row: &SessionMessage) -> Result<Option<&str>, ()> {
    let mut id = row.meta["clientMessageId"]
        .as_str()
        .filter(|id| !id.is_empty());
    for tag in row.meta["tags"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
    {
        if let Some(candidate) = tag.strip_prefix("client_msg:").filter(|id| !id.is_empty()) {
            if id.is_some_and(|prior| prior != candidate) {
                return Err(());
            }
            id = Some(candidate);
        }
    }
    Ok(id)
}

fn same_user(provider: ProviderId, a: Option<&SessionMessage>, b: Option<&SessionMessage>) -> bool {
    match (a, b) {
        (None, None) => true,
        (Some(a), Some(b)) => {
            a.id == b.id
                && a.turn_id == b.turn_id
                && a.text == b.text
                && if provider == ProviderId::Agy {
                    agy_client_id(a)
                        .ok()
                        .zip(agy_client_id(b).ok())
                        .is_some_and(|(old, new)| old == new)
                } else {
                    a.meta["clientMessageId"] == b.meta["clientMessageId"]
                }
        }
        _ => false,
    }
}

fn copy_omitted(meta: &mut Map<String, Value>, key: &str, old: &Value) {
    if !meta.contains_key(key) && !old.is_null() {
        meta.insert(key.to_owned(), old.clone());
    }
}

pub(super) fn retain_reply_receipt(previous: &SessionMessage, incoming: &mut SessionMessage) {
    if !has_reply_telemetry(previous) || !same_reply(previous, incoming) {
        return;
    }
    if !incoming.meta.is_object() {
        incoming.meta = Value::Object(Map::new());
    }
    let meta = incoming.meta.as_object_mut().unwrap();
    copy_omitted(
        meta,
        "responseDurationMs",
        &previous.meta["responseDurationMs"],
    );
    // Token counters/costs form a native accounting receipt, not a set of
    // independently fillable fields. A current native receipt wins wholesale.
    if let Some(new_usage) = meta.get_mut("turnUsage").and_then(Value::as_object_mut) {
        // Quota and timing annotations may arrive separately from accounting.
        // They are not a fresh token/price partition. Keep the prior complete
        // receipt as one unit only when every incoming field is an explicitly
        // known annotation; any accounting or unknown field takes the normal
        // native-receipt-wins path below.
        if new_usage.keys().all(|field| matches!(field.as_str(),
            "quotaDeltaLabel" | "durationMs" | "updatedAtMs" |
            "firstTokenLatencyMs" | "firstTokenLatencySource" |
            "tokensPerSecond" | "tokensPerSecondSource"))
        {
            if let Some(old_usage) = previous.meta["turnUsage"].as_object() {
                let annotations = std::mem::take(new_usage);
                *new_usage = old_usage.clone();
                // A timing value and its provenance are inseparable. Do not
                // pair a new unproved value with a previous receipt's source.
                for (value, source) in [
                    ("firstTokenLatencyMs", "firstTokenLatencySource"),
                    ("tokensPerSecond", "tokensPerSecondSource"),
                ] {
                    if annotations.contains_key(value) || annotations.contains_key(source) {
                        new_usage.remove(value);
                        new_usage.remove(source);
                    }
                }
                for (field, value) in annotations {
                    if field != "updatedAtMs" || !new_usage.contains_key(&field) {
                        new_usage.insert(field, value);
                    }
                }
                return;
            }
        }
        for field in ["quotaDeltaLabel", "durationMs"] {
            copy_omitted(new_usage, field, &previous.meta["turnUsage"][field]);
        }
        let old=&previous.meta["turnUsage"];
        if !new_usage.contains_key("firstTokenLatencyMs")&&!new_usage.contains_key("firstTokenLatencySource")
            && old["firstTokenLatencySource"]==super::first_visible_timing::SOURCE
            && old["firstTokenLatencyMs"].as_u64().is_some(){
            copy_omitted(new_usage,"firstTokenLatencyMs",&old["firstTokenLatencyMs"]);
            copy_omitted(new_usage,"firstTokenLatencySource",&old["firstTokenLatencySource"]);
        }
    } else {
        copy_omitted(meta, "turnUsage", &previous.meta["turnUsage"]);
    }
}

fn idle(s: &SessionSnapshot) -> bool {
    matches!(s.run_state.phase, RunPhase::Idle | RunPhase::Error)
        && s.run_state.active_turn_id.is_none()
}

// Compare provider-native visible history, not content revisions/updatedAt.
// AGY may group fragments into one display row; preserve ordered reply text
// and real tool identity. Other providers retain individual reply identities.
#[derive(Default, PartialEq, Eq)]
struct HistoryTurn {
    user_id: String,
    user_turn: Option<String>,
    user_text: String,
    client_id: Option<String>,
    reply_text: String,
    replies: Vec<(String, Option<String>)>,
    tools: Vec<String>,
}

fn history_signature(s: &SessionSnapshot) -> Option<Vec<HistoryTurn>> {
    let mut signature = Vec::new();
    let mut pending = HistoryTurn::default();
    for row in &s.messages {
        if row.role == "user" {
            pending.tools.sort();
            signature.push(pending);
            pending = HistoryTurn {
                user_id: row.id.clone(),
                user_turn: row.turn_id.clone(),
                user_text: row.text.clone(),
                client_id: if s.key.provider == ProviderId::Agy {
                    agy_client_id(row).ok()?.map(str::to_owned)
                } else {
                    row.meta["clientMessageId"].as_str().map(str::to_owned)
                },
                ..Default::default()
            };
        } else if row.role == "assistant" && !row.text.is_empty() {
            if s.key.provider == super::types::ProviderId::Agy {
                // Its history folds earlier planner fragments, but the last
                // actual native reply in the turn must be identical.
                pending.replies.clear();
            }
            pending.replies.push((row.id.clone(), row.turn_id.clone()));
            if !pending.reply_text.is_empty() {
                pending.reply_text.push('\n');
            }
            pending.reply_text.push_str(&row.text);
        }
        pending
            .tools
            .extend(row.tool_calls.iter().map(|tool| tool.id.clone()));
    }
    pending.tools.sort();
    signature.push(pending);
    Some(signature)
}

pub(super) fn retain_history_receipts(previous: &SessionSnapshot, incoming: &mut SessionSnapshot) {
    if previous.key != incoming.key
        || previous
            .canonical_meta
            .runtime_id
            .as_ref()
            .zip(incoming.canonical_meta.runtime_id.as_ref())
            .is_some_and(|(old, new)| old != new)
    {
        return;
    }
    // Cloud AGY account identity is durable; an explicit changed owner
    // cannot inherit an earlier account's quota observation.
    if !previous.native_ext["cloudAccount"].is_null()
        && !incoming.native_ext["cloudAccount"].is_null()
        && previous.native_ext["cloudAccount"] != incoming.native_ext["cloudAccount"]
    {
        return;
    }
    let same_history = previous.usage != super::types::UsageSummary::default()
        && idle(previous)
        && idle(incoming)
        && !incoming.messages.is_empty()
        && history_signature(previous)
            .zip(history_signature(incoming))
            .is_some_and(|(old, new)| old == new);
    // A partial native AGY replay cannot authoritatively replace an older
    // aggregate. Retain it only for an exact owner and an unchanged complete
    // transcript prefix; not a changed turn, fork, rewind or account.
    let partial_native_append = incoming.key.provider==ProviderId::Agy
        && incoming.native_ext["agyNativeUsageHistoryCoverage"]=="partial"
        && previous.usage.total_tokens>0 && idle(previous) && idle(incoming)
        && previous.native_ext["agyHub"].is_object()
        && previous.native_ext["agyHub"]==incoming.native_ext["agyHub"]
        && previous.native_ext["cloudAccount"]==incoming.native_ext["cloudAccount"]
        && previous.canonical_meta.runtime_id==incoming.canonical_meta.runtime_id
        && !previous.messages.is_empty()
        && history_signature(previous).zip(history_signature(incoming))
            .is_some_and(|(old,new)|new.starts_with(&old));
    let mut old = HashMap::new();
    let mut user = None;
    for row in &previous.messages {
        if row.role == "user" {
            user = Some(row);
        } else if has_reply_telemetry(row) {
            old.insert(row.id.as_str(), (row, user));
        }
    }
    let mut user = None;
    for row in &mut incoming.messages {
        if row.role == "user" {
            user = Some(&*row);
        } else if let Some((before, ancestor)) = old.get(row.id.as_str()) {
            if same_user(incoming.key.provider, *ancestor, user) {
                retain_reply_receipt(before, row);
            }
        }
    }
    if same_history || partial_native_append {
        // A completely omitted aggregate can be recovered for the identical
        // finalized transcript. A real native aggregate, including partial
        // partitions, is never overwritten by stale counters or pricing.
        let mut aggregate = incoming.usage.clone();
        aggregate.quota_delta_label = None;
        if aggregate == super::types::UsageSummary::default() {
            let quota = incoming.usage.quota_delta_label.take();
            incoming.usage = previous.usage.clone();
            if quota.is_some() {
                incoming.usage.quota_delta_label = quota;
            }
        } else if incoming.usage.quota_delta_label.is_none() {
            incoming.usage.quota_delta_label = previous.usage.quota_delta_label.clone();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{
        store::SessionStore,
        types::{ProviderId, SessionDelta, SessionKey, UsageSummary},
    };
    use serde_json::json;

    fn history(provider: ProviderId) -> SessionSnapshot {
        let key = SessionKey::validated("scope", provider, "session").unwrap();
        let mut s = SessionSnapshot::empty(key);
        s.messages = serde_json::from_value(json!([
            {"id":"u1","role":"user","turnId":"t1","text":"question","meta":{"clientMessageId":"first"},"updatedAtMs":1},
            {"id":"a1","role":"assistant","turnId":"t1","text":"answer","meta":{},"updatedAtMs":2}
        ])).unwrap();
        s
    }

    fn observed(mut history: SessionSnapshot) -> SessionSnapshot {
        history.messages[1].meta["turnUsage"] = json!({"inputTokens":12,"outputTokens":4,"totalTokens":16,"quotaDeltaLabel":"5h -1%","model":"real"});
        history.messages[1].meta["responseDurationMs"] = json!(321);
        history.usage = UsageSummary {
            input_tokens: 12,
            output_tokens: 4,
            total_tokens: 16,
            quota_delta_label: Some("5h -1%".into()),
            ..Default::default()
        };
        history
    }

    #[test]
    fn annotation_only_native_reply_does_not_erase_confirmed_accounting() {
        for provider in [ProviderId::Agy, ProviderId::Codex, ProviderId::Claude,
            ProviderId::Opencode, ProviderId::Dsh, ProviderId::Acp] {
            let mut old = observed(history(provider)).messages.remove(1);
            old.meta["turnUsage"]["costUsd"] = json!(0.012);
            old.meta["turnUsage"]["costCurrency"] = json!("USD");
            old.meta["turnUsage"]["updatedAtMs"] = json!(30);
            old.meta["turnUsage"]["firstTokenLatencyMs"] = json!(45);
            old.meta["turnUsage"]["firstTokenLatencySource"] = json!(super::super::first_visible_timing::SOURCE);
            let mut annotation = old.clone();
            annotation.meta["turnUsage"] = json!({"quotaDeltaLabel":"7d -0.2%","durationMs":400,
                "firstTokenLatencyMs":60,"updatedAtMs":50});
            retain_reply_receipt(&old, &mut annotation);
            let usage = &annotation.meta["turnUsage"];
            assert_eq!(usage["totalTokens"], 16);
            assert_eq!(usage["inputTokens"], 12);
            assert_eq!(usage["outputTokens"], 4);
            assert_eq!(usage["costUsd"], 0.012);
            assert_eq!(usage["model"], "real");
            assert_eq!(usage["quotaDeltaLabel"], "7d -0.2%");
            assert_eq!(usage["durationMs"], 400);
            assert_eq!(usage["updatedAtMs"], 30);
            assert!(usage.get("firstTokenLatencySource").is_none());

            // Explicit zero and partial native counters are never treated as
            // omitted annotations; no stale partition or estimated price.
            for accounting in [json!({"totalTokens":0}), json!({"outputTokens":2}), json!({"unknownNativeField":1})] {
                let mut current = old.clone();
                current.meta["turnUsage"] = accounting;
                retain_reply_receipt(&old, &mut current);
                assert!(current.meta["turnUsage"].get("inputTokens").is_none());
                assert!(current.meta["turnUsage"].get("costUsd").is_none());
            }
            let mut deleted = old.clone();
            deleted.meta["turnUsage"] = Value::Null;
            retain_reply_receipt(&old, &mut deleted);
            assert!(deleted.meta["turnUsage"].is_null());
            let mut changed = annotation.clone();
            changed.text = "edited".into();
            changed.meta["turnUsage"] = json!({"quotaDeltaLabel":"7d -0.2%"});
            retain_reply_receipt(&old, &mut changed);
            assert!(changed.meta["turnUsage"].get("totalTokens").is_none());
        }
    }

    #[test]
    fn every_provider_replacement_recovers_existing_receipts_from_durable_session() {
        for provider in [
            ProviderId::Agy,
            ProviderId::Codex,
            ProviderId::Claude,
            ProviderId::Opencode,
            ProviderId::Dsh,
            ProviderId::Acp,
        ] {
            let home = tempfile::tempdir().unwrap();
            let native = history(provider);
            let store = SessionStore::with_home_dir(home.path().to_owned());
            store.replace_snapshot(observed(native.clone()));
            drop(store);
            let store = SessionStore::with_home_dir(home.path().to_owned());
            let revision = store.snapshot(&native.key).unwrap().revision;
            let resumed = store
                .replace_snapshot_at_revision(native.clone(), Some(revision))
                .unwrap();
            assert_eq!(resumed.messages[1].meta["turnUsage"]["totalTokens"], 16);
            assert_eq!(
                resumed.messages[1].meta["turnUsage"]["quotaDeltaLabel"],
                "5h -1%"
            );
            assert_eq!(resumed.messages[1].meta["responseDurationMs"], 321);
            assert_eq!(resumed.usage.total_tokens, 16);
            assert_eq!(resumed.usage.quota_delta_label.as_deref(), Some("5h -1%"));
            drop(store);
            let reopened = SessionStore::with_home_dir(home.path().to_owned())
                .snapshot(&native.key)
                .unwrap();
            assert_eq!(reopened.messages[1].meta["turnUsage"]["model"], "real");
            assert_eq!(reopened.usage.total_tokens, 16);
        }
    }

    #[test]
    fn native_receipts_win_and_changed_turn_or_owner_do_not_reuse_old_data() {
        let old = observed(history(ProviderId::Codex));
        let mut native = history(ProviderId::Codex);
        native.messages[1].meta["turnUsage"] =
            json!({"inputTokens":8,"outputTokens":1,"totalTokens":9});
        native.usage = UsageSummary {
            total_tokens: 9,
            ..Default::default()
        };
        retain_history_receipts(&old, &mut native);
        assert_eq!(native.messages[1].meta["turnUsage"]["totalTokens"], 9);
        assert_eq!(
            native.messages[1].meta["turnUsage"]["quotaDeltaLabel"],
            "5h -1%"
        );
        assert_eq!(native.usage.total_tokens, 9);

        let mut edited = history(ProviderId::Codex);
        edited.messages[0].meta["clientMessageId"] = json!("retry");
        retain_history_receipts(&old, &mut edited);
        assert!(edited.messages[1].meta["turnUsage"].is_null());
        assert!(edited.usage.quota_delta_label.is_none());

        let mut fork = history(ProviderId::Codex);
        fork.key.conversation_id = "fork".into();
        retain_history_receipts(&old, &mut fork);
        assert!(fork.messages[1].meta["turnUsage"].is_null());

        let mut rewound = history(ProviderId::Codex);
        rewound.messages.pop();
        retain_history_receipts(&old, &mut rewound);
        assert!(rewound.usage.quota_delta_label.is_none());
    }

    #[test]
    fn agy_history_accepts_either_client_identity_representation_but_rejects_conflicts() {
        let old = observed(history(ProviderId::Agy));
        let mut tag_only = history(ProviderId::Agy);
        tag_only.messages[0].meta =
            json!({"clientMessageId":null,"tags":["other","client_msg:first"]});
        retain_history_receipts(&old, &mut tag_only);
        assert_eq!(tag_only.messages[1].meta["turnUsage"]["totalTokens"], 16);
        assert_eq!(tag_only.usage.total_tokens, 16);

        // Current counters remain authoritative, independently of which
        // client-id representation survived the native history read.
        let mut native = tag_only.clone();
        native.messages[1].meta = json!({"turnUsage":{"totalTokens":9}});
        native.usage = UsageSummary {
            total_tokens: 9,
            ..Default::default()
        };
        retain_history_receipts(&old, &mut native);
        assert_eq!(native.messages[1].meta["turnUsage"]["totalTokens"], 9);
        assert_eq!(native.usage.total_tokens, 9);

        for meta in [
            json!({"clientMessageId":"first","tags":["client_msg:retry"]}),
            json!({"tags":["client_msg:first","client_msg:retry"]}),
            json!({"tags":["client_msg:retry"]}),
            json!({}),
        ] {
            let mut conflict = history(ProviderId::Agy);
            conflict.messages[0].meta = meta;
            retain_history_receipts(&old, &mut conflict);
            assert!(conflict.messages[1].meta["turnUsage"].is_null());
            assert_eq!(conflict.usage, UsageSummary::default());
        }
        let mut conflict = old.clone();
        conflict.messages[0].meta["tags"] = json!(["client_msg:retry"]);
        let mut both_conflict = history(ProviderId::Agy);
        both_conflict.messages[0].meta = conflict.messages[0].meta.clone();
        retain_history_receipts(&conflict, &mut both_conflict);
        assert!(both_conflict.messages[1].meta["turnUsage"].is_null());
        assert_eq!(both_conflict.usage, UsageSummary::default());

        // A non-AGY history must not adopt AGY's tag convention.
        let codex = observed(history(ProviderId::Codex));
        let mut missing = history(ProviderId::Codex);
        missing.messages[0].meta = json!({"tags":["client_msg:first"]});
        retain_history_receipts(&codex, &mut missing);
        assert!(missing.messages[1].meta["turnUsage"].is_null());
        assert_eq!(missing.usage, UsageSummary::default());
    }

    #[test]
    fn live_upsert_and_wire_replacement_keep_omitted_final_receipt() {
        let store = SessionStore::new();
        let native = history(ProviderId::Agy);
        store.replace_snapshot(observed(native.clone()));
        let event = store.apply_delta(
            &native.key,
            SessionDelta::MessageUpsert {
                message: native.messages[1].clone(),
            },
        );
        let SessionDelta::MessageUpsert { message } = &event.delta else {
            panic!("wrong event")
        };
        assert_eq!(message.meta["turnUsage"]["totalTokens"], 16);
        store.apply_delta(
            &native.key,
            SessionDelta::SnapshotReplaced {
                snapshot: Box::new(native.clone()),
            },
        );
        let snap = store.snapshot(&native.key).unwrap();
        assert_eq!(
            snap.messages[1].meta["turnUsage"]["quotaDeltaLabel"],
            "5h -1%"
        );
    }
}
