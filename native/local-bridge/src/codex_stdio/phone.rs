//! Local Codex device tools. Native server requests own phone and browser actions.
use super::{Codex, Duration, Value, json, timeout};
use crate::session_runtime::{
    host_requests::{DeviceCapability, HostRequest, HostRequests, PHONE_DISCOVERY as DISCOVERY, phone_discovery_spec, resolve_phone_discovery, PhoneDiscoveryRequest, BROWSER_DISCOVERY, browser_discovery_spec, resolve_browser_discovery},
    store::SessionStore,
    types::{ProviderId, SessionKey},
};

use std::{collections::{HashMap, HashSet}, sync::Mutex};

const BROWSER_PREFIX: &str = "agclio_browser_";
const PHONE_NAMESPACE: &str = "agclio_android";

pub(super) struct PhoneHost {
    pub(super) runtime: String,
    pub(super) broker: HostRequests,
    pub(super) owners: SessionStore,
    pub(super) extension_threads: Mutex<HashMap<String,bool>>,
    browser_tools: Mutex<HashMap<String, HashSet<String>>>,
    phone_discoveries: Mutex<HashMap<String, bool>>,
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
                browser_tools: Default::default(),
                phone_discoveries: Default::default(),
                extension_threads: Default::default(),
            });
        }
    }

    pub(super) fn phone_session_owned(&self, thread: &str) -> bool {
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

    async fn device_request(&self, capability: DeviceCapability, thread: &str, intent: Value) -> Option<Value> {
        let host = self.phone.get()?;
        host.broker
            .device_call(capability, HostRequest {
                provider: ProviderId::Codex,
                runtime_id: Some(host.runtime.clone()),
                profile: self.profile().into(),
                conversation_id: Some(thread.to_owned()),
                kind: capability.kind().into(),
                intent,
            })
            .await
    }

    /// One small native entry is independent of accessibility readiness. A
    /// model discovers the currently advertised schemas only when it needs them.
    pub(crate) fn register_phone_tools(&self, params: &mut Value) -> (bool, bool) {
        let Some(host) = self.phone.get() else { return (false, false); };
        let discover = append_tools(params, json!([phone_discovery_spec()])).contains(DISCOVERY);
        let direct = discover && host.broker.phone_catalog_now(self.profile()).and_then(phone_namespace)
            .is_some_and(|namespace| {
                let Some(tools) = params["dynamicTools"].as_array_mut() else { return false; };
                if tools.iter().any(|tool| tool["name"] == PHONE_NAMESPACE || tool["namespace"] == PHONE_NAMESPACE) {
                    return false;
                }
                tools.push(namespace);
                true
            });
        (discover, direct)
    }

    pub(crate) fn remember_phone_discovery(&self, thread: &str, registration: (bool, bool)) {
        if let Some(host) = self.phone.get().filter(|_| registration.0) {
            host.phone_discoveries.lock().unwrap_or_else(|e| e.into_inner()).insert(thread.into(), registration.1);
        }
    }

    async fn ensure_phone_discovery(&self, thread: &str) -> Option<bool> {
        let host = self.phone.get()?;
        if let Some(direct) = host.phone_discoveries.lock().unwrap_or_else(|e| e.into_inner()).get(thread).copied() {
            return Some(direct);
        }
        let key = SessionKey::validated(self.profile(), ProviderId::Codex, thread).ok()?;
        let path = host.owners.inspect_snapshot(&key, |snapshot| {
            let native = &snapshot.native_ext["thread"];
            (native["id"].as_str() == Some(thread)).then(|| native["path"].as_str().map(str::to_owned)).flatten()
        })??;
        let paths = self.rollout_paths()?;
        let owner = thread.to_owned();
        let saved = tokio::task::spawn_blocking(move || paths.read_dynamic_tools(std::path::Path::new(&path), &owner))
            .await.ok()?.ok()??;
        let mut expected = json!({});
        let (discover, direct) = self.register_phone_tools(&mut expected);
        if !discover || !self.phone_session_owned(thread)
            || !saved.iter().any(|spec| same_browser_spec(spec, &expected["dynamicTools"][0])) { return None; }
        let direct = direct && saved.iter().any(|spec| same_phone_namespace(spec, &expected["dynamicTools"][1]));
        // If the current catalog was absent at resume, don't cache a negative
        // direct-registration result. The discovery tool remains usable now;
        // a later direct call can recover its genuine saved namespace.
        if direct || host.broker.phone_catalog_now(self.profile()).is_some() {
            self.remember_phone_discovery(thread, (true, direct));
        }
        Some(direct)
    }

    /// A newly created native thread may advertise owner-routed browser tools.
    /// The browser catalog is observed independently of Android accessibility.
    pub(crate) fn register_browser_tools(&self, params: &mut Value) -> HashSet<String> {
        let Some(host) = self.phone.get() else { return HashSet::new() };
        // The browser socket can connect after native thread/start. Register the
        // one stable discovery schema now, and keep pre-existing direct registrations
        // only when their actual catalog is available.
        let mut owned = append_tools(params, json!([browser_discovery_spec()]));
        let Some(Value::Array(mut catalog)) = host.broker.device_catalog_now(DeviceCapability::Browser, self.profile()) else {
            return owned;
        };
        for spec in &mut catalog {
            if let Some(name) = spec["name"].as_str().filter(|v| !v.is_empty()) {
                let alias = format!("{BROWSER_PREFIX}{name}");
                if params["dynamicTools"].as_array().is_some_and(|tools| tools.iter().any(|v| v["name"].as_str() == Some(alias.as_str()))) {
                    continue;
                }
                spec["name"] = json!(alias);
                if append_tools(params, json!([spec])).contains(&alias) {
                    owned.insert(alias);
                }
            }
        }
        owned
    }

    pub(crate) fn remember_browser_tools(&self, thread: &str, names: HashSet<String>) {
        if let Some(host) = self.phone.get().filter(|_| !names.is_empty()) {
            host.browser_tools.lock().unwrap_or_else(|e| e.into_inner()).insert(thread.into(), names);
        }
    }

    pub(super) fn retire_browser_tools(&self, thread: &str) {
        if let Some(host) = self.phone.get() {
            host.browser_tools.lock().unwrap_or_else(|e| e.into_inner()).remove(thread);
            host.extension_threads.lock().unwrap_or_else(|e| e.into_inner()).remove(thread);
            host.phone_discoveries.lock().unwrap_or_else(|e| e.into_inner()).remove(thread);
        }
    }

    fn device_route<'a>(&self, thread: &str, tool: &'a str) -> Option<(DeviceCapability, &'a str)> {
        let Some(raw) = tool.strip_prefix(BROWSER_PREFIX) else {
            return Some((DeviceCapability::Phone, tool));
        };
        let host = self.phone.get()?;
        let rows = host.browser_tools.lock().unwrap_or_else(|e| e.into_inner());
        rows.get(thread)?.contains(tool).then_some((DeviceCapability::Browser, raw))
    }

    async fn restore_browser_tools(&self, thread: &str) -> Option<()> {
        let host = self.phone.get()?;
        let key = SessionKey::validated(self.profile(), ProviderId::Codex, thread).ok()?;
        let path = host.owners.inspect_snapshot(&key, |snapshot| {
            let native = &snapshot.native_ext["thread"];
            (native["id"].as_str() == Some(thread)).then(|| native["path"].as_str().map(str::to_owned)).flatten()
        })??;
        let paths = self.rollout_paths()?;
        let owner = thread.to_owned();
        let saved = tokio::task::spawn_blocking(move || paths.read_dynamic_tools(std::path::Path::new(&path), &owner)).await.ok()?.ok()??;
        // Match the full app registration, including schema and description,
        // rather than recovering permission from a tool-name prefix.
        let mut expected = json!({});
        let current = self.register_browser_tools(&mut expected);
        let names: HashSet<_> = expected["dynamicTools"].as_array()?.iter()
            .filter(|spec| saved.iter().any(|registered| same_browser_spec(registered, spec)))
            .filter_map(|spec| spec["name"].as_str())
            .filter(|name| current.contains(*name))
            .map(str::to_owned).collect();
        if !self.phone_session_owned(thread) || names.is_empty() { return None; }
        self.remember_browser_tools(thread, names);
        Some(())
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
        let direct_namespace = p["namespace"].as_str() == Some(PHONE_NAMESPACE);
        if (!p["namespace"].is_null() && !direct_namespace) || !p["arguments"].is_object()
            || !self.is_running_fast() || !self.phone_session_owned(thread) {
            return None;
        }
        let mut stopped = self.stop_requested.subscribe();
        let mut lease = {
            let mut session = self.inner.lock().await;
            if !session.subscribed.contains(thread) { return None; }
            session.turns.phone_lease(thread, turn)?
        };
        if tool.starts_with(BROWSER_PREFIX) && self.device_route(thread, tool).is_none() {
            tokio::select! {
                biased;
                _ = stopped.wait_for(|stop| *stop) => return None,
                _ = lease.changed() => return None,
                restored = self.restore_browser_tools(thread) => restored?,
            }
        }
        if tool == DISCOVERY || direct_namespace {
            let direct = tokio::select! {
                biased;
                _ = stopped.wait_for(|stop| *stop) => return None,
                _ = lease.changed() => return None,
                registered = self.ensure_phone_discovery(thread) => registered?,
            };
            if direct_namespace && !direct { return None; }
        }
        let mut args = p["arguments"].clone();
        let mut discovery_result = None;
        let routed = if direct_namespace {
            Some((DeviceCapability::Phone, tool.to_owned()))
        } else if tool == DISCOVERY {
            let host = self.phone.get()?;
            match resolve_phone_discovery(|| host.broker.phone_catalog_now(self.profile()), &args)? {
                PhoneDiscoveryRequest::Reply(reply) => { discovery_result = Some(reply); None }
                PhoneDiscoveryRequest::Call(tool, input) => {
                    args = input;
                    Some((DeviceCapability::Phone, tool))
                }
            }
        } else {
            let (capability, name) = self.device_route(thread, tool)?;
            if capability == DeviceCapability::Browser && tool == BROWSER_DISCOVERY {
                let host = self.phone.get()?;
                match resolve_browser_discovery(host.broker.device_catalog_now(DeviceCapability::Browser, self.profile()), &args)? {
                    PhoneDiscoveryRequest::Reply(reply) => { discovery_result = Some(reply); None }
                    PhoneDiscoveryRequest::Call(tool, input) => {
                        args = input;
                        Some((DeviceCapability::Browser, tool))
                    }
                }
            } else { Some((capability, name.to_owned())) }
        };
        let result = if let Some((capability, tool)) = routed {
            let generation = match capability {
                DeviceCapability::Phone => json!(self.generation),
                DeviceCapability::Browser => json!(self.generation.to_string()),
            };
            tokio::select! {
                biased;
                _ = stopped.wait_for(|stop| *stop) => return None,
                _ = lease.changed() => return None,
                result = self.device_request(
                    capability,
                    thread,
                    json!({"generation":generation, "turnId":turn, "tool":tool, "args":args}),
                ) => result?,
            }
        } else { discovery_result? };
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
                "text":"Device tool unavailable or outcome unconfirmed. Stop and do not replay."}]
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

pub(super) fn same_browser_spec(saved: &Value, current: &Value) -> bool {
    // Modern Codex serializes a canonical function type; older versions use the
    // flat schema. Neither namespaced nor deferred tools use this callback path.
    (saved["type"].is_null() || saved["type"] == "function")
        && saved["namespace"].is_null()
        && saved["deferLoading"] != true
        && saved["exposeToContext"] != false
        && saved["name"] == current["name"]
        && saved["description"].is_string()
        && saved["description"] == current["description"]
        && saved["inputSchema"].is_object()
        && saved["inputSchema"] == current["inputSchema"]
        && saved["outputSchema"] == current["outputSchema"]
}

pub(super) fn append_tools(params: &mut Value, catalog: Value) -> HashSet<String> {
    let mut inserted = HashSet::new();
    let Value::Array(entries) = catalog else {
        return inserted;
    };
    if entries.is_empty() || !params.is_object() {
        return inserted;
    }
    if params["dynamicTools"].is_null() {
        params["dynamicTools"] = json!([]);
    }
    let Some(tools) = params["dynamicTools"].as_array_mut() else {
        return inserted;
    };
    for mut spec in entries {
        if !spec["name"].as_str().is_some_and(|s| !s.is_empty())
            || tools.iter().any(|t| t["name"] == spec["name"])
        {
            continue;
        }
        spec["type"] = json!("function");
        spec["deferLoading"] = json!(false);
        inserted.insert(spec["name"].as_str().unwrap_or_default().to_owned());
        tools.push(spec);
    }
    inserted
}

fn phone_namespace(catalog: Value) -> Option<Value> {
    let mut tools = catalog.as_array()?.clone();
    tools.retain(|spec| spec["name"].is_string() && spec["description"].is_string() && spec["inputSchema"].is_object());
    if tools.is_empty() { return None; }
    for spec in &mut tools {
        spec["type"] = json!("function");
        // Upstream supports deferred function tools *within* a namespace.
        // Flat deferred tools are rejected by thread/start.
        spec["deferLoading"] = json!(true);
    }
    Some(json!({"type":"namespace","name":PHONE_NAMESPACE,"description":"Android phone operation tools; discover their schemas as needed.","tools":tools}))
}

fn same_phone_namespace(saved: &Value, current: &Value) -> bool {
    saved["type"] == "namespace" && saved["name"] == PHONE_NAMESPACE && saved["description"] == current["description"]
        && saved["tools"].as_array().zip(current["tools"].as_array()).is_some_and(|(a,b)| {
            a.len()==b.len() && b.iter().all(|expected| a.iter().any(|actual|
                actual["name"]==expected["name"] && actual["description"]==expected["description"]
                && actual["inputSchema"]==expected["inputSchema"] && actual["outputSchema"]==expected["outputSchema"]
                && actual["deferLoading"]==true))
        })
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

    #[test]
    fn phone_discovery_is_live_and_only_exposes_requested_schema() {
        use crate::session_runtime::host_requests::discover_phone;
        let absent = discover_phone(None, None);
        assert_eq!(absent["isError"], true);
        let catalog = json!([{"name":"android_type_text","description":"Type","inputSchema":{"type":"object"}},
            {"name":"android_tap","description":"Tap","inputSchema":{"type":"object"}}]);
        let list = discover_phone(Some(catalog.clone()), None);
        let names: Value = serde_json::from_str(list["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(names["tools"].as_array().unwrap().len(), 2);
        assert!(names["tools"][0].get("inputSchema").is_none());
        let exact = discover_phone(Some(catalog.clone()), Some("android_type_text"));
        let details: Value = serde_json::from_str(exact["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(details["tools"], json!([catalog[0]]));
        assert_eq!(discover_phone(Some(catalog),Some("unknown"))["isError"], true);
    }

    #[test]
    fn deferred_phone_namespace_has_exact_native_schema() {
        let spec = phone_namespace(json!([{"name":"android_type_text","description":"Type","inputSchema":{"type":"object"}}])).unwrap();
        assert_eq!(spec["name"], PHONE_NAMESPACE);
        assert_eq!(spec["type"], "namespace");
        assert_eq!(spec["tools"][0]["deferLoading"], true);
        assert!(same_phone_namespace(&spec,&spec));
        let mut changed = spec.clone();
        changed["tools"][0]["deferLoading"] = json!(false);
        assert!(!same_phone_namespace(&changed,&spec));
    }

    #[test]
    fn resumed_browser_spec_requires_exact_registration() {
        let current = json!({"type":"function","name":"agclio_browser_web_preview_status","description":"native status","inputSchema":{"type":"object"},"deferLoading":false});
        let same = json!({"name":"agclio_browser_web_preview_status","description":"native status","inputSchema":{"type":"object"}});
        assert!(same_browser_spec(&same,&current));
        for (key,value) in [("description",json!("other")),("inputSchema",json!({"type":"string"})),("namespace",json!("other")),("deferLoading",json!(true))] {
            let mut changed=same.clone();
            changed[key]=value;
            assert!(!same_browser_spec(&changed,&current));
        }
    }

    #[tokio::test]
    async fn native_browser_route_is_owner_bound_and_independent_of_phone() {
        use futures_util::{SinkExt, StreamExt};
        use tokio::net::{TcpListener, TcpStream};
        use tokio_tungstenite::{
            client_async,
            tungstenite::{Message, client::IntoClientRequest},
        };

        let secret = "a".repeat(64);
        let host = HostRequests::new_android(secret.clone(), "owner".into()).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let app = host.routes::<()>();
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let http = reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(3)).build().unwrap();
        let browser_ticket = || http.post(format!("http://{addr}/api/local/browser/ticket")).json(&json!({"profile":"default"}));
        assert_eq!(browser_ticket().send().await.unwrap().status().as_u16(), 403);
        let grant: Value = browser_ticket().header("x-agclio-host-control", &secret).send().await.unwrap().json().await.unwrap();
        let socket_request = |kind: &str| {
            let mut req = format!("ws://{addr}/api/local/{kind}/ws").into_client_request().unwrap();
            req.headers_mut().insert(format!("x-agclio-{kind}-ticket").parse::<tokio_tungstenite::tungstenite::http::HeaderName>().unwrap(), grant["ticket"].as_str().unwrap().parse().unwrap());
            req
        };
        let mut codex = super::super::subscription_tests::test_codex();
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir.path().join("sessions")).unwrap();
        let binding = std::sync::Arc::get_mut(&mut codex.binding).unwrap();
        binding.execution_id = Some("local".into());
        binding.rollout = Some(crate::codex_turn_meta::RolloutPaths {guest: "/codex".into(), host:dir.path().to_owned()});
        let store = SessionStore::new();
        codex.attach_phone_host("runtime", &host, &store);
        let mut cold_start = json!({});
        let cold_tools = codex.register_browser_tools(&mut cold_start);
        assert_eq!(cold_tools, HashSet::from([BROWSER_DISCOVERY.to_owned()]));
        assert_eq!(cold_start["dynamicTools"].as_array().unwrap().len(), 1);
        let cold_key = SessionKey::validated("default", ProviderId::Codex, "cold").unwrap();
        let mut cold = crate::session_runtime::types::SessionSnapshot::empty(cold_key);
        cold.native_ext = json!({"codexOwner":{"runtimeId":"runtime","generation":codex.generation()},
            "thread":{"id":"cold","path":"/codex/sessions/cold.jsonl"}});
        store.replace_snapshot(cold);
        {
            let mut session = codex.inner.lock().await;
            session.subscribed.insert("cold".into());
            session.turns.event("turn/started", &json!({"threadId":"cold","turn":{"id":"live"}}));
        }
        codex.remember_browser_tools("cold", cold_tools);
        let discovery = |thread: &str, turn: &str, arguments: Value| json!({
            "threadId":thread,"turnId":turn,"tool":BROWSER_DISCOVERY,"arguments":arguments});
        let discover = || json!({"action":"discover"});
        let unavailable = codex.run_phone_call(&discovery("cold","live",discover())).await.unwrap();
        assert_eq!(unavailable["success"], false);
        assert!(codex.run_phone_call(&discovery("cold","old",discover())).await.is_none());
        assert!(codex.run_phone_call(&discovery("foreign","live",discover())).await.is_none());
        assert!(client_async(socket_request("phone"), TcpStream::connect(addr).await.unwrap()).await.is_err());
        let (mut ws, _) = client_async(socket_request("browser"), TcpStream::connect(addr).await.unwrap()).await.unwrap();
        assert!(client_async(socket_request("browser"), TcpStream::connect(addr).await.unwrap()).await.is_err());
        ws.send(Message::Text(r#"[{"name":"web_preview_screenshot","description":"Screenshot","inputSchema":{"type":"object"}}]"#.into())).await.unwrap();
        timeout(Duration::from_secs(2), async {
            while host.device_catalog_now(DeviceCapability::Browser, "default").is_none() {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert!(host.phone_catalog_now("default").is_none());

        let mut start = json!({});
        let installed = codex.register_browser_tools(&mut start);
        assert!(installed.contains("agclio_browser_web_preview_screenshot"));
        let mut conflict = json!({"dynamicTools":[{"name":"agclio_browser_web_preview_screenshot"}]});
        assert_eq!(codex.register_browser_tools(&mut conflict),HashSet::from([BROWSER_DISCOVERY.to_owned()]));
        let mut own_conflict = json!({"dynamicTools":[{"name":BROWSER_DISCOVERY}]});
        assert!(!codex.register_browser_tools(&mut own_conflict).contains(BROWSER_DISCOVERY));
        for thread in ["a", "b"] {
            let key = SessionKey::validated("default", ProviderId::Codex, thread).unwrap();
            let mut snapshot = crate::session_runtime::types::SessionSnapshot::empty(key);
            snapshot.native_ext = json!({"codexOwner":{"runtimeId":"runtime","generation":codex.generation()},"thread":{"id":thread,"path":format!("/codex/sessions/{thread}.jsonl")}});
            store.replace_snapshot(snapshot);
            let mut session = codex.inner.lock().await;
            session.subscribed.insert(thread.into());
            session.turns.event("turn/started", &json!({"threadId":thread,"turn":{"id":"live"}}));
        }
        codex.remember_browser_tools("a", installed.clone());
        let request = |thread: &str, turn: &str| json!({"threadId":thread,"turnId":turn,"tool":"agclio_browser_web_preview_screenshot","arguments":{"conversationId":"b"}});
        assert!(codex.run_phone_call(&request("b", "live")).await.is_none());
        assert!(codex.run_phone_call(&request("a", "old")).await.is_none());
        // B has no bridge-side map after a cold resume; its actual native
        // registration alone can restore it. The callback still owns B's turn.
        std::fs::write(dir.path().join("sessions/b.jsonl"),json!({"type":"session_meta","payload":{"id":"b","dynamic_tools":start["dynamicTools"]}}).to_string()).unwrap();
        for thread in ["a", "b"] {
            let frame = request(thread, "live");
            let respond = async {
                let raw = ws.next().await.unwrap().unwrap();
                let command: Value = serde_json::from_str(raw.to_text().unwrap()).unwrap();
                assert_eq!(command["request"]["kind"], "androidBrowser");
                assert_eq!(command["request"]["provider"], "codex");
                assert_eq!(command["request"]["conversationId"], thread);
                assert_eq!(command["request"]["runtimeId"], "runtime");
                assert_eq!(command["request"]["intent"]["generation"], codex.generation().to_string());
                assert_eq!(command["request"]["intent"]["turnId"], "live");
                assert_eq!(command["request"]["intent"]["tool"], "web_preview_screenshot");
                assert_eq!(command["request"]["intent"]["args"]["conversationId"], "b");
                ws.send(Message::Text(json!({"id":command["id"],"content":[{"type":"image","mimeType":"image/jpeg","data":"AA=="},
                    {"type":"text","text":thread}]}).to_string().into())).await.unwrap();
            };
            let reply = timeout(Duration::from_secs(3), async { tokio::join!(codex.run_phone_call(&frame), respond).0 }).await.unwrap().unwrap();
            assert_eq!(reply["contentItems"][0]["imageUrl"], "data:image/jpeg;base64,AA==");
            assert_eq!(reply["contentItems"][1]["text"], thread);
        }
        // Both native owners stay independent: a blocked A does not prevent B,
        // and responses may arrive in the opposite order of dispatch.
        let a = request("a", "live");
        let b = request("b", "live");
        let respond = async {
            let mut calls = HashMap::new();
            for expected in 3..=4 {
                let frame = ws.next().await.unwrap().unwrap();
                let command: Value = serde_json::from_str(frame.to_text().unwrap()).unwrap();
                assert_eq!(command["id"], expected);
                calls.insert(command["request"]["conversationId"].as_str().unwrap().to_owned(), command["id"].clone());
            }
            for thread in ["b", "a"] {
                ws.send(Message::Text(json!({"id":calls[thread],"content":[{"type":"text","text":thread}]}).to_string().into())).await.unwrap();
            }
        };
        let (ra, rb, _) = timeout(Duration::from_secs(3), async {
            tokio::join!(codex.run_phone_call(&a), codex.run_phone_call(&b), respond)
        }).await.unwrap();
        assert_eq!(ra.unwrap()["contentItems"][0]["text"], "a");
        assert_eq!(rb.unwrap()["contentItems"][0]["text"], "b");

        let cancel_a = async {
            let mut calls = HashMap::new();
            for expected in 5..=6 {
                let frame = ws.next().await.unwrap().unwrap();
                let command: Value = serde_json::from_str(frame.to_text().unwrap()).unwrap();
                assert_eq!(command["id"], expected);
                calls.insert(command["request"]["conversationId"].as_str().unwrap().to_owned(), command["id"].clone());
            }
            codex.inner.lock().await.turns.interrupt_phone_turn(&json!({"threadId":"a","turnId":"live"}));
            let frame = ws.next().await.unwrap().unwrap();
            let command: Value = serde_json::from_str(frame.to_text().unwrap()).unwrap();
            assert_eq!(command["cancel"], calls["a"]);
            // The late receipt for the cancelled A is deliberately harmless to B.
            ws.send(Message::Text(json!({"id":calls["a"],"content":[{"type":"text","text":"late A"}]}).to_string().into())).await.unwrap();
            ws.send(Message::Text(json!({"id":calls["b"],"content":[{"type":"text","text":"B"}]}).to_string().into())).await.unwrap();
        };
        let (ra, rb, _) = timeout(Duration::from_secs(3), async {
            tokio::join!(codex.run_phone_call(&a), codex.run_phone_call(&b), cancel_a)
        }).await.unwrap();
        assert!(ra.is_none());
        assert_eq!(rb.unwrap()["contentItems"][0]["text"], "B");
        assert!(codex.run_phone_call(&a).await.is_none());
        codex.retire_browser_tools("a");
        assert!(codex.device_route("a", "agclio_browser_web_preview_screenshot").is_none());

        // The late browser catalog has arrived, but the cold thread's native
        // tool table is unchanged. It discovers names without full schemas.
        assert!(codex.run_phone_call(&request("cold","live")).await.is_none());
        let listed = codex.run_phone_call(&discovery("cold","live",discover())).await.unwrap();
        assert_eq!(listed["success"], true);
        let info: Value = serde_json::from_str(listed["contentItems"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(info["tools"][0]["name"],"web_preview_screenshot");
        assert!(info["tools"][0].get("inputSchema").is_none());
        let exact = codex.run_phone_call(&discovery("cold","live",json!({"action":"discover","tool":"web_preview_screenshot"}))).await.unwrap();
        let info: Value = serde_json::from_str(exact["contentItems"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(info["tools"][0]["inputSchema"]["type"],"object");
        let action = |tool:&str| discovery("cold","live",json!({"action":"call","tool":tool,"args":{"conversationId":"b"}}));
        assert!(codex.run_phone_call(&action("android_type_text")).await.is_none());
        // Restore from actual old native rollout only: no fabricated registration.
        codex.retire_browser_tools("cold");
        assert!(codex.run_phone_call(&discovery("cold","live",discover())).await.is_none());
        std::fs::write(dir.path().join("sessions/cold.jsonl"),json!({"type":"session_meta","payload":{"id":"cold","dynamic_tools":cold_start["dynamicTools"]}}).to_string()).unwrap();
        let respond = async {
            let frame = ws.next().await.unwrap().unwrap();
            let command: Value = serde_json::from_str(frame.to_text().unwrap()).unwrap();
            assert_eq!(command["request"]["kind"],"androidBrowser");
            assert_eq!(command["request"]["provider"],"codex");
            assert_eq!(command["request"]["conversationId"],"cold");
            assert_eq!(command["request"]["profile"],"default");
            assert_eq!(command["request"]["intent"]["generation"],codex.generation().to_string());
            assert_eq!(command["request"]["intent"]["turnId"],"live");
            assert_eq!(command["request"]["intent"]["tool"],"web_preview_screenshot");
            ws.send(Message::Text(json!({"id":command["id"],"content":[{"type":"text","text":"cold browser receipt"}]}).to_string().into())).await.unwrap();
        };
        let frame=action("web_preview_screenshot");
        let result=timeout(Duration::from_secs(3),async{tokio::join!(codex.run_phone_call(&frame),respond).0}).await.unwrap().unwrap();
        assert_eq!(result["contentItems"][0]["text"],"cold browser receipt");
        server.abort();
    }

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
        assert_eq!(codex.register_phone_tools(&mut start), (true, false));
        codex.remember_phone_discovery("chat", (true, false));
        assert_eq!(start["dynamicTools"][0]["name"], DISCOVERY);
        assert_eq!(start["dynamicTools"].as_array().unwrap().len(), 1);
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
        let discovery = json!({"threadId":"chat","turnId":"live","tool":DISCOVERY,"arguments":{"action":"discover","tool":"android_screenshot"}});
        assert!(codex.run_phone_call(&discovery).await.is_none());
        snapshot.native_ext = json!({"codexOwner":{"runtimeId":"runtime","generation":codex.generation()+1}});
        store.replace_snapshot(snapshot.clone());
        assert!(codex.run_phone_call(&params).await.is_none()); // Retired generation.
        snapshot.native_ext = json!({"codexOwner":{"runtimeId":"runtime","generation":codex.generation()}});
        store.replace_snapshot(snapshot);
        let discovered = codex.run_phone_call(&discovery).await.unwrap();
        assert_eq!(discovered["success"],true);
        assert!(discovered["contentItems"][0]["text"].as_str().unwrap().contains("android_screenshot"));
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
        let via_discovery = json!({"threadId":"chat","turnId":"live","tool":DISCOVERY,
            "arguments":{"action":"call","tool":"android_screenshot","args":{}}});
        let reply = timeout(Duration::from_secs(3), async {
            tokio::join!(codex.run_phone_call(&via_discovery), respond).0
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
            session.turns.event("turn/completed", &json!({"threadId":"chat","turn":{"id":"live","status":"completed"}}));
            session.turns.event("turn/started", &json!({"threadId":"chat","turn":{"id":"next"}}));
        }
        assert!(codex.run_phone_call(&params).await.is_none());
        let grant: Value = ticket().header("x-agclio-host-control", &secret).send()
            .await.unwrap().json().await.unwrap();
        let mut req = format!("ws://{addr}/api/local/phone/ws").into_client_request().unwrap();
        req.headers_mut().insert("x-agclio-phone-ticket", grant["ticket"].as_str().unwrap().parse().unwrap());
        let (mut ws, _) = client_async(req, TcpStream::connect(addr).await.unwrap()).await.unwrap();
        ws.send(Message::Text(r#"[{"name":"android_screenshot"}]"#.into())).await.unwrap();
        // Registration intentionally no longer waits for a handshake; direct
        // legacy calls test the actual reconnected host catalogue.
        timeout(Duration::from_secs(2), host.phone_catalog("default")).await.unwrap().unwrap();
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
