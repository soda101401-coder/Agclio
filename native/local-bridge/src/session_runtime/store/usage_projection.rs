//! Authority receipt for the existing cumulative usage enrichment. No new
//! usage state or historical scan belongs here.
use crate::session_runtime::types::{CanonicalUsageProjection, SessionMessage, SessionSnapshot};
use serde_json::Value;

const VERSION: u32 = 1;

fn complete_history(snapshot: &SessionSnapshot) -> bool {
    snapshot.history_window.is_none()
        && snapshot.native_ext.get("historyProjectionUnconfirmed").and_then(Value::as_bool) != Some(true)
}

pub(super) fn mark(snapshot: &mut SessionSnapshot, prices_complete: bool) {
    snapshot.canonical_meta.usage_projection = (snapshot.bridge_epoch != 0
        && snapshot.revision != 0 && complete_history(snapshot)).then(|| CanonicalUsageProjection {
        version: VERSION,
        key: snapshot.key.clone(),
        bridge_epoch: snapshot.bridge_epoch,
        revision: snapshot.revision,
        observed_at_ms: snapshot.updated_at_ms,
        prices_complete,
        runtime_id: snapshot.canonical_meta.runtime_id.clone(),
    });
}

/// Preserve only an existing store-issued receipt, never a canonical update
/// offered by a caller. Native scope/history changes retire the previous receipt.
pub(super) fn retain(
    snapshot: &SessionSnapshot,
    runtime_id: Option<&str>,
) -> Option<CanonicalUsageProjection> {
    snapshot.canonical_meta.usage_projection.as_ref().filter(|receipt|
        complete_history(snapshot) && receipt.version == VERSION
        && receipt.key == snapshot.key && receipt.bridge_epoch == snapshot.bridge_epoch
        && receipt.revision <= snapshot.revision && receipt.runtime_id.as_deref() == runtime_id
    ).cloned()
}

fn inputs(message: &SessionMessage) -> (Option<&Value>, Option<&Value>, Option<&Value>) {
    if !message.role.eq_ignore_ascii_case("assistant") { return (None, None, None); }
    let usage = message.meta.get("turnUsage").filter(|value| value.is_object());
    let duration = message.meta.get("responseDurationMs").filter(|value| value.as_u64().is_some());
    let model = usage.and_then(|_| message.meta.get("model"));
    (usage, duration, model)
}

/// Compare the exact first-matched row already being prepared for upsert,
/// after native receipt retention. Ordinary text/think appends and tool-output
/// updates do not change the cumulative usage inputs.
pub(super) fn message_inputs_changed(previous: Option<&SessionMessage>, next: &SessionMessage) -> bool {
    previous.map(inputs).unwrap_or_default() != inputs(next)
}

pub(super) fn native_ext_inputs_changed(snapshot: &SessionSnapshot, patch: &Value) -> bool {
    let Some(fields) = patch.as_object() else { return true; };
    ["cost", "historyProjectionUnconfirmed", "runtimeId", "executionId",
     "codexOwner", "claudeOwner", "dshOwner", "agyHub", "cloudAccount",
     "openCodeRuntimeId", "openCodeTerminal"].into_iter().any(|key|
        fields.get(key).is_some_and(|value| snapshot.native_ext.get(key) != Some(value)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{
        history_window::HistoryWindow,
        store::SessionStore,
        types::{ProviderId, SessionCanonicalMeta, SessionDelta, SessionKey, UsageSummary},
    };
    use serde_json::json;

    fn key() -> SessionKey { SessionKey::validated("default", ProviderId::Acp, "usage-authority").unwrap() }
    fn message(text: &str, meta: Value) -> SessionMessage {
        SessionMessage {
            id: "message".into(), role: "assistant".into(), text: text.into(),
            thought: None, tool_calls: Vec::new(), blocks: Vec::new(), content_rev: 1,
            turn_id: Some("turn".into()), streaming: false, meta, updated_at_ms: 10,
        }
    }

    #[test]
    fn receipt_tracks_native_usage_revision_and_invalidates_only_metered_inputs() {
        let store = SessionStore::new(); let key = key();
        store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"runtimeId":"rt-1"}) });
        let first = store.apply_delta(&key, SessionDelta::UsageUpdated { usage: UsageSummary {
            input_tokens: 10, total_tokens: 10, ..Default::default()
        } });
        let receipt = first.canonical_meta.as_ref().unwrap().usage_projection.clone().unwrap();
        assert_eq!(receipt.key, key);
        assert_eq!(receipt.bridge_epoch, first.bridge_epoch);
        assert_eq!(receipt.revision, first.revision);
        assert_eq!(receipt.runtime_id.as_deref(), Some("rt-1"));
        assert!(receipt.prices_complete);

        let ordinary = store.apply_delta(&key, SessionDelta::MessageAppend {
            message_id: "message".into(), role: "assistant".into(),
            turn_id: Some("turn".into()), delta: "live".into(),
        });
        assert!(ordinary.canonical_meta.is_none());
        assert_eq!(store.snapshot(&key).unwrap().canonical_meta.usage_projection, Some(receipt.clone()));
        let finished = store.apply_delta(&key, SessionDelta::MessageFinish {
            message_id: "message".into(), final_text: None,
        });
        assert!(finished.canonical_meta.is_none());
        assert_eq!(store.snapshot(&key).unwrap().canonical_meta.usage_projection, Some(receipt));

        let metered = json!({"turnUsage":{"model":"actual","inputTokens":20,"outputTokens":5,
            "totalTokens":25,"durationMs":80,"requestCount":1}});
        let changed = store.apply_delta(&key, SessionDelta::MessageUpsert {
            message: message("finished", metered.clone()),
        });
        assert!(changed.canonical_meta.as_ref().unwrap().usage_projection.is_none());
        assert!(store.snapshot(&key).unwrap().canonical_meta.usage_projection.is_none());
        let normalized = store.apply_delta(&key, SessionDelta::UsageUpdated { usage: UsageSummary::default() });
        let normalized_receipt = normalized.canonical_meta.as_ref().unwrap().usage_projection.clone().unwrap();
        assert!(!normalized_receipt.prices_complete);
        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.usage.total_tokens, 25);
        assert_eq!(snap.usage.output_tokens, 5);
        assert_eq!(snap.usage.total_duration_ms, 80);
        assert_eq!(snap.usage.model_records[0].model_id, "actual");
        let display_only = store.apply_delta(&key, SessionDelta::MessageUpsert {
            message: message("updated wording", metered),
        });
        assert!(display_only.canonical_meta.is_none());
        assert_eq!(store.snapshot(&key).unwrap().canonical_meta.usage_projection, Some(normalized_receipt));

        let moved = store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"runtimeId":"rt-2"}) });
        assert!(moved.canonical_meta.as_ref().unwrap().usage_projection.is_none());
        let fresh = store.apply_delta(&key, SessionDelta::UsageUpdated { usage: UsageSummary {
            total_tokens: 25, ..Default::default()
        } });
        let fresh_receipt = fresh.canonical_meta.as_ref().unwrap().usage_projection.clone().unwrap();
        assert_eq!(fresh_receipt.runtime_id.as_deref(), Some("rt-2"));
        let cost = store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"cost":{"amount":0.2,"currency":"USD"}}) });
        assert!(cost.canonical_meta.as_ref().unwrap().usage_projection.is_none());
        let event = store.apply_delta(&key, SessionDelta::CanonicalMetaUpdated { canonical_meta: SessionCanonicalMeta {
            runtime_id: Some("rt-2".into()), usage_projection: Some(fresh_receipt), ..Default::default()
        }});
        let SessionDelta::CanonicalMetaUpdated { canonical_meta } = &event.delta else { panic!("wrong delta"); };
        assert!(canonical_meta.usage_projection.is_none(), "caller cannot resurrect a retired receipt");
    }

    #[test]
    fn restore_reissues_receipt_for_new_epoch_and_partial_history_cannot_mint() {
        let home = tempfile::tempdir().unwrap(); let key = key();
        let old = SessionStore::with_home_dir(home.path().to_owned());
        old.apply_delta(&key, SessionDelta::UsageUpdated { usage: UsageSummary {
            input_tokens: 10, total_tokens: 10, ..Default::default()
        } });
        let old_receipt = old.snapshot(&key).unwrap().canonical_meta.usage_projection.unwrap();
        drop(old);
        let restored = SessionStore::with_home_dir(home.path().to_owned());
        let snap = restored.snapshot(&key).unwrap();
        let receipt = snap.canonical_meta.usage_projection.as_ref().unwrap();
        assert_eq!(receipt.bridge_epoch, snap.bridge_epoch);
        assert_ne!(receipt.bridge_epoch, old_receipt.bridge_epoch);
        let uncertain = restored.apply_delta(&key, SessionDelta::NativeExtPatched {
            patch: json!({"historyProjectionUnconfirmed":true})
        });
        assert!(uncertain.canonical_meta.as_ref().unwrap().usage_projection.is_none());
        restored.apply_delta(&key, SessionDelta::UsageUpdated { usage: UsageSummary {
            total_tokens: 10, ..Default::default()
        } });
        assert!(restored.snapshot(&key).unwrap().canonical_meta.usage_projection.is_none());

        let mut partial = SessionSnapshot::empty(key.clone());
        partial.history_window = Some(HistoryWindow { before_count: 1, first_message_id: "tail".into() });
        partial.usage.total_tokens = 10;
        let replaced = restored.replace_snapshot(partial);
        assert!(replaced.canonical_meta.usage_projection.is_none());
    }
}
