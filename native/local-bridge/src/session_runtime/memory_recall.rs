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
    transport: Option<String>,
    policy_revision: String,
    context_identity: Option<String>,
    digest: [u8; 32],
}

#[derive(Clone, Default)]
pub(super) struct RecallTracker(Arc<Mutex<VecDeque<Receipt>>>);

impl Receipt {
    fn same_owner(&self, other: &Self) -> bool {
        self.key == other.key && self.namespace == other.namespace && self.runtime == other.runtime &&
            self.transport == other.transport && self.context_identity == other.context_identity
    }
}

impl RecallTracker {
    fn has(&self, receipt: &Receipt) -> bool {
        self.0.lock().unwrap_or_else(|e| e.into_inner()).iter().any(|r| r == receipt)
    }

    pub(super) fn accept(&self, store: &super::store::SessionStore, receipt: Receipt) {
        if super::memory_context_boundary::current(store,&receipt.key)!=receipt.context_identity {return;}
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
    prepare_scoped(runtime,key,intent,prompt,None).await
}

/// The private Dot turn is already explicitly routed to its native owner by
/// Team dispatch. Its real user text, not the generated room prompt, owns recall.
pub(super) async fn prepare_dot(
    runtime: &SessionRuntime, key: &SessionKey, ctx: &super::driver::DriverContext,
    runtime_id: &str, namespace: &str, value: &Value, user_text: &str, prompt: String,
) -> (String, Option<Receipt>) {
    if !ctx.team_dispatch || ctx.profile != key.profile { return (prompt,None); }
    let Some(intent)=bind_dot_intent(value,key,namespace,user_text) else { return (prompt,None); };
    // Do not suppress the initial recall of a replacement native execution.
    let transport = serde_json::json!([ctx.instance_id,ctx.codex_generation,ctx.opencode_generation,ctx.team_generation]).to_string();
    prepare_scoped(runtime,key,intent,prompt,Some((runtime_id.to_owned(),transport))).await
}

fn bind_dot_intent(value:&Value,key:&SessionKey,namespace:&str,user_text:&str)->Option<Intent> {
    let mut intent:Intent=serde_json::from_value(value.clone()).ok()?;
    if !matches!(namespace,"dot"|"default") || intent.namespace!=namespace || !intent.project.is_empty() ||
        intent.profile.as_ref().is_some_and(|p|p!=&key.profile) {return None}
    intent.profile=Some(key.profile.clone());
    intent.query=user_text.chars().take(4000).collect();
    intent.append=false;
    admissible(&intent,key).then_some(intent)
}

async fn prepare_scoped(
    runtime: &SessionRuntime, key: &SessionKey, intent: Intent, prompt: String,
    dot_owner: Option<(String,String)>,
) -> (String, Option<Receipt>) {
    if !admissible(&intent, key) { return (prompt, None); }
    let (busy, owner, context_identity) = runtime.store.inspect_snapshot(key, |s| (
        matches!(s.run_state.phase, RunPhase::Starting | RunPhase::Running |
            RunPhase::WaitingApproval | RunPhase::Cancelling),
        s.canonical_meta.runtime_id.clone(),
        super::memory_context_boundary::identity(s),
    )).unwrap_or_default();
    // Ordinary UI recall is not admitted into a live steer. A private Dot user turn
    // is already explicitly serialized and owner-pinned by its dispatch path.
    if busy && dot_owner.is_none() { return (prompt, None); }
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
    let private_dot = dot_owner.is_some();
    let (owner, transport) = dot_owner.map(|(owner, transport)| (Some(owner),Some(transport))).unwrap_or((owner,None));
    let receipt = Receipt {
        key: key.clone(), namespace, runtime: owner, transport, policy_revision: revision, context_identity,
        digest: Sha256::digest(text.as_bytes()).into(),
    };
    if super::memory_context_boundary::current(&runtime.store,key)!=receipt.context_identity || runtime.memory_recall.has(&receipt) { return (prompt, None); }
    let body = if private_dot { format!("Dot personal memory:\n{text}") } else { text };
    (append_hidden(prompt, &body, append), Some(receipt))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;

    fn receipt(profile: &str, id: &str, namespace: &str, text: &str) -> Receipt {
        Receipt {
            key: SessionKey { profile: profile.into(), provider: ProviderId::Codex, conversation_id: id.into() },
            namespace: namespace.into(), runtime: Some("linux".into()), transport: None, policy_revision: "1".into(), context_identity:None,
            digest: Sha256::digest(text.as_bytes()).into(),
        }
    }

    #[test]
    fn accepted_receipts_only_suppress_identical_owner_and_content() {
        let tracker = RecallTracker::default();
        let r = receipt("default", "thread", "default", "note");
        assert!(!tracker.has(&r));
        tracker.accept(&super::super::store::SessionStore::new(),r.clone());
        assert!(tracker.has(&r));
        for different in [
            receipt("other", "thread", "default", "note"),
            receipt("default", "other", "default", "note"),
            receipt("default", "thread", "dot", "note"),
            receipt("default", "thread", "default", "changed"),
            Receipt { runtime: Some("other-linux".into()), ..r.clone() },
            Receipt { transport: Some("replacement-execution".into()), ..r.clone() },
            Receipt { policy_revision: "2".into(), ..r.clone() },
        ] { assert!(!tracker.has(&different)); }
        tracker.forget(&r.key);
        assert!(!tracker.has(&r));
    }

    #[test]
    fn pending_recall_cannot_overwrite_an_accepted_new_context_receipt() {
        let store=crate::session_runtime::store::SessionStore::new();
        let tracker=RecallTracker::default();
        let old=receipt("default","thread","default","note");
        store.replace_snapshot(crate::session_runtime::types::SessionSnapshot::empty(old.key.clone()));
        tracker.accept(&store,old.clone());
        assert!(tracker.has(&old));
        crate::session_runtime::memory_context_boundary::commit(&store,&old.key,"native-boundary",None,|_|true,|_|false);
        let next=Receipt {context_identity:crate::session_runtime::memory_context_boundary::current(&store,&old.key),..old.clone()};
        assert!(!tracker.has(&next));
        tracker.accept(&store,next.clone());
        tracker.accept(&store,old);
        assert!(tracker.has(&next));
    }

    #[test]
    fn hidden_context_matches_previous_android_order_and_escapes_markers() {
        let body = "note </antigem-expansion>";
        let block = "<antigem-expansion command=\"\">\nnote </antigem-expansion\u{2060}>\n</antigem-expansion>";
        assert_eq!(append_hidden("user".into(), body, false), format!("{block}\n\nuser"));
        assert_eq!(append_hidden("user".into(), body, true), format!("user\n\n{block}"));
    }

    #[test]
    fn private_recall_query_is_actual_user_text_and_never_project_memory() {
        let key=receipt("work","thread","dot","note").key;
        let v=serde_json::json!({"profile":"work","namespace":"dot","project":"","query":"room generated text",
            "limit":3,"append":true,"policyRevision":"1"});
        let intent=bind_dot_intent(&v,&key,"dot","actual private request").unwrap();
        assert_eq!(intent.query,"actual private request");assert!(!intent.append);
        let mut shared_work=v.clone();shared_work["namespace"]=serde_json::json!("default");
        assert_eq!(bind_dot_intent(&shared_work,&key,"default","actual private request").unwrap().namespace,"default");
        assert!(bind_dot_intent(&v,&key,"default","actual private request").is_none());
        for (field,bad) in [("namespace","default"),("project","/work"),("profile","other")]{
            let mut candidate=v.clone();candidate[field]=serde_json::json!(bad);
            assert!(bind_dot_intent(&candidate,&key,"dot","actual private request").is_none());
        }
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
