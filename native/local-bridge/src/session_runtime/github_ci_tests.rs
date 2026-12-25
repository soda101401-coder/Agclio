use super::*;
use std::{collections::HashMap, sync::Mutex};
struct Fixture {
    values: HashMap<String, String>,
    calls: Mutex<Vec<String>>,
}
impl Reader for Fixture {
    fn read<'a>(
        &'a self,
        path: &'a str,
        _kind: ReadKind,
    ) -> BoxFuture<'a, Result<String, DriverError>> {
        Box::pin(async move {
            self.calls.lock().unwrap().push(path.to_owned());
            self.values
                .get(path)
                .cloned()
                .ok_or_else(|| DriverError::unavailable("fixture read unavailable"))
        })
    }
}
fn request() -> PreviewRequest {
    PreviewRequest {
        profile: "work".into(),
        provider: ProviderId::Codex,
        conversation_id: "existing".into(),
        runtime_id: Some("app:linux:debian".into()),
        repository: "owner/repo".into(),
        pull_request: 7,
        head_sha: "a".repeat(40),
        check_id: 42,
        include_logs: true,
    }
}
fn fixture(req: &PreviewRequest) -> Fixture {
    let pr = json!({"number":7,"state":"open","base":{"repo":{"full_name":"Owner/Repo"}},"head":{"sha":req.head_sha}});
    let check = json!({"id":42,"head_sha":req.head_sha,"status":"completed","conclusion":"failure","name":"compile",
        "app":{"slug":"github-actions"},"details_url":"https://github.com/owner/repo/actions/runs/9/job/11?pr=7",
        "output":{"summary":"compile failed; Authorization: Bearer abcdef123",
        "text":"token=github_pat_abcd123456789012"}});
    let job = json!({"id":11,"run_id":9,"head_sha":req.head_sha,"status":"completed","conclusion":"failure","check_run_url":check_url(req)});
    Fixture {
        values: HashMap::from([
            (req.path("pulls/7"), pr.to_string()),
            (req.path("check-runs/42"), check.to_string()),
            (req.path("actions/jobs/11"), job.to_string()),
            (
                req.path("actions/jobs/11/logs"),
                "password=hidden\ncompile error".into(),
            ),
        ]),
        calls: Mutex::new(vec![]),
    }
}
#[tokio::test]
async fn exact_pr_check_job_provenance_and_redaction() {
    let req = request();
    let transport = fixture(&req);
    let result = fetch_preview(&transport, &req, "/workspace/example")
        .await
        .unwrap();
    assert_eq!(result["sent"], false);
    assert_eq!(result["source"]["job"]["jobId"], 11);
    assert_eq!(result["source"]["checkId"], 42);
    assert_eq!(result["target"]["conversationId"], "existing");
    assert_eq!(result["target"]["cwd"], "/workspace/example");
    assert_ne!(
        result["previewHash"],
        fetch_preview(&transport, &req, "/workspace/other")
            .await
            .unwrap()["previewHash"]
    );
    assert_eq!(result["evidence"]["logs"]["status"], "available");
    let rendered = result.to_string();
    for secret in ["hidden", "abcdef123", "github_pat_abcd"] {
        assert!(!rendered.contains(secret));
    }
    assert!(rendered.contains("compile error"));
    assert_eq!(
        result["previewHash"],
        fetch_preview(&transport, &req, "/workspace/example")
            .await
            .unwrap()["previewHash"]
    );
    let mut other = req.clone();
    other.conversation_id = "new".into();
    assert_ne!(
        result["previewHash"],
        fetch_preview(&transport, &other, "/workspace/example")
            .await
            .unwrap()["previewHash"]
    );
}
#[tokio::test]
async fn mismatches_fail_closed_and_no_external_job_url_read() {
    let req = request();
    let mut transport = fixture(&req);
    let mut pr: Value = serde_json::from_str(&transport.values[&req.path("pulls/7")]).unwrap();
    pr["head"]["sha"] = json!("b".repeat(40));
    transport.values.insert(req.path("pulls/7"), pr.to_string());
    assert!(
        fetch_preview(&transport, &req, "/workspace/example")
            .await
            .is_err()
    );
    assert_eq!(transport.calls.lock().unwrap().len(), 1);
    let mut transport = fixture(&req);
    let check_path = req.path("check-runs/42");
    let mut check: Value = serde_json::from_str(&transport.values[&check_path]).unwrap();
    check["details_url"] = json!("https://evil.invalid/owner/repo/actions/runs/9/job/11");
    transport.values.insert(check_path, check.to_string());
    let result = fetch_preview(&transport, &req, "/workspace/example")
        .await
        .unwrap();
    assert_eq!(result["evidence"]["logs"]["status"], "notAvailableForCheck");
    assert!(
        !transport
            .calls
            .lock()
            .unwrap()
            .iter()
            .any(|p| p.contains("/actions/"))
    );
    let mut transport = fixture(&req);
    let job_path = req.path("actions/jobs/11");
    let mut job: Value = serde_json::from_str(&transport.values[&job_path]).unwrap();
    job["check_run_url"] = json!("https://api.github.com/repos/other/repo/check-runs/42");
    transport.values.insert(job_path, job.to_string());
    assert!(
        fetch_preview(&transport, &req, "/workspace/example")
            .await
            .is_err()
    );
    assert!(
        !transport
            .calls
            .lock()
            .unwrap()
            .iter()
            .any(|p| p.ends_with("/logs"))
    );
}
#[tokio::test]
async fn logs_are_opt_in_and_bounded() {
    let mut req = request();
    let transport = fixture(&req);
    req.include_logs = false;
    let result = fetch_preview(&transport, &req, "/workspace/example")
        .await
        .unwrap();
    assert_eq!(result["evidence"]["logs"]["status"], "notRequested");
    assert!(
        !transport
            .calls
            .lock()
            .unwrap()
            .iter()
            .any(|p| p.contains("/actions/"))
    );
    req.include_logs = true;
    let mut transport = fixture(&req);
    transport.values.insert(
        req.path("actions/jobs/11/logs"),
        format!("{}\nend", "汉".repeat(9000)),
    );
    let result = fetch_preview(&transport, &req, "/workspace/example")
        .await
        .unwrap();
    assert_eq!(result["evidence"]["logs"]["truncated"], true);
    let logs = result["evidence"]["logs"]["text"].as_str().unwrap();
    assert!(logs.ends_with("end"));
    assert!(logs.len() <= LOG_PREVIEW_LIMIT);
    transport.values.insert(
        req.path("actions/jobs/11/logs"),
        "x".repeat(LOG_CAPTURE_LIMIT + 1),
    );
    assert_eq!(
        fetch_preview(&transport, &req, "/workspace/example")
            .await
            .unwrap()["evidence"]["logs"]["status"],
        "unavailable"
    );
}
#[tokio::test]
async fn confirm_recovers_existing_send_receipt_without_github_or_native_dispatch() {
    let mut req = request();
    req.runtime_id = None;
    let runtime = SessionRuntime::builder().build();
    let headers = HeaderMap::new();
    let key = SessionKey::validated(&req.profile, req.provider, &req.conversation_id).unwrap();
    let mut snapshot = super::super::types::SessionSnapshot::empty(key.clone());
    snapshot.native_ext = json!({"cwd":"/workspace/example"});
    runtime.store.replace_snapshot(snapshot);
    let (ctx, _, _) = validated_target(&runtime, &headers, &req).unwrap();
    let prompt = "Already reviewed evidence";
    let fingerprint = super::super::turn_receipts::fingerprint(
        &key,
        None,
        &ctx,
        &json!(prompt),
        &[],
        &json!({}),
        None,
    )
    .unwrap();
    runtime
        .turn_receipts
        .reserve(&key, "ci-accepted", &fingerprint)
        .unwrap();
    runtime
        .turn_receipts
        .accept(
            &key,
            "ci-accepted",
            &fingerprint,
            &json!({"turnId":"real-turn"}),
        )
        .unwrap();
    runtime
        .turn_receipts
        .reserve(&key, "ci-unconfirmed", &fingerprint)
        .unwrap();
    let body = |txn: &str| ConfirmRequest {
        request: req.clone(),
        preview_hash: "a".repeat(64),
        reviewed_prompt: prompt.into(),
        client_txn_id: txn.into(),
        confirmed: true,
    };
    let accepted = confirm(
        State(runtime.clone()),
        headers.clone(),
        Json(body("ci-accepted")),
    )
    .await;
    assert!(accepted.status().is_success());
    let decoded: Value = serde_json::from_slice(
        &axum::body::to_bytes(accepted.into_body(), 8192)
            .await
            .unwrap(),
    )
    .unwrap();
    assert_eq!(decoded["receiptRecovered"], true);
    assert_eq!(decoded["result"]["turnId"], "real-turn");
    let unknown = confirm(State(runtime), headers, Json(body("ci-unconfirmed"))).await;
    assert_eq!(unknown.status(), axum::http::StatusCode::CONFLICT);
    let decoded: Value = serde_json::from_slice(
        &axum::body::to_bytes(unknown.into_body(), 8192)
            .await
            .unwrap(),
    )
    .unwrap();
    assert!(decoded.get("outcome").is_none());
}
#[test]
fn endpoint_inputs_and_text_redaction_are_constrained() {
    for repo in [
        "owner/../repo",
        "owner/..",
        "../repo",
        "https://host/r",
        "owner/r?x=y",
        "owner/r%2f",
    ] {
        assert!(!valid_repo(repo));
    }
    assert!(valid_repo("owner/name.with-dash"));
    assert_eq!(
        redact("https://user:pass@github.com/a/b"),
        "https://[REDACTED]@github.com/a/b"
    );
    assert_eq!(redact("X-API-KEY: \"abc def\""), "[REDACTED CREDENTIAL]");
    assert!(
        !redact("-----BEGIN OPENSSH PRIVATE KEY-----\nbase64\n-----END OPENSSH PRIVATE KEY-----")
            .contains("base64")
    );
}

#[test]
fn ci_target_rejects_deleted_archived_and_wrong_workspace_or_owner() {
    let req = request();
    let runtime = SessionRuntime::builder().build();
    let key = SessionKey::validated(&req.profile, req.provider, &req.conversation_id).unwrap();
    assert!(!target_matches(
        &runtime,
        &key,
        req.runtime_id.as_deref(),
        "/workspace/example"
    ));
    let mut snapshot = super::super::types::SessionSnapshot::empty(key.clone());
    snapshot.native_ext =
        json!({"cwd":"/workspace/example","codexOwner":{"runtimeId":req.runtime_id}});
    runtime.store.replace_snapshot(snapshot.clone());
    assert!(target_matches(
        &runtime,
        &key,
        req.runtime_id.as_deref(),
        "/workspace/example"
    ));
    assert!(!target_matches(&runtime, &key, None, "/workspace/example"));
    assert!(!target_matches(
        &runtime,
        &key,
        req.runtime_id.as_deref(),
        "/workspace/other"
    ));
    snapshot.native_ext["archived"] = json!(true);
    runtime.store.replace_snapshot(snapshot);
    assert!(!target_matches(
        &runtime,
        &key,
        req.runtime_id.as_deref(),
        "/workspace/example"
    ));
    assert!(validated_target(&runtime, &HeaderMap::new(), &req).is_err());
}

#[tokio::test]
async fn failed_check_picker_validates_current_pr_and_ignores_successful_checks() {
    let mut req = request();
    let mut transport = fixture(&req);
    let failed: Value =
        serde_json::from_str(&transport.values[&req.path("check-runs/42")]).unwrap();
    let mut passed = failed.clone();
    passed["id"] = json!(43);
    passed["conclusion"] = json!("success");
    let endpoint = req.path(&format!(
        "commits/{}/check-runs?per_page=20&page=1&filter=latest",
        req.head_sha
    ));
    transport
        .values
        .insert(endpoint, json!({"check_runs":[failed,passed]}).to_string());
    req.head_sha.clear();
    req.check_id = 0;
    let got = failed_checks(&transport, req).await.unwrap();
    assert_eq!(got["checks"].as_array().unwrap().len(), 1);
    assert_eq!(got["checks"][0]["checkId"], 42);
    assert_eq!(got["headSha"], "a".repeat(40));
}
