//! Claude Agent SDK in-process MCP over the existing native stream-json control channel.
//! Session-scoped Video Studio shares the native server set with SDK device tools.
use super::{control, Host, Instance, Stream, MAX_PENDING, Value, json, watch, Duration};
use crate::session_runtime::{
    host_requests::{DeviceCapability, HostRequests, phone_mcp_result, BROWSER_DISCOVERY, PhoneDiscoveryRequest, phone_catalog_with_discovery, browser_catalog_with_discovery, device_discovery_instructions, resolve_device_request},
    store::SessionStore,
    types::{ProviderId, SessionKey},
};
use std::{collections::{BTreeMap, BTreeSet}, sync::{Mutex, OnceLock, atomic::{AtomicBool, Ordering}}};

#[derive(Default)]
pub(super) struct Activity {
    written: BTreeSet<String>,
    active: Option<(String, watch::Sender<bool>)>,
}

impl Activity {
    fn revoke(&mut self) {
        if let Some((_, cancel)) = self.active.take() { cancel.send_replace(true); }
    }

    fn refresh(&mut self, selected: Option<&str>) {
        let selected = selected.filter(|id| self.written.contains(*id));
        if self.active.as_ref().map(|(id,_)|id.as_str()) == selected { return; }
        self.revoke();
        if let Some(id) = selected {
            self.active = Some((id.into(), watch::channel(false).0));
        }
    }

    fn finish(&mut self, id: &str) {
        self.written.remove(id);
        if self.active.as_ref().is_some_and(|(active,_)| active == id) { self.revoke(); }
    }

    pub(super) fn clear(&mut self) { self.revoke(); self.written.clear(); }

    fn lease(&self) -> Option<(String, watch::Receiver<bool>)> {
        self.active.as_ref().map(|(turn, stop)| (turn.clone(),stop.subscribe()))
    }
}

impl Stream {
    fn phone_selected(&self) -> Option<String> {
        if !self.initialized || !self.live || self.anonymous != 0 || self.ambiguous_result_prompt { return None; }
        if self.saw_lifecycle {
            self.result_prompt.as_ref().filter(|id| self.open_prompts.contains(id)).cloned()
        } else {
            self.open_prompts.front().cloned()
        }
    }

    pub(super) fn phone_written(&mut self, frame: &Value) {
        if let Some(id) = frame["uuid"].as_str().filter(|id| self.open_prompts.iter().any(|p| p == id)) {
            self.phone_activity.written.insert(id.to_owned());
            let selected = self.phone_selected();
            self.phone_activity.refresh(selected.as_deref());
        }
    }

    pub(super) fn refresh_phone_activity(&mut self, event: &Value) {
        if event["type"] == "result" || event["type"] == "command_lifecycle" ||
            (event["type"] == "system" && matches!(event["subtype"].as_str(),Some("command_lifecycle"|"init"))) {
            // Only native admitted prompt IDs survive; canceled/completed IDs
            // cannot regain the device lease on a later result/started event.
            let retained: Vec<_> = self.phone_activity.written.iter()
                .filter(|id| !self.open_prompts.contains(id))
                .cloned().collect();
            for id in retained { self.phone_activity.finish(&id); }
            if let Some(id) = event["_agclioTeamReceipt"]["turnId"].as_str() {
                self.phone_activity.finish(id);
            }
            let selected = self.phone_selected();
            self.phone_activity.refresh(selected.as_deref());
        }
    }

    pub(super) fn interrupt_phone_activity(&mut self) {
        let selected = self.phone_selected().or_else(|| self.phone_activity.active.as_ref().map(|(id,_)|id.clone()));
        if let Some(id) = selected { self.phone_activity.finish(&id); }
        else { self.phone_activity.clear(); }
        self.phone_activity.revoke();
    }
}

#[derive(Clone)]
struct Owner {
    broker: HostRequests,
    store: SessionStore,
    key: SessionKey,
    runtime: String,
    generation: u64,
}

impl Owner {
    fn device_tools(&self) -> Vec<(DeviceCapability, String, Value)> {
        device_catalog_tools(Some(phone_catalog_with_discovery(self.broker.phone_catalog_now(&self.key.profile))),
            Some(browser_catalog_with_discovery(self.broker.device_catalog_now(DeviceCapability::Browser, &self.key.profile))))
    }

    fn device_instructions(&self) -> String {
        device_discovery_instructions(self.broker.phone_catalog_now(&self.key.profile).is_some())
    }

    fn is_current(&self) -> bool {
        self.store.inspect_snapshot(&self.key, |s| {
            let owner = &s.native_ext["claudeOwner"];
            owner["runtimeId"].as_str() == Some(self.runtime.as_str()) &&
                owner["generation"].as_u64() == Some(self.generation)
        }).unwrap_or(false)
    }
}

#[derive(Default)]
pub(super) struct State {
    // The original process-local MCP settings must survive SDK registration.
    launch_servers: OnceLock<Option<serde_json::Map<String, Value>>>,
    registration: tokio::sync::Mutex<()>,
    attempted: AtomicBool,
    video: OnceLock<Option<Value>>,
    registered: AtomicBool,
    name: OnceLock<String>,
    owner: Mutex<Option<Owner>>,
    pending: Mutex<BTreeMap<String, watch::Sender<bool>>>,
}

impl State {
    pub(super) fn set_launch_mcp(&self, config: Option<&Value>, disallowed: &[String]) {
        if disallowed.iter().any(|tool| tool == "*") { return; }
        let base = match config {
            None => Some(serde_json::Map::new()),
            Some(v) if v.is_null() => Some(serde_json::Map::new()),
            Some(v) => v.get("mcpServers").unwrap_or(v).as_object().cloned(),
        };
        let _ = self.launch_servers.set(base);
    }
    fn owner(&self) -> Option<Owner> {
        self.owner.lock().unwrap_or_else(|e|e.into_inner()).clone()
    }
}

impl Host {
    pub(crate) fn attach_phone_broker(&self, broker: HostRequests) {
        if broker.has_android_binding() { let _ = self.phone_broker.set(broker); }
    }

    pub(crate) async fn prepare_phone_for(&self, key: &SessionKey, generation: Option<u64>, store: &SessionStore) {
        let (Some(broker), Some(generation)) = (self.phone_broker.get(), generation) else { return; };
        let Some(instance) = self.instance(&key.conversation_id, generation).await else { return; };
        let Some(runtime) = instance.runtime_id.clone() else { return; };
        let owner = Owner { broker: broker.clone(), store: store.clone(), key: key.clone(), runtime, generation };
        if key.provider != ProviderId::Claude || !owner.is_current() || *instance.stop.borrow() { return; }
        let device = !owner.device_tools().is_empty();
        if !device && (broker.video().is_none() || instance.phone.video.get().is_some()) { return; }
        let Some(mut servers) = instance.phone.launch_servers.get().and_then(|v| v.clone()) else { return; };
        if instance.phone.registered.load(Ordering::Acquire) { return; }
        let _registration = instance.phone.registration.lock().await;
        if instance.phone.registered.load(Ordering::Acquire) || !owner.is_current() || *instance.stop.borrow() ||
            instance.stream.lock().await.pending_turns() != 0 { return; }
        if instance.phone.attempted.load(Ordering::Acquire) {
            // A timed-out set_servers may have succeeded on the native side.
            // Observe its original SDK registration on the next actual prompt;
            // never replay the full server set over live user configuration.
            let Some(name) = instance.phone.name.get() else { return; };
            let status = control::session_request(&instance,json!({"subtype":"mcp_status"}),Duration::from_secs(3)).await;
            if status.as_ref().is_ok_and(|receipt| sdk_server_connected(receipt,name)) &&
                owner.is_current() && !*instance.stop.borrow() &&
                instance.stream.lock().await.pending_turns() == 0 {
                *instance.phone.owner.lock().unwrap_or_else(|e|e.into_inner()) = Some(owner);
                instance.phone.registered.store(true, Ordering::Release);
            }
            return;
        }
        let video_name = crate::services::video_transport::NAME;
        let mut adding_video = false;
        if instance.phone.video.get().is_none() {
            let video = match broker.video() {
                Some(endpoint) if !servers.iter().any(|(key, row)|
                    key.eq_ignore_ascii_case(video_name) || row["url"] == endpoint.url
                ) => session_video(&instance, endpoint).await,
                _ => None,
            };
            if !owner.is_current() || *instance.stop.borrow() || instance.stream.lock().await.pending_turns() != 0 {
                return;
            }
            adding_video = video.is_some();
            let _ = instance.phone.video.set(video);
        }
        if let Some(Some(config)) = instance.phone.video.get() {
            servers.insert(video_name.into(), config.clone());
        }
        if !device && !adding_video { return; }
        let mut name = "agclio-phone-native".to_owned();
        while servers.contains_key(&name) { name.push_str("-local"); }
        // Claude SDK native MCP server. When the CLI sends mcp_message we
        // answer the JSON-RPC request on its own stream-json control pipe.
        if device {
            servers.insert(name.clone(),json!({"type":"sdk","name":name}));
            let _ = instance.phone.name.set(name.clone());
            *instance.phone.owner.lock().unwrap_or_else(|e|e.into_inner()) = Some(owner);
            instance.phone.attempted.store(true, Ordering::Release);
        }
        let result = control::session_request(&instance,json!({"subtype":"mcp_set_servers","servers":servers}),Duration::from_secs(3)).await;
        if adding_video && !result.as_ref().is_ok_and(|r| r["subtype"] == "success"
            && r["response"]["added"].as_array().is_some_and(|rows|rows.iter().any(|v|v == video_name))
            && r["response"]["errors"].get(video_name).is_none()) {
            eprintln!("[claude] Video MCP registration not confirmed");
        }
        if !device { return; }
        let acknowledged = result.as_ref().is_ok_and(|r| r["subtype"]=="success" &&
            r["response"]["added"].as_array().is_some_and(|items|items.iter().any(|v|v.as_str()==Some(name.as_str()))) &&
            r["response"]["errors"].get(name.as_str()).is_none());
        if acknowledged {
            instance.phone.registered.store(true, Ordering::Release);
        }
        // Keep the verified owner for read-only schema discovery even if the
        // native acknowledgment is late. tools/call remains blocked until a
        // positive set_servers or exact connected SDK mcp_status receipt.
    }
}

fn sdk_server_connected(receipt: &Value, name: &str) -> bool {
    if receipt["subtype"] != "success" { return false; }
    let Some(rows) = receipt["response"]["mcpServers"].as_array() else { return false; };
    let mut named = rows.iter().filter(|row| row["name"].as_str() == Some(name));
    named.next().is_some_and(|row| row["source"] == "sdk" && row["status"] == "connected")
        && named.next().is_none()
}

// Respect native/project-owned MCP definitions, including disabled rows.
async fn session_video(instance: &Instance, endpoint: &crate::services::video_transport::VideoMcp) -> Option<Value> {
    let status = control::session_request(instance, json!({"subtype":"mcp_status"}), Duration::from_secs(3)).await.ok()?;
    let rows = status["response"]["mcpServers"].as_array()?;
    if rows.iter().any(|row| row["name"] == crate::services::video_transport::NAME
        || row["config"]["url"] == endpoint.url) { return None; }
    endpoint.transport(&Value::Null, ProviderId::Claude)
}

fn rpc_response(id: &Value, result: Value) -> Value { json!({"jsonrpc":"2.0","id":id,"result":result}) }
fn rpc_error(id: &Value, code: i32, message: &str) -> Value { json!({"jsonrpc":"2.0","id":id,"error":{"code":code,"message":message}}) }
fn unavailable() -> Value { json!({"isError":true,"content":[{"type":"text","text":"Device operation unavailable or outcome unconfirmed. Do not replay."}]}) }
fn catalog_tools(catalog: Option<Value>) -> Vec<Value> {
    catalog.and_then(|v|v.as_array().cloned()).unwrap_or_default().into_iter()
        .filter(|s|s["name"].as_str().is_some_and(|n|!n.is_empty()) && s["inputSchema"].is_object())
        .map(|s| json!({"name":s["name"],"description":s["description"].as_str().unwrap_or(""),"inputSchema":s["inputSchema"]}))
        .collect()
}

fn device_catalog_tools(phone: Option<Value>, browser: Option<Value>) -> Vec<(DeviceCapability, String, Value)> {
    let mut routes = Vec::new();
    let mut counts = BTreeMap::<String, usize>::new();
    for (capability, catalog) in [(DeviceCapability::Phone, phone), (DeviceCapability::Browser, browser)] {
        for mut spec in catalog_tools(catalog) {
            let raw = spec["name"].as_str().unwrap_or_default().to_owned();
            let name = if capability == DeviceCapability::Browser && raw != BROWSER_DISCOVERY { format!("agclio_browser_{raw}") } else { raw.clone() };
            *counts.entry(name.clone()).or_default() += 1;
            spec["name"] = json!(name);
            routes.push((capability, raw, spec));
        }
    }
    // The SDK exposes these aliases under its existing native server name. Only exact advertised routes execute.
    routes.retain(|(_, _, spec)| spec["name"].as_str().and_then(|name|counts.get(name)) == Some(&1));
    routes
}

impl Instance {
    pub(super) async fn intercept_phone_control(&self, frame: &Value) -> bool {
        let Some(name) = self.phone.name.get() else { return false; };
        let Some(id) = frame["request_id"].as_str().filter(|id|!id.is_empty()&&id.len()<=512) else { return false; };
        if frame["type"] == "control_cancel_request" {
            let cancel = self.phone.pending.lock().unwrap_or_else(|e|e.into_inner()).remove(id);
            if let Some(cancel) = cancel {
                cancel.send_replace(true);
                self.stream.lock().await.pending.remove(id);
                return true;
            }
            return false;
        }
        if frame["type"] != "control_request" || frame["request"]["subtype"] != "mcp_message" ||
            frame["request"]["server_name"].as_str() != Some(name.as_str()) { return false; }
        {
            // Own SDK request IDs without publishing them as user approval
            // cards or retaining credentials/tool inputs in UI replay.
            let mut stream = self.stream.lock().await;
            if !stream.live || stream.pending.len()>=MAX_PENDING ||
                stream.seen_requests.len()>=16384 || !stream.seen_requests.insert(id.to_owned()) { return true; }
            stream.pending.insert(id.to_owned());
        }
        let (cancel, cancelled) = watch::channel(false);
        self.phone.pending.lock().unwrap_or_else(|e|e.into_inner()).insert(id.to_owned(),cancel);
        let instance = self.clone();
        let id = id.to_owned();
        let message = frame["request"]["message"].clone();
        tokio::spawn(async move {
            let mut stopped = instance.stop.subscribe();
            let mut cancelled = cancelled;
            let result = tokio::select! {
                biased;
                _ = stopped.wait_for(|s|*s) => None,
                _ = cancelled.wait_for(|s|*s) => None,
                result = instance.phone_rpc(&message) => Some(result),
            };
            if let Some(result) = result {
                // Instance::send checks the exact pending native request before
                // sending. A cancel racing with this response cannot execute it twice.
                let _ = instance.send(json!({"type":"control_response","response":{
                    "subtype":"success","request_id":id,"response":{"mcp_response":result}
                }})).await;
            }
            instance.phone.pending.lock().unwrap_or_else(|e|e.into_inner()).remove(&id);
            instance.stream.lock().await.pending.remove(&id);
        });
        true
    }

    async fn phone_rpc(&self, request: &Value) -> Value {
        let id = &request["id"];
        if request["jsonrpc"] != "2.0" { return rpc_error(id,-32600,"Invalid MCP request"); }
        let owner = self.phone.owner();
        match request["method"].as_str() {
            Some("initialize") => rpc_response(id,json!({"protocolVersion":crate::services::mcp_protocol::negotiate_phone_mcp_version(request),
                "capabilities":{"tools":{}},"serverInfo":{"name":"agclio-phone-native","version":"1"},"instructions":owner.as_ref().filter(|o|o.is_current()).map(Owner::device_instructions).unwrap_or_default()})),
            Some("notifications/initialized"|"notifications/cancelled"|"ping") => rpc_response(id,json!({})),
            Some("tools/list") => {
                let tools: Vec<Value> = owner.filter(Owner::is_current).map(|o|o.device_tools().into_iter().map(|(_,_,spec)|spec).collect()).unwrap_or_default();
                rpc_response(id,json!({"tools":tools}))
            }
            Some("tools/call") => {
                let (Some(owner), Some(tool)) = (owner.filter(Owner::is_current),
                    request["params"]["name"].as_str()) else {
                    return rpc_response(id, unavailable());
                };
                if !self.phone.registered.load(Ordering::Acquire) { return rpc_response(id,unavailable()); }
                let Some((capability, raw_tool, _)) = owner.device_tools().into_iter().find(|(_,_,spec)|spec["name"].as_str()==Some(tool)) else {
                    return rpc_response(id,unavailable());
                };
                let args = match &request["params"]["arguments"] { Value::Null => serde_json::Map::new(), Value::Object(args) => args.clone(), _ => return rpc_error(id,-32602,"Invalid arguments") };
                let Some((turn, mut lease)) = self.stream.lock().await.phone_activity.lease() else { return rpc_response(id,unavailable()); };
                if *self.stop.borrow() || *lease.borrow() || owner.generation != self.generation { return rpc_response(id,unavailable()); }
                let native_generation = owner.generation.to_string();
                let action = resolve_device_request(capability,
                    || owner.broker.device_catalog_now(capability, &owner.key.profile), &raw_tool, Value::Object(args));
                let result = match action {
                    Some(PhoneDiscoveryRequest::Reply(reply)) => Some(reply),
                    Some(PhoneDiscoveryRequest::Call(tool, arguments)) => tokio::select! {
                        biased;
                        _ = lease.wait_for(|s|*s) => None,
                        response = owner.broker.device_call_owned(capability,&owner.key,&owner.runtime,&native_generation,&turn,&tool,arguments) => response,
                    },
                    None => None,
                };
                if *lease.borrow() || *self.stop.borrow() || !owner.is_current() { return rpc_response(id,unavailable()); }
                rpc_response(id,result.and_then(phone_mcp_result).unwrap_or_else(unavailable))
            }
            Some("resources/list") => rpc_response(id,json!({"resources":[]})),
            Some("prompts/list") => rpc_response(id,json!({"prompts":[]})),
            _ => rpc_error(id,-32601,"Unsupported MCP method"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn real_written_turn_receipt_controls_device_lifetime() {
        let mut activity = Activity::default();
        activity.refresh(Some("queued"));
        assert!(activity.lease().is_none());
        activity.written.insert("one".into());
        activity.refresh(Some("one"));
        let (id, cancel) = activity.lease().unwrap();
        assert_eq!(id,"one");
        activity.finish("one");
        assert!(*cancel.borrow());
        activity.refresh(Some("one"));
        assert!(activity.lease().is_none());
        activity.written.insert("two".into());
        activity.refresh(Some("two"));
        assert_eq!(activity.lease().unwrap().0,"two");
        activity.clear();
        assert!(activity.lease().is_none());
    }

    #[test]
    fn tools_list_uses_native_mcp_input_schema_not_codex_wrapping() {
        let list = catalog_tools(Some(json!([{"name":"android_get_status","description":"Status","inputSchema":{"type":"object"},"deferLoading":false},{"name":"bad"}])));
        assert_eq!(list,vec![json!({"name":"android_get_status","description":"Status","inputSchema":{"type":"object"}})]);
    }
    #[test]
    fn uncertain_sdk_registration_requires_exact_connected_native_sdk_receipt() {
        let name = "agclio-phone-native";
        let row = json!({"name":name,"source":"sdk","status":"connected"});
        let status = |rows| json!({"subtype":"success","response":{"mcpServers":rows}});
        assert!(sdk_server_connected(&status(json!([row.clone()])), name));
        for bad in [
            json!({"name":name,"source":"user","status":"connected"}),
            json!({"name":name,"status":"connected","config":{"type":"sdk"}}),
            json!({"name":name,"source":"sdk","status":"failed"}),
            json!({"name":"other","source":"sdk","status":"connected"}),
        ] {
            assert!(!sdk_server_connected(&status(json!([bad])), name));
        }
        assert!(!sdk_server_connected(&status(json!([row.clone(),row])),name));
        assert!(!sdk_server_connected(&json!({"subtype":"error","response":{"mcpServers":[]}}),name));
    }

    #[test]
    fn canonical_browser_discovery_name_does_not_get_a_second_prefix() {
        let spec = crate::session_runtime::host_requests::browser_discovery_spec();
        let routes = device_catalog_tools(None, Some(json!([spec])));
        assert_eq!(routes[0].0, DeviceCapability::Browser);
        assert_eq!(routes[0].1, "agclio_browser_discover");
        assert_eq!(routes[0].2["name"], "agclio_browser_discover");
    }

    #[test]
    fn independently_advertised_browser_tools_keep_raw_owner_route_and_phone_names() {
        let phone = json!([{"name":"android_get_status","inputSchema":{"type":"object"}}]);
        let browser = json!([
            {"name":"web_preview_status","description":"Browser","inputSchema":{"type":"object"}},
            {"name":"dev_web_preview_status","inputSchema":{"type":"object"}},
            {"name":"invalid"}
        ]);
        let list = device_catalog_tools(Some(phone.clone()), Some(browser.clone()));
        assert_eq!(list.len(),3);
        assert_eq!(list[0].0, DeviceCapability::Phone);
        assert_eq!(list[0].1, "android_get_status");
        assert_eq!(list[0].2["name"], "android_get_status");
        assert_eq!(list[1].0, DeviceCapability::Browser);
        assert_eq!(list[1].1, "web_preview_status");
        assert_eq!(list[1].2["name"], "agclio_browser_web_preview_status");
        assert_eq!(list[2].1, "dev_web_preview_status");
        assert_eq!(list[2].2["name"], "agclio_browser_dev_web_preview_status");
        let only_browser = device_catalog_tools(None, Some(browser));
        assert_eq!(only_browser.len(),2);
        assert!(only_browser.iter().all(|r| r.0 == DeviceCapability::Browser));
        let collision = device_catalog_tools(Some(json!([{"name":"agclio_browser_web_preview_status","inputSchema":{"type":"object"}}])),
            Some(json!([{"name":"web_preview_status","inputSchema":{"type":"object"}}])));
        assert!(collision.is_empty());
    }

}
