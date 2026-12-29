use super::*;
use crate::session_runtime::types::{ProviderId, SessionKey, SessionSnapshot};
use reqwest::{Client, StatusCode};
use tokio::net::TcpListener;

struct PreviewServer {
    url: String,
    http: Client,
    worker: tokio::task::JoinHandle<()>,
}

impl Drop for PreviewServer {
    fn drop(&mut self) {
        self.worker.abort();
    }
}

impl PreviewServer {
    async fn start(state: ExtensionsGatewayState) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let worker = tokio::spawn(async move {
            axum::serve(listener, routes_with_state::<()>(state)).await.unwrap();
        });
        Self { url: format!("http://{addr}/api/v2/webpreview/sessions"), http: Client::new(), worker }
    }

    async fn command(&self, body: Value, status: StatusCode) -> Value {
        let response = self.http.post(&self.url).json(&body).send().await.unwrap();
        assert_eq!(response.status(), status, "{body}");
        response.json().await.unwrap_or(Value::Null)
    }

    async fn inspect(&self, target: &Target) -> Value {
        self.command(json!({"action":"inspect","target":target}), StatusCode::OK).await
    }

    async fn list(&self, active: bool) -> Vec<Value> {
        let response: Value = self.http.get(&self.url)
            .query(&[("activeOnly", active)]).send().await.unwrap()
            .error_for_status().unwrap().json().await.unwrap();
        response["sessions"].as_array().unwrap().clone()
    }
}

fn create_owner(store: &SessionStore, thread: &str, runtime: &str, cwd: &str) -> Target {
    let key = SessionKey::validated("default", ProviderId::Codex, thread).unwrap();
    let mut snapshot = SessionSnapshot::empty(key);
    snapshot.native_ext = json!({"cwd":cwd,"codexOwner":{"runtimeId":runtime}});
    let stored = store.replace_snapshot(snapshot);
    Target {
        profile: "default".into(), provider: ProviderId::Codex, conversation_id: thread.into(),
        runtime_id: runtime.into(), cwd: cwd.into(), bridge_epoch: stored.bridge_epoch,
    }
}

fn attach(owner: &Target, expected: &Value, url: &str) -> Value {
    json!({"action":"attach","target":owner,"expectedRevision":expected,"url":url,"title":"Vite","viewport":"mobile"})
}

#[tokio::test]
async fn loopback_http_separates_scope_and_never_replays_stale_attach_or_detach() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::new();
    let first = create_owner(&store, "first", "linux-a", "/project-a");
    let second = create_owner(&store, "second", "linux-b", "/project-b");
    let server = PreviewServer::start(ExtensionsGatewayState::with_session_store(home.path().into(), store.clone())).await;
    let first_base = server.inspect(&first).await;
    let url = "http://localhost:5173/app?private=1#token";
    let first_write = attach(&first, &first_base["revision"], url);
    let first_attached = server.command(first_write.clone(), StatusCode::OK).await;
    let second_base = server.inspect(&second).await;
    let second_attached = server.command(attach(&second, &second_base["revision"], url), StatusCode::OK).await;
    assert_ne!(first_attached["id"], second_attached["id"]);
    assert_eq!(server.list(true).await.len(), 2);
    assert!(server.list(true).await.iter().all(|row| row["url"] == "http://localhost:5173/app"));
    server.command(first_write.clone(), StatusCode::CONFLICT).await;

    let detached = server.command(json!({"action":"detach","target":first,"revision":first_attached["revision"]}), StatusCode::OK).await;
    assert_eq!(detached["active"], false);
    assert_eq!(server.list(true).await.len(), 1);
    server.command(first_write, StatusCode::CONFLICT).await;
    let fresh = server.command(attach(&first, &detached["revision"], url), StatusCode::OK).await;
    server.command(json!({"action":"detach","target":first,"revision":first_attached["revision"]}), StatusCode::CONFLICT).await;
    server.command(json!({"action":"renew","target":first,"revision":first_attached["revision"]}), StatusCode::CONFLICT).await;
    assert_eq!(server.command(json!({"action":"renew","target":first,"revision":fresh["revision"]}), StatusCode::OK).await, fresh);
    assert_eq!(server.list(true).await.len(), 2);

    create_owner(&store, "first", "linux-a", "/moved");
    server.command(json!({"action":"renew","target":first,"revision":fresh["revision"]}), StatusCode::CONFLICT).await;
    assert_eq!(server.list(true).await.len(), 1);
    assert_eq!(server.list(false).await.len(), 2);
}

#[tokio::test]
async fn manual_page_disconnect_expiry_and_restart_do_not_fake_active_preview() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::new();
    let target = create_owner(&store, "first", "linux", "/project");
    let state = ExtensionsGatewayState::with_session_store(home.path().into(), store.clone());
    let server = PreviewServer::start(state.clone()).await;
    server.command(json!({"url":"http://localhost:5173/app","attached":true}), StatusCode::UNPROCESSABLE_ENTITY).await;
    let base = server.inspect(&target).await;
    server.command(attach(&target, &base["revision"], "https://example.com"), StatusCode::BAD_REQUEST).await;
    assert!(server.list(false).await.is_empty());

    let receipt = server.command(attach(&target, &base["revision"], "http://localhost:5173/app"), StatusCode::OK).await;
    let id = receipt["id"].as_str().unwrap();
    {
        let mut leases = state.preview_leases.lock().unwrap();
        leases.get_mut(id).unwrap().expires = Instant::now();
    }
    assert_eq!(server.list(false).await[0]["attached"], false);
    server.command(json!({"action":"renew","target":target,"revision":receipt["revision"]}), StatusCode::CONFLICT).await;

    let fresh = server.command(attach(&target, &receipt["revision"], "http://localhost:5173"), StatusCode::OK).await;
    assert_eq!(server.list(true).await.len(), 1);
    let recovered = PreviewServer::start(ExtensionsGatewayState::with_session_store(home.path().into(), store)).await;
    assert!(recovered.list(true).await.is_empty());
    assert_eq!(recovered.list(false).await[0]["id"], id);
    recovered.command(json!({"action":"renew","target":target,"revision":fresh["revision"]}), StatusCode::CONFLICT).await;
    let status = recovered.http.post(&recovered.url).header("x-agclio-persistence-environment", "other")
        .json(&json!({"action":"inspect","target":target})).send().await.unwrap().status();
    assert_eq!(status, StatusCode::CONFLICT);
    recovered.http.delete(&recovered.url).query(&[("id",id)]).send().await.unwrap().error_for_status().unwrap();
    recovered.command(attach(&target, &fresh["revision"], "http://localhost:5173"), StatusCode::CONFLICT).await;
    assert!(recovered.list(false).await.is_empty());
}

#[tokio::test]
async fn native_dev_tools_use_only_their_exact_attached_preview_revision() {
    let home = tempfile::tempdir().unwrap();
    let store = SessionStore::new();
    let first = create_owner(&store, "first", "linux-a", "/project-a");
    let second = create_owner(&store, "second", "linux-b", "/project-b");
    let state = ExtensionsGatewayState::with_session_store(home.path().into(), store.clone());
    let resolver = state.dev_preview_resolver();
    let server = PreviewServer::start(state.clone()).await;
    let request = |target: &Target| HostRequest {
        provider: target.provider, profile: target.profile.clone(),
        runtime_id: Some(target.runtime_id.clone()),
        conversation_id: Some(target.conversation_id.clone()),
        kind: "androidBrowser".into(), intent: json!({"tool":"dev_web_preview_status","args":{}}),
    };
    assert!(resolver.resolve(&request(&first)).is_none());
    let initial = server.inspect(&first).await;
    let first_attached = server.command(attach(&first,&initial["revision"],"http://localhost:5173"),StatusCode::OK).await;
    let binding = resolver.resolve(&request(&first)).unwrap();
    assert_eq!(binding.wire()["id"],first_attached["id"]);
    assert_eq!(binding.wire()["revision"],first_attached["revision"]);
    assert!(resolver.resolve(&request(&second)).is_none());
    let mut wrong_runtime = request(&first);
    wrong_runtime.runtime_id = Some(second.runtime_id.clone());
    assert!(resolver.resolve(&wrong_runtime).is_none());
    let second_base = server.inspect(&second).await;
    let second_attached = server.command(attach(&second,&second_base["revision"],"http://localhost:5173"),StatusCode::OK).await;
    assert_ne!(resolver.resolve(&request(&second)).unwrap().wire()["id"],binding.wire()["id"]);
    // Explicit renderer replacement invalidates the in-flight receipt.
    server.command(attach(&first,&first_attached["revision"],"http://localhost:5174"), StatusCode::OK).await;
    assert!(!resolver.is_current(&binding));
    let fresh = resolver.resolve(&request(&first)).unwrap();
    assert!(resolver.is_current(&fresh));
    create_owner(&store,"first","linux-a","/moved");
    assert!(!resolver.is_current(&fresh));
    assert!(resolver.resolve(&request(&first)).is_none());
    // Expired lease is not restored from disk or used by another room.
    let second_binding = resolver.resolve(&request(&second)).unwrap();
    let mut leases = state.preview_leases.lock().unwrap();
    leases.get_mut(second_attached["id"].as_str().unwrap()).unwrap().expires = Instant::now();
    drop(leases);
    assert!(!resolver.is_current(&second_binding));
    assert!(resolver.resolve(&request(&second)).is_none());
}
