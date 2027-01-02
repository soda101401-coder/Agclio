//! Passive full catalog snapshots on the existing authenticated session socket.
//! One bounded watch wakeup, no CLI startup, authentication operation or polling.
use super::{AuthCatalog, ProviderAuthStatus};
use axum::extract::ws::{Message, WebSocket};
use serde_json::json;
use std::time::Duration;
use tokio::{sync::watch, time::timeout};

fn same_rows(left: &[ProviderAuthStatus], right: &[ProviderAuthStatus]) -> bool {
    // Evidence time changes only on a real catalog observation, and is
    // needed to distinguish a freshly confirmed account from a failed probe.
    left == right
}

fn is_refresh_preflight_frame(text: &str) -> bool {
    serde_json::from_str::<serde_json::Value>(text)
        .ok()
        .and_then(|value| value.get("type").and_then(|t| t.as_str()).map(|t| t == "refreshPreflight"))
        .unwrap_or(false)
}

async fn send(
    socket: &mut WebSocket,
    profile: &str,
    epoch: u64,
    revision: u64,
    rows: &[ProviderAuthStatus],
    preflight: &serde_json::Value,
) -> bool {
    matches!(timeout(Duration::from_secs(30),socket.send(Message::Text(json!({
        "profile":profile,"bridgeEpoch":epoch,"revision":revision,"statuses":rows,"preflight":preflight
    }).to_string().into()))).await,Ok(Ok(())))
}

pub(in crate::session_runtime) async fn serve(
    session_runtime: crate::session_runtime::SessionRuntime,
    catalog: AuthCatalog,
    shutdown: Option<watch::Receiver<bool>>,
    mut socket: WebSocket,
    profile: String,
    runtime: Option<String>,
    preflight_runtime: Option<String>,
    epoch: u64,
) {
    let mut changes = catalog.subscribe_changes();
    let mut revision = *changes.borrow_and_update();
    let mut last = catalog.stream_rows(&profile,runtime.as_deref());
    let mut last_preflight = session_runtime.preflight_report(&profile, preflight_runtime.as_deref());
    if !send(&mut socket,&profile,epoch,revision,&last,&last_preflight).await { return }
    loop {
        tokio::select! {
            _=crate::session_runtime::stream::wait_optional_shutdown(shutdown.clone())=>return,
            input=socket.recv()=>match input {
                None|Some(Err(_))|Some(Ok(Message::Close(_)))=>return,
                Some(Ok(Message::Text(text))) if is_refresh_preflight_frame(&text)=>{
                    let preflight = session_runtime.preflight_report(&profile, preflight_runtime.as_deref());
                    if !send(&mut socket,&profile,epoch,revision,&last,&preflight).await{return}
                    last_preflight = preflight;
                }
                _=>{}
            },
            changed=changes.changed()=>{
                if changed.is_err(){return}
                revision=*changes.borrow_and_update();
                let rows=catalog.stream_rows(&profile,runtime.as_deref());
                let preflight=session_runtime.preflight_report(&profile, preflight_runtime.as_deref());
                if same_rows(&last,&rows) && last_preflight == preflight {continue}
                if !send(&mut socket,&profile,epoch,revision,&rows,&preflight).await{return}
                last=rows;
                last_preflight=preflight;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{auth_catalog::AuthPhase,types::ProviderId};

    #[tokio::test]
    async fn authenticated_session_socket_receives_native_catalog_changes_without_cli() {
        use futures_util::StreamExt;
        use tokio_tungstenite::{client_async,tungstenite::client::IntoClientRequest};
        let builder=crate::session_runtime::SessionRuntime::builder();
        let catalog=builder.auth_catalog();
        let runtime=builder.build(); // deliberately no provider drivers/CLI
        let token_file=tempfile::NamedTempFile::new().unwrap();
        std::fs::write(token_file.path(),"123456789abc").unwrap();
        let auth=crate::auth::Auth::from_file(token_file.path()).unwrap();
        let app:axum::Router=runtime.routes();
        let app=app.layer(axum::middleware::from_fn_with_state(auth,crate::auth::require_auth));
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr=listener.local_addr().unwrap();
        let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap()});
        let url=format!("ws://{addr}/api/v2/sessions/ws?profile=work&authCatalog=true");
        let mut req=url.into_client_request().unwrap();
        req.headers_mut().insert("x-ag123456789abc_9qx","1".parse().unwrap());
        let (mut ws,_)=client_async(req,tokio::net::TcpStream::connect(addr).await.unwrap()).await.unwrap();
        let first=timeout(Duration::from_secs(3),ws.next()).await.unwrap().unwrap().unwrap();
        let first:serde_json::Value=serde_json::from_str(first.to_text().unwrap()).unwrap();
        assert_eq!(first["statuses"],json!([]));
        assert_eq!(first["preflight"]["success"],json!(true));
        assert_eq!(first["preflight"]["profile"],json!("work"));
        assert!(first["preflight"]["providers"].is_array());
        let mut status=ProviderAuthStatus::unknown("work",ProviderId::Codex);
        status.runtime_id=Some("rt-one".into());
        status.phase=AuthPhase::SignedIn;
        status.login_url=Some("https://example.invalid/private-callback".into());
        status.native_ext=json!({"token":"secret-fixture","accountId":"id"});
        catalog.upsert(status.clone());
        let frame=timeout(Duration::from_secs(3),ws.next()).await.unwrap().unwrap().unwrap();
        let frame:serde_json::Value=serde_json::from_str(frame.to_text().unwrap()).unwrap();
        assert_eq!(frame["profile"],"work");
        assert_eq!(frame["statuses"][0]["phase"],"signedIn");
        assert_eq!(frame["statuses"][0]["runtimeId"],"rt-one");
        assert!(frame["statuses"][0].get("loginUrl").is_none());
        assert!(frame["statuses"][0]["nativeExt"].get("token").is_none());
        assert_eq!(frame["bridgeEpoch"],first["bridgeEpoch"]);
        assert!(frame["revision"].as_u64()>first["revision"].as_u64());
        catalog.upsert(ProviderAuthStatus::unknown("personal",ProviderId::Codex));
        assert!(timeout(Duration::from_millis(50),ws.next()).await.is_err());
        status.phase=AuthPhase::SignedOut;
        catalog.upsert(status);
        let frame=timeout(Duration::from_secs(3),ws.next()).await.unwrap().unwrap().unwrap();
        let frame:serde_json::Value=serde_json::from_str(frame.to_text().unwrap()).unwrap();
        assert_eq!(frame["statuses"][0]["phase"],"signedOut");
        assert_eq!(frame["statuses"].as_array().unwrap().len(),1);
        use futures_util::SinkExt;
        ws.send(tokio_tungstenite::tungstenite::Message::Text(r#"{"type":"refreshPreflight"}"#.into())).await.unwrap();
        let refreshed=timeout(Duration::from_secs(3),ws.next()).await.unwrap().unwrap().unwrap();
        let refreshed:serde_json::Value=serde_json::from_str(refreshed.to_text().unwrap()).unwrap();
        assert_eq!(refreshed["preflight"]["success"],json!(true));
        assert_eq!(refreshed["preflight"]["profile"],json!("work"));
        let _=ws.close(None).await;
        server.abort();
    }

    #[tokio::test]
    async fn auth_watch_snapshot_is_owner_scoped_and_coalesces_slow_readers() {
        let catalog=AuthCatalog::new();
        let mut changes=catalog.subscribe_changes();
        let mut status=ProviderAuthStatus::unknown("one",ProviderId::Codex);
        status.runtime_id=Some("runtime-a".into());
        status.phase=AuthPhase::SignedIn;
        status.email=Some("one@example.invalid".into());
        catalog.upsert(status.clone());
        changes.changed().await.unwrap();
        for i in 0..128 {
            status.account_label=Some(i.to_string());
            catalog.upsert(status.clone());
        }
        let mut another=ProviderAuthStatus::unknown("two",ProviderId::Codex);
        another.phase=AuthPhase::SignedIn;
        catalog.upsert(another);
        changes.changed().await.unwrap();
        let rows=catalog.stream_rows("one",None);
        assert_eq!(rows.len(),1);
        assert_eq!(rows[0].account_label.as_deref(),Some("127"));
        assert_eq!(rows,catalog.stream_rows("one",Some("runtime-a")));
        assert!(catalog.stream_rows("one",Some("runtime-b")).is_empty());
        assert_eq!(catalog.stream_rows("two",None).len(),1);
        assert!(!changes.has_changed().unwrap());
        status.phase=AuthPhase::SignedOut;
        catalog.upsert(status);
        changes.changed().await.unwrap();
        assert_eq!(catalog.stream_rows("one",None)[0].phase,AuthPhase::SignedOut);
    }
}
