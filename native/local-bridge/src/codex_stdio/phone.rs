//! Local Codex dynamic tools. Only native server requests can dispatch a phone action.
use super::{json, timeout, Codex, Duration, Value};
use crate::session_runtime::{
    host_requests::{HostRequest, HostRequests},
    types::ProviderId,
};

pub(super) struct PhoneHost {
    runtime: String,
    broker: HostRequests,
}

impl Codex {
    pub(crate) fn attach_phone_host(&self, runtime: &str, broker: &HostRequests) {
        if broker.has_android_binding() && self.execution_id().is_some()
            && self.binding.shared_server_url.is_none()
        {
            let _ = self.phone.set(PhoneHost { runtime: runtime.into(), broker: broker.clone() });
        }
    }

    async fn phone_request(&self, thread: Option<&str>, intent: Value) -> Option<Value> {
        let host = self.phone.get()?;
        host.broker.request(HostRequest {
            provider: ProviderId::Codex,
            runtime_id: Some(host.runtime.clone()),
            profile: self.profile().into(),
            conversation_id: thread.map(str::to_owned),
            kind: "androidPhone".into(),
            intent,
        }).await.ok()
    }

    pub(crate) async fn register_phone_tools(&self, params: &mut Value) {
        // Discovery is optional. A slow/unavailable device must not prevent thread creation.
        let request = self.phone_request(None, json!({"generation":self.generation}));
        if let Ok(Some(mut catalog)) = timeout(Duration::from_secs(2), request).await {
            append_tools(params, catalog["tools"].take());
        }
    }

    async fn run_phone_call(&self, p: &Value) -> Option<Value> {
        let thread = p["threadId"].as_str()?;
        let turn = p["turnId"].as_str()?;
        let tool = p["tool"].as_str()?;
        if !p["namespace"].is_null() || !tool.starts_with("android_")
            || !p["arguments"].is_object() || !self.is_running_fast()
        {
            return None;
        }
        {
            let session = self.inner.lock().await;
            if !session.subscribed.contains(thread)
                || !session.turns.owns_phone_turn(thread, turn)
            {
                return None;
            }
        }
        let result = self.phone_request(Some(thread), json!({
            "generation":self.generation, "turnId":turn, "tool":tool, "args":p["arguments"]
        })).await?;
        dynamic_result(&result)
    }

    pub(super) async fn handle_phone_call(&self, frame: Value) {
        let start = std::time::Instant::now();
        let result = self.run_phone_call(&frame["params"]).await.unwrap_or_else(|| json!({
            "success":false, "contentItems":[{"type":"inputText",
                "text":"Phone tool unavailable or outcome unconfirmed. Stop and do not replay."}]
        }));
        let sent = self.write(&json!({"id":frame["id"], "result":result})).await.is_ok();
        eprintln!("[AndroidPhoneHost] roundTripMs={} sent={sent}", start.elapsed().as_millis());
    }
}

fn append_tools(params: &mut Value, catalog: Value) {
    let Value::Array(entries) = catalog else { return };
    if entries.is_empty() || !params.is_object() { return; }
    if params["dynamicTools"].is_null() { params["dynamicTools"] = json!([]); }
    let Some(tools) = params["dynamicTools"].as_array_mut() else { return };
    for mut spec in entries {
        if !spec["name"].as_str().is_some_and(|s| s.starts_with("android_"))
            || tools.iter().any(|t| t["name"] == spec["name"]) { continue; }
        spec["type"] = json!("function");
        spec["deferLoading"] = json!(false);
        tools.push(spec);
    }
}

fn dynamic_result(result: &Value) -> Option<Value> {
    let mut items = Vec::new();
    for part in result["content"].as_array()? {
        items.push(match part["type"].as_str()? {
            "text" => json!({"type":"inputText","text":part["text"].as_str()?}),
            "image" => json!({"type":"inputImage","imageUrl":format!("data:{};base64,{}",
                part["mimeType"].as_str()?, part["data"].as_str()?)}),
            _ => return None,
        });
    }
    if items.is_empty() { return None; }
    Some(json!({"success":result["isError"] != true, "contentItems":items}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn only_the_live_turn_reaches_the_private_host() {
        use crate::session_runtime::host_requests::Receipt;
        let mut codex = super::super::subscription_tests::test_codex();
        std::sync::Arc::get_mut(&mut codex.binding).unwrap().execution_id = Some("local".into());
        let host = HostRequests::new_android("a".repeat(64), "host".into()).unwrap();
        codex.attach_phone_host("runtime", &host);
        let mut params = json!({"threadId":"chat","turnId":"other","tool":"android_get_status","arguments":{}});
        {
            let mut session = codex.inner.lock().await;
            session.subscribed.insert("chat".into());
            session.turns.admit(1, &params);
            session.turns.reply(1, &json!({"result":{"turn":{"id":"live"}}}));
        }
        assert!(codex.run_phone_call(&params).await.is_none());
        assert!(!host.has_pending_work());
        params["turnId"] = json!("live");
        let serve = async {
            let item = host.next().await.unwrap();
            let req = &item["request"];
            assert_eq!(req["runtimeId"], "runtime");
            assert_eq!(req["conversationId"], "chat");
            assert_eq!(req["intent"]["generation"], codex.generation());
            assert!(host.complete(Receipt {
                request_id: item["requestId"].as_u64().unwrap(),
                success: true, error: None,
                result: json!({"runtimeId":"runtime","content":[{"type":"text","text":"ready"}]}),
            }));
        };
        let reply = timeout(Duration::from_secs(2), async {
            tokio::join!(codex.run_phone_call(&params), serve).0
        }).await.unwrap().unwrap();
        assert_eq!(reply["contentItems"][0]["text"], "ready");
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
        let image = json!({"type":"image","mimeType":"image/jpeg","data":"AA=="});
        let text = json!({"type":"text","text":"stopped"});
        let result = dynamic_result(&json!({"content":[image,text]})).unwrap();
        assert_eq!(result["contentItems"][0]["imageUrl"], "data:image/jpeg;base64,AA==");
        assert_eq!(result["contentItems"][1]["text"], "stopped");
        assert_eq!(dynamic_result(&json!({"content":[text],"isError":true})).unwrap()["success"], false);
        assert!(dynamic_result(&json!({"content":[]})).is_none());
    }
}
