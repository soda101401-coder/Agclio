//! Local interactive memory recall shares the native admission transaction.
use super::{SessionRuntime, types::{RunPhase, SessionKey}};
use serde::Deserialize;
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{collections::VecDeque, sync::{Arc, Mutex}, time::Duration};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Intent {
    profile: Option<String>,
    namespace: String,
    project: String,
    query: String,
    limit: u64,
    append: bool,
    policy_revision: String,
}

// Store only an accepted digest. No second copy of memory, no global send lock.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Receipt {
    key: SessionKey,
    namespace: String,
    runtime: Option<String>,
    policy_revision: String,
    digest: [u8; 32],
}

#[derive(Clone, Default)]
pub(super) struct RecallTracker(Arc<Mutex<VecDeque<Receipt>>>);

impl Receipt {
    fn same_owner(&self, other: &Self) -> bool {
        self.key == other.key && self.namespace == other.namespace && self.runtime == other.runtime
    }
}

impl RecallTracker {
    fn has(&self, receipt: &Receipt) -> bool {
        self.0.lock().unwrap_or_else(|e| e.into_inner()).iter().any(|r| r == receipt)
    }

    pub(super) fn accept(&self, receipt: Receipt) {
        let mut rows = self.0.lock().unwrap_or_else(|e| e.into_inner());
        rows.retain(|r| !r.same_owner(&receipt));
        rows.push_back(receipt);
        while rows.len() > 400 { rows.pop_front(); }
    }

    pub(super) fn forget(&self, key: &SessionKey) {
        self.0.lock().unwrap_or_else(|e| e.into_inner()).retain(|r| &r.key != key);
    }
}

pub(super) fn append_hidden(prompt: String, memory: &str, append: bool) -> String {
    let body = memory.replace("</antigem-expansion>", "</antigem-expansion\u{2060}>");
    let hidden = format!("<antigem-expansion command=\"\">\n{body}\n</antigem-expansion>");
    if append { format!("{prompt}\n\n{hidden}") } else { format!("{hidden}\n\n{prompt}") }
}

fn admissible(intent: &Intent, key: &SessionKey) -> bool {
    // A stale preference snapshot must not send another profile's memory. Bad
    // optional recall metadata skips recall; it never blocks the actual turn.
    intent.profile.as_ref().is_none_or(|p| p == &key.profile) &&
        !intent.query.trim().is_empty() && intent.query.chars().count() <= 4000 &&
        !intent.policy_revision.is_empty() && intent.policy_revision.len() <= 128
}

pub(super) async fn prepare(
    runtime: &SessionRuntime, key: &SessionKey, value: &Value, prompt: String,
) -> (String, Option<Receipt>) {
    let Ok(intent) = serde_json::from_value::<Intent>(value.clone()) else { return (prompt, None); };
    if !admissible(&intent, key) { return (prompt, None); }
    let (busy, owner) = runtime.store.inspect_snapshot(key, |s| (
        matches!(s.run_state.phase, RunPhase::Starting | RunPhase::Running |
            RunPhase::WaitingApproval | RunPhase::Cancelling),
        s.canonical_meta.runtime_id.clone(),
    )).unwrap_or_default();
    if busy { return (prompt, None); }
    let Some(home) = runtime.store.sync().map(|s| s.home_dir().clone()) else { return (prompt, None); };
    let profile = key.profile.clone();
    let namespace = crate::services::mcp_memory::sanitize_memory_namespace(Some(&intent.namespace))
        .unwrap_or_else(|| "default".into());
    let lookup_namespace = namespace.clone();
    let append = intent.append;
    let revision = intent.policy_revision;
    // The previous optional HTTP recall was limited to 500 ms. Keep that
    // budget on the blocking filesystem read, without another network hop.
    let job = tokio::task::spawn_blocking(move ||
        crate::services::mcp_memory::recall_scoped_memory_text(
            &home, &profile, &lookup_namespace, &intent.project, &intent.query, intent.limit,
        ));
    let Ok(Ok(Some(text))) = tokio::time::timeout(Duration::from_millis(500), job).await
        else { return (prompt, None); };
    let receipt = Receipt {
        key: key.clone(), namespace, runtime: owner, policy_revision: revision,
        digest: Sha256::digest(text.as_bytes()).into(),
    };
    if runtime.memory_recall.has(&receipt) { return (prompt, None); }
    (append_hidden(prompt, &text, append), Some(receipt))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;

    fn receipt(profile: &str, id: &str, namespace: &str, text: &str) -> Receipt {
        Receipt {
            key: SessionKey { profile: profile.into(), provider: ProviderId::Codex, conversation_id: id.into() },
            namespace: namespace.into(), runtime: Some("linux".into()), policy_revision: "1".into(),
            digest: Sha256::digest(text.as_bytes()).into(),
        }
    }

    #[test]
    fn accepted_receipts_only_suppress_identical_owner_and_content() {
        let tracker = RecallTracker::default();
        let r = receipt("default", "thread", "default", "note");
        assert!(!tracker.has(&r));
        tracker.accept(r.clone());
        assert!(tracker.has(&r));
        for different in [
            receipt("other", "thread", "default", "note"),
            receipt("default", "other", "default", "note"),
            receipt("default", "thread", "dot", "note"),
            receipt("default", "thread", "default", "changed"),
            Receipt { runtime: Some("other-linux".into()), ..r.clone() },
            Receipt { policy_revision: "2".into(), ..r.clone() },
        ] { assert!(!tracker.has(&different)); }
        tracker.forget(&r.key);
        assert!(!tracker.has(&r));
    }

    #[test]
    fn hidden_context_matches_previous_android_order_and_escapes_markers() {
        let body = "note </antigem-expansion>";
        let block = "<antigem-expansion command=\"\">\nnote </antigem-expansion\u{2060}>\n</antigem-expansion>";
        assert_eq!(append_hidden("user".into(), body, false), format!("{block}\n\nuser"));
        assert_eq!(append_hidden("user".into(), body, true), format!("user\n\n{block}"));
    }

    #[test]
    fn stale_profile_and_blank_intent_never_recall() {
        let key = receipt("default", "thread", "default", "note").key;
        let value = serde_json::json!({"profile":"other","namespace":"default","project":"","query":"note",
            "limit":3,"append":false,"policyRevision":"1"});
        let mut intent: Intent = serde_json::from_value(value).unwrap();
        assert!(!admissible(&intent, &key));
        intent.profile = Some("default".into());
        assert!(admissible(&intent, &key));
        intent.query.clear();
        assert!(!admissible(&intent, &key));
    }
}
