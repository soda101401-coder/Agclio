use super::*;
use crate::session_runtime::{
    CommandQuery, dispatch_comparison_task, transport_context,
    turn_receipts,
    turn_submission::{self, SendEvidence, SubmittedTurn},
    types::SessionCommand,
};
use axum::{Json, extract::{Query, State}, http::{HeaderMap, StatusCode}};

#[tokio::test]
async fn typed_comparison_submit_is_recovered_by_the_public_receipt_without_a_second_send() {
    let home = tempfile::tempdir().unwrap();
    let builder = SessionRuntime::builder_with_home(home.path().to_owned());
    let store = builder.store();
    let runtime = builder.register_driver(Arc::new(MockDriver {
        provider: ProviderId::Codex,
        store: store.clone(),
    })).build();
    let headers = HeaderMap::new();
    let query = |owner: &str| CommandQuery {
        profile: Some("work".into()),
        runtime_id: Some(owner.into()),
    };
    let create = turn_submission::request_create(&runtime, &headers, query("app-runtime"),
        ProviderId::Codex, json!({"id":"native-thread"})).await.unwrap();
    let key = create.snapshot.key;
    assert_eq!(key.profile, "work");
    let send = || dispatch_comparison_task(&runtime, &headers, "work".into(),
        Some("app-runtime".into()), key.clone(), "review the change".into(), "tx-1".into());

    let fresh = send().await.unwrap();
    assert!(matches!(&fresh, SubmittedTurn::Fresh { receipt_durable: true, .. }));
    assert_eq!(fresh.native_turn_id(), Some("t1"));
    let after_send = store.snapshot(&key).unwrap().revision;
    let retry = send().await.unwrap();
    assert!(matches!(&retry, SubmittedTurn::Recovered(_)));
    assert_eq!(retry.native_turn_id(), Some("t1"));
    assert_eq!(store.snapshot(&key).unwrap().revision, after_send);

    let receipt = |input: &str, owner: &str| {
        let command = SessionCommand::Send {
            provider: ProviderId::Codex, conversation_id: key.conversation_id.clone(),
            input: json!(input), attachments: vec![], params: json!({}), timeout_ms: Some(30_000),
            client_txn_id: Some("tx-1".into()), delivery_mode: None,
        };
        turn_submission::read_send_receipt(State(runtime.clone()), headers.clone(),
            Query(query(owner)), Json(command))
    };
    let response = receipt("review the change", "app-runtime").await;
    assert_eq!(response.status(), StatusCode::OK);
    let bytes = axum::body::to_bytes(response.into_body(), 4096).await.unwrap();
    let body: Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(body["receiptStatus"], "accepted");
    assert_eq!(body["result"]["turnId"], "t1");
    assert_eq!(receipt("different prompt", "app-runtime").await.status(), StatusCode::CONFLICT);
    assert_eq!(receipt("review the change", "other-runtime").await.status(), StatusCode::CONFLICT);

    // CI's pre-network lookup supplies the already verified owner and the
    // exact reviewed prompt. Reserved evidence is not delivery and cannot replay.
    let ctx = transport_context(&headers, Some("work".into()), Some("app-runtime".into())).unwrap();
    let prompt = json!("review the change");
    let params = json!({});
    let evidence = || SendEvidence { input: &prompt, attachments: &[], params: &params, delivery: None };
    let scoped_lookup = || turn_submission::lookup_intent(&runtime, &key, &ctx,
        ctx.runtime_id.as_deref(), "tx-unconfirmed", evidence()).unwrap();
    let (fingerprint, missing) = scoped_lookup();
    assert!(matches!(missing, turn_receipts::Lookup::Missing));
    runtime.turn_receipts.reserve(&key, "tx-unconfirmed", &fingerprint).unwrap();
    assert!(matches!(scoped_lookup().1, turn_receipts::Lookup::Unconfirmed));
    let error = dispatch_comparison_task(&runtime, &headers, "work".into(),
        Some("app-runtime".into()), key.clone(), "review the change".into(), "tx-unconfirmed".into())
        .await.unwrap_err();
    assert_eq!(error.status, StatusCode::CONFLICT);
    assert_eq!(error.outcome, None);
    assert_eq!(store.snapshot(&key).unwrap().revision, after_send);
}
