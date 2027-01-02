//! Internal host execution request/receipt channel. Rust owns the requests, Android only executes actual OS capability.
#[path = "host_runtime_binding.rs"]
mod runtime_binding;
#[path = "phone_socket.rs"]
mod phone_socket;
pub(crate) use phone_socket::DeviceCapability;
#[path = "phone_mcp.rs"]
mod phone_mcp;
pub(crate) use phone_mcp::{PHONE_MCP_INSTRUCTIONS, PhoneGrant, PhoneTurnLease, phone_mcp_result};
#[path = "phone_discovery.rs"]
mod phone_discovery;
pub(crate) use phone_discovery::{PHONE_DISCOVERY, PhoneDiscoveryRequest, phone_discovery_spec, phone_discovery_v1, discover_phone, phone_catalog_with_discovery, resolve_phone_discovery, BROWSER_DISCOVERY, browser_discovery_spec, resolve_browser_discovery, browser_catalog_with_discovery, device_discovery_instructions, resolve_device_request};
#[cfg(test)]
#[path = "phone_mcp_tests.rs"]
mod phone_mcp_tests;

use self::runtime_binding::{Binding, BindingLease};
use super::{driver::DriverError,types::{ProviderId,SessionKey,valid_profile,valid_conversation_id}};
use axum::{extract::{State,DefaultBodyLimit},http::{HeaderMap,StatusCode},response::{IntoResponse,Response},routing::post,Json,Router};
use serde::{Serialize,Deserialize};
use serde_json::{Value,json};
use std::{collections::{HashMap,VecDeque},fmt,sync::{Arc,Mutex,atomic::{AtomicU64,Ordering}},time::Duration};
use tokio::sync::{oneshot,Notify};
const MAX_PENDING:usize=64;
const HOST_HEADER:&str="x-agclio-host-control";
#[derive(Debug,Clone,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
pub struct HostRequest {pub provider:ProviderId,pub profile:String,pub runtime_id:Option<String>,pub conversation_id:Option<String>,pub kind:String,pub intent:Value}
#[derive(Clone)]
pub struct HostRequests {inner:Arc<Inner>}
impl fmt::Debug for HostRequests {fn fmt(&self,f:&mut fmt::Formatter<'_>)->fmt::Result {f.write_str("HostRequests(private)")}}
struct Inner {
    work: super::work_admission::NativeWorkAdmission,
    video: std::sync::OnceLock<crate::services::video_transport::VideoMcp>,
    phone: phone_socket::DeviceSocket,
    browser: phone_socket::DeviceSocket,
    dev_preview: std::sync::OnceLock<crate::services::extensions_gateway::DevPreviewResolver>,
    phone_mcp: phone_mcp::PhoneMcpRegistry,
    secret: String,
    seq: AtomicU64,
    state: Mutex<Queue>,
    notify: Notify,
    activity: Mutex<Option<super::residency::Observation>>,
    binding: Option<Mutex<BindingLease>>,
    binding_updated: Notify,
}
#[derive(Default)]struct Queue {ids:VecDeque<u64>, slots:HashMap<u64,Pending>}
struct Pending {
    request: HostRequest,
    binding: Option<Binding>,
    claimed: bool,
    expires: std::time::Instant,
    result: oneshot::Sender<Result<Value,DriverError>>,
}
struct PendingGuard {broker:HostRequests,id:u64}
impl Drop for PendingGuard {fn drop(&mut self){let mut q=self.broker.inner.state.lock().unwrap_or_else(|e|e.into_inner());q.slots.remove(&self.id);q.ids.retain(|id|*id!=self.id);}}
#[derive(Deserialize)]#[serde(rename_all="camelCase")]
pub(crate) struct Receipt {pub(crate) request_id:u64, pub(crate) success:bool, #[serde(default)] pub(crate) result:Value, pub(crate) error:Option<String>}
impl HostRequests {
 pub fn new(secret: String) -> std::io::Result<Self> { Self::with_owner(secret, None) }

 pub fn new_android(secret: String, owner_generation: String) -> std::io::Result<Self> {
    Self::with_owner(secret, Some(owner_generation))
 }

 fn with_owner(secret: String, owner: Option<String>) -> std::io::Result<Self> {
    if secret.len() != 64 || !secret.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(std::io::Error::new(std::io::ErrorKind::InvalidData, "Invalid host control credential"));
    }
    Ok(Self { inner: Arc::new(Inner {
        work: Default::default(),
        video: Default::default(),
        phone: Default::default(),
        browser: Default::default(),
        dev_preview: Default::default(),
        phone_mcp: Default::default(),
        secret,
        seq: AtomicU64::new(1),
        state: Mutex::new(Queue::default()),
        notify: Notify::new(),
        activity: Mutex::new(None),
        binding: owner.map(|owner| Mutex::new(BindingLease::new(owner))),
        binding_updated: Notify::new(),
    }) })
 }

 pub(crate) fn attach_video(&self, video: crate::services::video_transport::VideoMcp) {
    let _ = self.inner.video.set(video);
 }
 pub(crate) fn video(&self) -> Option<&crate::services::video_transport::VideoMcp> {
    self.inner.video.get()
 }

 pub(crate) fn attach_dev_preview(&self, resolver: crate::services::extensions_gateway::DevPreviewResolver) {
    let _ = self.inner.dev_preview.set(resolver);
 }

 pub(crate) fn work_admission(&self)->super::work_admission::NativeWorkAdmission{self.inner.work.clone()}

 pub(crate) fn current_binding(&self) -> Option<Binding> {
    self.inner.binding.as_ref()?.lock().unwrap_or_else(|e| e.into_inner())
        .current(std::time::Instant::now()).cloned()
 }

 pub(crate) fn has_android_binding(&self) -> bool { self.inner.binding.is_some() }

 pub(crate) async fn selected_runtime_stamp(&self,profile:&str,runtime:&str)->Result<Value,DriverError>{
    let binding=self.wait_selected_binding().await?;
    if binding.profile!=profile || binding.runtime_id!=runtime || !binding.installed || binding.install_identity.is_none(){
        return Err(DriverError::conflict("Selected Android runtime changed"));
    }
    serde_json::to_value(binding).map_err(|_|DriverError::unavailable("Runtime stamp unavailable"))
 }
 pub(crate) fn with_selected_runtime_stamp<T>(&self,stamp:&Value,action:impl FnOnce()->std::io::Result<T>)->std::io::Result<T>{
    let changed=||std::io::Error::new(std::io::ErrorKind::WouldBlock,"Selected Android runtime changed");
    let guard=self.inner.binding.as_ref().ok_or_else(changed)?.lock().unwrap_or_else(|e|e.into_inner());
    let expected:Binding=serde_json::from_value(stamp.clone()).map_err(|_|changed())?;
    if guard.current(std::time::Instant::now())!=Some(&expected){return Err(changed());}
    action()
 }
 async fn capture_binding(&self, request: &HostRequest) -> Result<Option<Binding>, DriverError> {
    // Explicitly pinned sessions still use their own provider/OS bindings;
    // a selected-environment change must not reroute or cancel those sessions.
    if request.runtime_id.is_some() || self.inner.binding.is_none() {
        return Ok(None);
    }
    let timeout = self.wait_selected_binding().await?;
    if timeout.profile != request.profile {
        return Err(DriverError::conflict("Android environment profile changed"));
    }
    Ok(Some(timeout))
 }
 async fn wait_selected_binding(&self)->Result<Binding,DriverError>{
    tokio::time::timeout(Duration::from_secs(2), async {
        loop {
            let updated = self.inner.binding_updated.notified();
            tokio::pin!(updated);
            updated.as_mut().enable();
            if let Some(binding) = self.current_binding() {
                return binding;
            }
            updated.await;
        }
    }).await.map_err(|_| DriverError::unavailable("Android environment selection has not been confirmed"))
 }
 pub(crate) fn authorized(&self,headers:&HeaderMap)->bool{let Some(token)=headers.get(HOST_HEADER).map(|v|v.as_bytes())else{return false};let expected=self.inner.secret.as_bytes();token.len()==expected.len() && token.iter().zip(expected).fold(0u8,|acc,(a,b)|acc|(a^b))==0}
 pub async fn request(&self,request:HostRequest)->Result<Value,DriverError>{
   if !valid_profile(&request.profile)||request.conversation_id.as_deref().is_some_and(|id|!valid_conversation_id(id))||request.runtime_id.as_deref().is_some_and(|id|id.is_empty()||id.trim()!=id||id.chars().any(char::is_control)) {return Err(DriverError::bad_request("Invalid host capability scope"));}
   if !request.intent.is_object(){return Err(DriverError::bad_request("Host capability intent must be structured"));}
   let binding = self.capture_binding(&request).await?;
   if let Some(expected)=request.intent.get("expectedRuntimeStamp").filter(|stamp|!stamp.is_null()){
       let captured=binding.as_ref().and_then(|stamp|serde_json::to_value(stamp).ok());
       if captured.as_ref()!=Some(expected){
           return Err(DriverError::conflict("Android runtime selection changed before native command"));
       }
   }
   // Native repository installation runs the real installer and may need its
   // existing 180 s limit. Do not lengthen ordinary host requests.
   let native_import=matches!(request.kind.as_str(),"nativePluginImport"|"nativeOpenCodePluginInstall");
   let duration=Duration::from_secs(if native_import {240} else {150});
   let _work=self.inner.work.acquire().ok_or_else(||DriverError::unavailable("Native runtime is retiring; reconnect"))?;
   let id=self.inner.seq.fetch_add(1,Ordering::Relaxed);let(tx,rx)=oneshot::channel();
   {let mut q=self.inner.state.lock().unwrap_or_else(|e|e.into_inner());if q.slots.len()>=MAX_PENDING{return Err(DriverError::unavailable("Host capability queue is busy"))}q.ids.push_back(id);q.slots.insert(id,Pending{request,binding,claimed:false,expires:std::time::Instant::now()+duration,result:tx});}
   let _guard=PendingGuard{broker:self.clone(),id}; self.inner.notify.notify_one();
   match tokio::time::timeout(duration,rx).await {Ok(Ok(result))=>result,_=>Err(DriverError::unavailable(if native_import {"Native plugin result was not confirmed; refresh before retrying"}else{"Host capability receipt was not confirmed; no native command dispatched"}))}
 }
 pub(crate) async fn next(&self) -> Option<Value> {
    loop {
        let ready = {
            let mut q = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
            let mut item = None;
            while let Some(id) = q.ids.pop_front() {
                let Some(entry) = q.slots.get_mut(&id) else { continue };
                if entry.claimed { continue; }
                let remaining = entry.expires.saturating_duration_since(std::time::Instant::now()).as_millis().min(240_000) as u64;
                if remaining == 0 { continue; }
                if entry.binding.as_ref().is_some_and(|expected| self.current_binding().as_ref() != Some(expected)) {
                    let expired = q.slots.remove(&id).expect("queue entry exists");
                    let _ = expired.result.send(Err(DriverError::conflict("Android environment selection changed before launch")));
                    continue;
                }
                entry.claimed = true;
                item = Some(json!({
                    "requestId": id, "remainingMs": remaining, "request": entry.request,
                    "runtimeBinding": entry.binding,
                }));
                break;
            }
            item
        };
        if ready.is_some() { return ready; }
        self.inner.notify.notified().await;
    }
 }
 pub(crate) fn complete(&self,receipt:Receipt)->bool {
   let entry={let mut q=self.inner.state.lock().unwrap_or_else(|e|e.into_inner());if !q.slots.get(&receipt.request_id).is_some_and(|p|p.claimed){return false}q.slots.remove(&receipt.request_id)};
   let Some(p)=entry else{return false};
   if p.expires<=std::time::Instant::now() {let _=p.result.send(Err(DriverError::unavailable("Platform host capability request expired")));return false;}
   // Keep the observation locked through accepting the receipt so a new
   // selection cannot race a receipt checked against the old binding.
   let lease = self.inner.binding.as_ref().map(|b| b.lock().unwrap_or_else(|e| e.into_inner()));
   let expected_runtime = p.request.runtime_id.as_deref().or_else(|| p.binding.as_ref().map(|b| b.runtime_id.as_str()));
   let scope_valid = !receipt.success || (p.binding.as_ref().is_none_or(|expected|
       lease.as_ref().and_then(|lease| lease.current(std::time::Instant::now())) == Some(expected))
       && receipt.result["runtimeId"].as_str().is_some_and(|observed|
           !observed.is_empty() && expected_runtime.is_none_or(|expected|expected == observed)));
   if !scope_valid {let _=p.result.send(Err(DriverError::conflict("Platform host receipt runtime changed")));return false;}
   let result=if receipt.success{Ok(receipt.result)}else{Err(DriverError::unavailable(receipt.error.filter(|m|!m.is_empty()).unwrap_or_else(||"Host capability failed".into())))};
   p.result.send(result).is_ok()
 }
 pub(crate) fn has_pending_work(&self)->bool{self.inner.state.try_lock().map_or(true,|q|!q.slots.is_empty())}
 pub(crate) fn observed_activity(&self)->Option<super::residency::HostActivity>{self.inner.activity.lock().unwrap_or_else(|e|e.into_inner()).as_ref().and_then(super::residency::Observation::current)}
 pub fn routes<S:Clone+Send+Sync+'static>(&self)->Router<S>{phone_socket::routes().route("/api/local/session-host/next",post(next)).route("/api/local/session-host/receipt",post(receipt)).route("/api/local/session-host/activity",post(activity)).layer(DefaultBodyLimit::max(2*1024*1024)).with_state(self.clone())}
}
async fn next(State(broker):State<HostRequests>,headers:HeaderMap)->Response {if !broker.authorized(&headers){return (StatusCode::FORBIDDEN,Json(json!({"success":false,"error":"Host control authorization required"}))).into_response()}
 let item=tokio::time::timeout(Duration::from_secs(20),broker.next()).await.ok().flatten();Json(json!({"success":true,"item":item})).into_response()}
async fn receipt(State(broker):State<HostRequests>,headers:HeaderMap,Json(value):Json<Receipt>)->Response {if !broker.authorized(&headers){return (StatusCode::FORBIDDEN,Json(json!({"success":false,"error":"Host control authorization required"}))).into_response()}
 let accepted=broker.complete(value);Json(json!({"success":true,"accepted":accepted})).into_response()}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Activity {
    #[serde(flatten)]
    sample: super::residency::HostActivity,
    runtime_binding: Option<Binding>,
}
async fn activity(State(broker):State<HostRequests>,headers:HeaderMap,Json(activity):Json<Activity>)->Response{
 let Activity { sample, runtime_binding } = activity;
 if !broker.authorized(&headers){return (StatusCode::FORBIDDEN,Json(json!({"success":false}))).into_response()}
 if !valid_profile(&sample.profile)||sample.focus.as_ref().is_some_and(|f|f.profile!=sample.profile||f.runtime_id.is_empty()||f.runtime_id.chars().any(char::is_control)){return (StatusCode::BAD_REQUEST,Json(json!({"success":false}))).into_response()}
 let now = std::time::Instant::now();
 if let Some(lease) = &broker.inner.binding {
    let Some(binding) = runtime_binding.filter(|binding| binding.profile == sample.profile) else {
        return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":"Missing Android runtime binding"}))).into_response();
    };
    if !lease.lock().unwrap_or_else(|e| e.into_inner()).publish(binding, now) {
        return (StatusCode::CONFLICT, Json(json!({"success":false,"error":"Stale Android runtime binding"}))).into_response();
    }
    broker.inner.binding_updated.notify_waiters();
 }
 *broker.inner.activity.lock().unwrap_or_else(|e|e.into_inner())=Some(super::residency::Observation{sample,at:now});Json(json!({"success":true})).into_response()
}
#[cfg(test)]mod tests{use super::*;
 fn req(profile:&str)->HostRequest {HostRequest{provider:ProviderId::Codex,profile:profile.into(),runtime_id:Some("app:linux:debian".into()),conversation_id:Some("same-id".into()),kind:"prepare".into(),intent:json!({"operation":"resume"})}}
 #[tokio::test]async fn host_request_receipt_is_single_claim_and_cancel_safe(){let broker=HostRequests::new("a".repeat(64)).unwrap();assert!(!broker.authorized(&HeaderMap::new()));let mut headers=HeaderMap::new();headers.insert(HOST_HEADER,"a".repeat(64).parse().unwrap());assert!(broker.authorized(&headers));let b=broker.clone();let t=tokio::spawn(async move{b.request(req("work")).await});let next=broker.next().await.unwrap();let id=next["requestId"].as_u64().unwrap();assert_eq!(next["request"]["profile"],"work");assert!(broker.complete(Receipt{request_id:id,success:true,result:json!({"runtimeId":"app:linux:debian","generation":1}),error:None}));assert_eq!(t.await.unwrap().unwrap()["generation"],1);assert!(!broker.complete(Receipt{request_id:id,success:true,result:Value::Null,error:None}));let b=broker.clone();let t=tokio::spawn(async move{b.request(req("personal")).await});let claimed=broker.next().await.unwrap()["requestId"].as_u64().unwrap();t.abort();let _=t.await;assert!(!broker.complete(Receipt{request_id:claimed,success:true,result:Value::Null,error:None}));assert!(tokio::time::timeout(Duration::from_millis(30),broker.next()).await.is_err());}
}

#[cfg(test)]
mod wire_tests {
 use super::*;
 fn request(runtime:&str)->HostRequest {HostRequest{provider:ProviderId::Codex,profile:"work".into(),runtime_id:Some(runtime.into()),conversation_id:None,kind:"prepare".into(),intent:json!({})}}
 #[tokio::test] async fn host_receipt_rejects_wrong_owner_and_expired_claim() {
   let broker=HostRequests::new("a".repeat(64)).unwrap();
   let b=broker.clone();let t=tokio::spawn(async move{b.request(request("runtime-a")).await});
   let id=broker.next().await.unwrap()["requestId"].as_u64().unwrap();
   assert!(!broker.complete(Receipt{request_id:id,success:true,result:json!({"runtimeId":"runtime-b"}),error:None}));
   assert_eq!(t.await.unwrap().unwrap_err().status,StatusCode::CONFLICT);
   let b=broker.clone();let t=tokio::spawn(async move{b.request(request("runtime-a")).await});
   let id=broker.next().await.unwrap()["requestId"].as_u64().unwrap();
   broker.inner.state.lock().unwrap().slots.get_mut(&id).unwrap().expires=std::time::Instant::now();
   assert!(!broker.complete(Receipt{request_id:id,success:true,result:json!({"runtimeId":"runtime-a"}),error:None}));
   assert_eq!(t.await.unwrap().unwrap_err().status,StatusCode::SERVICE_UNAVAILABLE);
 }
 #[tokio::test] async fn host_control_wire_requires_two_credentials_and_confirms_once() {
   let broker=HostRequests::new("f".repeat(64)).unwrap();
   let file=tempfile::NamedTempFile::new().unwrap();std::fs::write(file.path(),"123456789abc").unwrap();
   let auth=crate::auth::Auth::from_file(file.path()).unwrap();let routes:Router<()> = broker.routes();
   let routes=routes.layer(axum::middleware::from_fn_with_state(auth,crate::auth::require_auth));
   let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();let base=format!("http://{}",listener.local_addr().unwrap());
   let server=tokio::spawn(async move{axum::serve(listener,routes).await.unwrap()});
   let http=reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(5)).build().unwrap();
   let next=format!("{base}/api/local/session-host/next");let receipt=format!("{base}/api/local/session-host/receipt");let token="x-ag123456789abc_9qx";
   assert_eq!(http.post(&next).header(HOST_HEADER,"f".repeat(64)).json(&json!({})).send().await.unwrap().status().as_u16(),401);
   assert_eq!(http.post(&next).header(token,"1").json(&json!({})).send().await.unwrap().status().as_u16(),403);
   let b=broker.clone();let job=tokio::spawn(async move{b.request(request("runtime-a")).await});
   let item=http.post(&next).header(token,"1").header(HOST_HEADER,"f".repeat(64)).json(&json!({})).send().await.unwrap().json::<Value>().await.unwrap()["item"].clone();
   assert_eq!(item["request"]["profile"],"work");assert!(item["remainingMs"].as_u64().unwrap()>0);
   let body=json!({"requestId":item["requestId"],"success":true,"result":{"runtimeId":"runtime-a"}});
   assert_eq!(http.post(&receipt).header(token,"1").json(&body).send().await.unwrap().status().as_u16(),403);
   let ack=http.post(&receipt).header(token,"1").header(HOST_HEADER,"f".repeat(64)).json(&body).send().await.unwrap().json::<Value>().await.unwrap();
   assert_eq!(ack["accepted"],true);assert_eq!(job.await.unwrap().unwrap()["runtimeId"],"runtime-a");
   let duplicate=http.post(&receipt).header(token,"1").header(HOST_HEADER,"f".repeat(64)).json(&body).send().await.unwrap().json::<Value>().await.unwrap();
   assert_eq!(duplicate["accepted"],false);
   server.abort();
 }
}

#[cfg(test)]
mod android_binding_tests {
    use super::*;

    fn stamp(id: &str, revision: u64) -> Binding {
        Binding {
            owner_generation: "owner".into(), revision, profile: "work".into(),
            runtime_id: id.into(), install_identity: Some("1:42".into()), installed: true,
            executor_revision: 0,
        }
    }

    #[tokio::test]
    async fn selected_runtime_rejects_late_receipt_after_scope_switch() {
        let broker = HostRequests::new_android("a".repeat(64), "owner".into()).unwrap();
        let publish = |binding| broker.inner.binding.as_ref().unwrap().lock().unwrap()
            .publish(binding, std::time::Instant::now());
        assert!(publish(stamp("app:linux:debian", 1)));
        let host = broker.clone();
        let request = tokio::spawn(async move {
            host.request(HostRequest {
                provider: ProviderId::Agy, profile: "work".into(), runtime_id: None,
                conversation_id: None, kind: "prepare".into(), intent: json!({}),
            }).await
        });
        let claim = broker.next().await.unwrap();
        assert_eq!(claim["runtimeBinding"]["revision"], 1);
        assert!(publish(stamp("app:linux:ubuntu", 2)));
        assert!(!broker.complete(Receipt {
            request_id: claim["requestId"].as_u64().unwrap(), success: true,
            result: json!({"runtimeId":"app:linux:debian"}), error: None,
        }));
        assert_eq!(request.await.unwrap().unwrap_err().status, StatusCode::CONFLICT);
    }

    #[tokio::test]
    async fn android_binding_heartbeat_requires_both_credentials_and_rejects_old_revision() {
        let broker = HostRequests::new_android("f".repeat(64), "owner".into()).unwrap();
        let file = tempfile::NamedTempFile::new().unwrap();
        std::fs::write(file.path(), "123456789abc").unwrap();
        let auth = crate::auth::Auth::from_file(file.path()).unwrap();
        let routes: Router<()> = broker.routes();
        let routes = routes.layer(axum::middleware::from_fn_with_state(auth, crate::auth::require_auth));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/api/local/session-host/activity", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, routes).await.unwrap(); });
        let http = reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(3)).build().unwrap();
        let sample = |binding| json!({
            "profile": "work", "foreground": true, "pressure": false,
            "focus": null, "backgroundAgeMs": null, "startupRemainingMs": null,
            "externalWork": false, "runtimeBinding": binding,
        });
        let post = |value| http.post(&url).header("x-ag123456789abc_9qx", "1").json(&sample(value));
        let first = stamp("app:linux:debian", 1);
        assert_eq!(post(first.clone()).send().await.unwrap().status(), StatusCode::FORBIDDEN);
        assert_eq!(post(first.clone()).header(HOST_HEADER, "f".repeat(64))
            .send().await.unwrap().status(), StatusCode::OK);
        let next = stamp("app:linux:ubuntu", 2);
        assert_eq!(post(next.clone()).header(HOST_HEADER, "f".repeat(64))
            .send().await.unwrap().status(), StatusCode::OK);
        assert_eq!(post(first).header(HOST_HEADER, "f".repeat(64))
            .send().await.unwrap().status(), StatusCode::CONFLICT);
        assert_eq!(broker.current_binding(), Some(next));
        server.abort();
    }
}
