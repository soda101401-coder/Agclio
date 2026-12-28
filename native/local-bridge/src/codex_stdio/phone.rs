//! Local Codex dynamic tools. Only native server requests can dispatch a phone action.
use super::{Codex, Duration, Value, json, timeout};
use crate::session_runtime::{
    host_requests::{HostRequest, HostRequests},
    store::SessionStore,
    types::{ProviderId, SessionKey},
};

pub(super) struct PhoneHost {
    runtime: String,
    broker: HostRequests,
    owners: SessionStore,
}

impl Codex {
    pub(crate) fn attach_phone_host(&self, runtime: &str, broker: &HostRequests, owners: &SessionStore) {
        if broker.has_android_binding()
            && self.execution_id().is_some()
            && self.binding.shared_server_url.is_none()
        {
            let _ = self.phone.set(PhoneHost {
                runtime: runtime.into(),
                broker: broker.clone(),
                owners: owners.clone(),
            });
        }
    }

    fn phone_session_owned(&self, thread: &str) -> bool {
        let Some(host) = self.phone.get() else { return false; };
        let Ok(key) = SessionKey::validated(self.profile(), ProviderId::Codex, thread) else { return false; };
        // The store's already-confirmed native create/resume owner is authoritative,
        // not the project's asynchronously projected run state.
        host.owners.inspect_snapshot(&key, |snapshot| {
            let owner = &snapshot.native_ext["codexOwner"];
            owner["runtimeId"].as_str() == Some(host.runtime.as_str())
                && owner["generation"].as_u64() == Some(self.generation)
        }).unwrap_or(false)
    }

    async fn phone_request(&self, thread: &str, intent: Value) -> Option<Value> {
        let host = self.phone.get()?;
        host.broker
            .phone_call(HostRequest {
                provider: ProviderId::Codex,
                runtime_id: Some(host.runtime.clone()),
                profile: self.profile().into(),
                conversation_id: Some(thread.to_owned()),
                kind: "androidPhone".into(),
                intent,
            })
            .await
    }

    pub(crate) async fn register_phone_tools(&self, params: &mut Value) {
        // Discovery is optional. A slow/unavailable device must not prevent thread creation.
        let Some(host) = self.phone.get() else { return };
        let request = host.broker.phone_catalog(self.profile());
        if let Ok(Some(catalog)) = timeout(Duration::from_secs(2), request).await {
            append_tools(params, catalog);
        }
    }

    /// Explicit operator preparation consumes the already-connected phone
    /// catalogue. The shared runtime is not probed or started again here.
    pub(crate) async fn register_worker_phone_tools(&self, params: &mut Value) -> bool {
        let Some(host)=self.phone.get() else {return false};
        // Usually cached; initial user-enabled Android connection may still be
        // handshaking. Only preparation waits for its actual one-time catalogue.
        let catalog=match host.broker.phone_catalog_now(self.profile()) {
            Some(catalog)=>catalog,
            None=>match timeout(Duration::from_secs(2),host.broker.phone_catalog(self.profile())).await {
                Ok(Some(catalog))=>catalog,_=>return false,
            },
        };
        append_tools(params,catalog);
        params["dynamicTools"].as_array().is_some_and(|tools|!tools.is_empty())
    }

    async fn run_phone_call(&self, p: &Value) -> Option<Value> {
        let thread = p["threadId"].as_str()?;
        let turn = p["turnId"].as_str()?;
        let tool = p["tool"].as_str()?;
        if !p["namespace"].is_null() || !p["arguments"].is_object()
            || !self.is_running_fast() || !self.phone_session_owned(thread) {
            return None;
        }
        let mut stopped = self.stop_requested.subscribe();
        let mut lease = {
            let mut session = self.inner.lock().await;
            if !session.subscribed.contains(thread) { return None; }
            session.turns.phone_lease(thread, turn)?
        };
        let result = tokio::select! {
            biased;
            _ = stopped.wait_for(|stop| *stop) => return None,
            _ = lease.changed() => return None,
            result = self.phone_request(
                thread,
                json!({
                    "generation":self.generation, "turnId":turn, "tool":tool, "args":p["arguments"]
                }),
            ) => result?,
        };
        let session = self.inner.lock().await;
        if !self.is_running_fast()
            || !session.subscribed.contains(thread)
            || !session.turns.owns_phone_turn(thread, turn)
        {
            return None;
        }
        drop(session);
        if !self.phone_session_owned(thread) { return None; }
        dynamic_result(result)
    }

    pub(super) async fn handle_phone_call(&self, frame: Value) {
        let start = std::time::Instant::now();
        let result = self.run_phone_call(&frame["params"]).await.unwrap_or_else(|| json!({
            "success":false, "contentItems":[{"type":"inputText",
                "text":"Phone tool unavailable or outcome unconfirmed. Stop and do not replay."}]
        }));
        let mut reply = json!({"id":frame["id"]});
        reply["result"] = result;
        let sent = self.write(&reply).await.is_ok();
        eprintln!(
            "[AndroidPhoneHost] roundTripMs={} sent={sent}",
            start.elapsed().as_millis()
        );
    }
}

fn append_tools(params: &mut Value, catalog: Value) {
    let Value::Array(entries) = catalog else {
        return;
    };
    if entries.is_empty() || !params.is_object() {
        return;
    }
    if params["dynamicTools"].is_null() {
        params["dynamicTools"] = json!([]);
    }
    let Some(tools) = params["dynamicTools"].as_array_mut() else {
        return;
    };
    for mut spec in entries {
        if !spec["name"].as_str().is_some_and(|s| !s.is_empty())
            || tools.iter().any(|t| t["name"] == spec["name"])
        {
            continue;
        }
        spec["type"] = json!("function");
        spec["deferLoading"] = json!(false);
        tools.push(spec);
    }
}

fn dynamic_result(mut result: Value) -> Option<Value> {
    let Value::Array(mut items) = result["content"].take() else {
        return None;
    };
    if items.is_empty() {
        return None;
    }
    for part in &mut items {
        match part["type"].as_str()? {
            "text" if part["text"].is_string() => part["type"] = json!("inputText"),
            "inputImage" if part["imageUrl"].is_string() => {}
            _ => return None,
        }
    }
    let mut response = json!({"success":result["isError"] != true});
    response["contentItems"] = Value::Array(items);
    Some(response)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn prewarmed_phone_connection_is_scoped_and_single_use() {
        use futures_util::{SinkExt, StreamExt};
        use tokio::net::{TcpListener, TcpStream};
        use tokio_tungstenite::{
            client_async,
            tungstenite::{Message, client::IntoClientRequest},
        };

        let secret = "a".repeat(64);
        let host = HostRequests::new_android(secret.clone(), "owner".into()).unwrap();
        let app = host.routes::<()>();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let http = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(3))
            .build()
            .unwrap();
        let ticket = || {
            http.post(format!("http://{addr}/api/local/phone/ticket"))
                .json(&json!({"profile":"default"}))
        };
        assert_eq!(ticket().send().await.unwrap().status().as_u16(), 403);
        let grant: Value = ticket()
            .header("x-agclio-host-control", &secret)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        let request = || {
            let mut req = format!("ws://{addr}/api/local/phone/ws")
                .into_client_request()
                .unwrap();
            req.headers_mut().insert(
                "x-agclio-phone-ticket",
                grant["ticket"].as_str().unwrap().parse().unwrap(),
            );
            req
        };
        let (mut ws, _) = client_async(request(), TcpStream::connect(addr).await.unwrap())
            .await
            .unwrap();
        assert!(
            client_async(request(), TcpStream::connect(addr).await.unwrap())
                .await
                .is_err()
        );
        ws.send(Message::Text(r#"[{"name":"android_screenshot"}]"#.into()))
            .await
            .unwrap();

        let mut codex = super::super::subscription_tests::test_codex();
        std::sync::Arc::get_mut(&mut codex.binding)
            .unwrap()
            .execution_id = Some("local".into());
        let store = SessionStore::new();
        codex.attach_phone_host("runtime", &host, &store);
        let key = SessionKey::validated("default", ProviderId::Codex, "chat").unwrap();
        let mut snapshot = crate::session_runtime::types::SessionSnapshot::empty(key.clone());
        snapshot.native_ext = json!({"codexOwner":{"runtimeId":"another-runtime","generation":codex.generation()}});
        store.replace_snapshot(snapshot.clone());
        let mut start = json!({});
        codex.register_phone_tools(&mut start).await;
        assert_eq!(start["dynamicTools"][0]["name"], "android_screenshot");
        assert!(
            timeout(Duration::from_millis(30), host.phone_catalog("other"))
                .await
                .is_err()
        );

        let mut params =
            json!({"threadId":"chat","turnId":"old","tool":"android_screenshot","arguments":{}});
        {
            let mut session = codex.inner.lock().await;
            session.subscribed.insert("chat".into());
            // A realtime handoff opens its native turn before any Kotlin UI projection.
            session.turns.event("thread/realtime/started", &json!({"threadId":"chat"}));
            session.turns.event("turn/started", &json!({"threadId":"chat","turn":{"id":"live"}}));
        }
        assert!(codex.run_phone_call(&params).await.is_none());
        params["turnId"] = json!("live");
        assert!(codex.run_phone_call(&params).await.is_none()); // Same native ID on wrong runtime.
        snapshot.native_ext = json!({"codexOwner":{"runtimeId":"runtime","generation":codex.generation()+1}});
        store.replace_snapshot(snapshot.clone());
        assert!(codex.run_phone_call(&params).await.is_none()); // Retired generation.
        snapshot.native_ext = json!({"codexOwner":{"runtimeId":"runtime","generation":codex.generation()}});
        store.replace_snapshot(snapshot);
        // Deliberately never update snapshot.runState: it is a projection, not authority.
        params["tool"] = json!("android_not_registered");
        assert!(codex.run_phone_call(&params).await.is_none());
        params["tool"] = json!("android_screenshot");
        let respond = async {
            let msg = ws.next().await.unwrap().unwrap();
            let command: Value = serde_json::from_str(msg.to_text().unwrap()).unwrap();
            assert_eq!(command["id"], 1);
            assert_eq!(
                command["request"]["intent"]["generation"],
                codex.generation()
            );
            assert_eq!(command["request"]["conversationId"], "chat");
            assert_eq!(command["request"]["runtimeId"], "runtime");
            let header = br#"{"id":1,"content":[{"type":"text","text":"screen"}]}"#;
            let mut bytes = (header.len() as u32).to_be_bytes().to_vec();
            bytes.extend_from_slice(header);
            bytes.push(0);
            ws.send(Message::Binary(bytes.into())).await.unwrap();
        };
        let reply = timeout(Duration::from_secs(3), async {
            tokio::join!(codex.run_phone_call(&params), respond).0
        })
        .await
        .unwrap()
        .unwrap();
        assert_eq!(
            reply["contentItems"][0]["imageUrl"],
            "data:image/jpeg;base64,AA=="
        );
        assert_eq!(reply["contentItems"][1]["text"], "screen");
        assert!(!host.has_pending_work());
        // A native interrupt must cancel the in-flight host socket even if
        // Android has not yet updated the UI or returned an operation result.
        let cancel = async {
            let msg = ws.next().await.unwrap().unwrap();
            let command: Value = serde_json::from_str(msg.to_text().unwrap()).unwrap();
            assert_eq!(command["id"], 2);
            codex.inner.lock().await.turns.interrupt_phone_turn(
                &json!({"threadId":"chat","turnId":"live"}));
            loop {
                match ws.next().await {
                    None | Some(Err(_)) | Some(Ok(Message::Close(_))) => break,
                    _ => continue,
                }
            }
        };
        let result = timeout(Duration::from_secs(3), async {
            tokio::join!(codex.run_phone_call(&params), cancel).0
        }).await.unwrap();
        assert!(result.is_none());
        assert!(codex.run_phone_call(&params).await.is_none());

        // A new native turn may use a new connection; the old turn cannot replay.
        {
            let mut session = codex.inner.lock().await;
            session.turns.event("turn/completed", &json!({"threadId":"chat","turn":{"id":"live"}}));
            session.turns.event("turn/started", &json!({"threadId":"chat","turn":{"id":"next"}}));
        }
        assert!(codex.run_phone_call(&params).await.is_none());
        let grant: Value = ticket().header("x-agclio-host-control", &secret).send()
            .await.unwrap().json().await.unwrap();
        let mut req = format!("ws://{addr}/api/local/phone/ws").into_client_request().unwrap();
        req.headers_mut().insert("x-agclio-phone-ticket", grant["ticket"].as_str().unwrap().parse().unwrap());
        let (mut ws, _) = client_async(req, TcpStream::connect(addr).await.unwrap()).await.unwrap();
        ws.send(Message::Text(r#"[{"name":"android_screenshot"}]"#.into())).await.unwrap();
        codex.register_phone_tools(&mut start).await;
        params["turnId"] = json!("next");
        let mismatch = async {
            let _ = ws.next().await.unwrap().unwrap();
            ws.send(Message::Text(r#"{"id":2,"content":[]}"#.into()))
                .await
                .unwrap();
        };
        let result = timeout(Duration::from_secs(3), async {
            tokio::join!(codex.run_phone_call(&params), mismatch).0
        })
        .await
        .unwrap();
        assert!(result.is_none());
        assert!(codex.run_phone_call(&params).await.is_none());
        server.abort();
    }

    #[test]
    fn preserves_other_tools_and_avoids_duplicates() {
        let mut params = json!({"dynamicTools":[{"name":"other"}]});
        let catalog = json!([{"name":"android_get_status","description":"Status","inputSchema":{"type":"object"}}]);
        append_tools(&mut params, catalog.clone());
        append_tools(&mut params, catalog);
        assert_eq!(params["dynamicTools"].as_array().unwrap().len(), 2);
        assert_eq!(params["dynamicTools"][1]["type"], "function");
    }

    #[test]
    fn returns_images_text_and_failures() {
        let image = json!({"type":"inputImage","imageUrl":"data:image/jpeg;base64,AA=="});
        let text = json!({"type":"text","text":"stopped"});
        let result = dynamic_result(json!({"content":[image,text]})).unwrap();
        assert_eq!(
            result["contentItems"][0]["imageUrl"],
            "data:image/jpeg;base64,AA=="
        );
        assert_eq!(result["contentItems"][1]["text"], "stopped");
        assert_eq!(
            dynamic_result(json!({"content":[text],"isError":true})).unwrap()["success"],
            false
        );
        assert!(dynamic_result(json!({"content":[]})).is_none());
    }
}
