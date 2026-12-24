//! Internal host execution request/receipt channel. Rust owns the requests, Android only executes actual OS capability.
use super::{driver::DriverError,types::{ProviderId,valid_profile,valid_conversation_id}};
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
struct Inner {secret:String, seq:AtomicU64, state:Mutex<Queue>, notify:Notify, activity:Mutex<Option<super::residency::Observation>>}
#[derive(Default)]struct Queue {ids:VecDeque<u64>, slots:HashMap<u64,Pending>}
struct Pending {request:HostRequest,claimed:bool,expires:std::time::Instant,result:oneshot::Sender<Result<Value,DriverError>>}
struct PendingGuard {broker:HostRequests,id:u64}
impl Drop for PendingGuard {fn drop(&mut self){let mut q=self.broker.inner.state.lock().unwrap_or_else(|e|e.into_inner());q.slots.remove(&self.id);q.ids.retain(|id|*id!=self.id);}}
#[derive(Deserialize)]#[serde(rename_all="camelCase")]
struct Receipt {request_id:u64, success:bool, #[serde(default)] result:Value, error:Option<String>}
impl HostRequests {
 pub fn new(secret:String)->std::io::Result<Self>{if secret.len()!=64 || !secret.bytes().all(|b|b.is_ascii_hexdigit()){return Err(std::io::Error::new(std::io::ErrorKind::InvalidData,"Invalid host control credential"))}Ok(Self{inner:Arc::new(Inner{secret,seq:AtomicU64::new(1),state:Mutex::new(Queue::default()),notify:Notify::new(),activity:Mutex::new(None)})})}
 pub(crate) fn authorized(&self,headers:&HeaderMap)->bool{let Some(token)=headers.get(HOST_HEADER).map(|v|v.as_bytes())else{return false};let expected=self.inner.secret.as_bytes();token.len()==expected.len() && token.iter().zip(expected).fold(0u8,|acc,(a,b)|acc|(a^b))==0}
 pub async fn request(&self,request:HostRequest)->Result<Value,DriverError>{
   if !valid_profile(&request.profile)||request.conversation_id.as_deref().is_some_and(|id|!valid_conversation_id(id))||request.runtime_id.as_deref().is_some_and(|id|id.is_empty()||id.trim()!=id||id.chars().any(char::is_control)) {return Err(DriverError::bad_request("Invalid host capability scope"));}
   if !request.intent.is_object(){return Err(DriverError::bad_request("Host capability intent must be structured"));}
   let id=self.inner.seq.fetch_add(1,Ordering::Relaxed);let(tx,rx)=oneshot::channel();
   {let mut q=self.inner.state.lock().unwrap_or_else(|e|e.into_inner());if q.slots.len()>=MAX_PENDING{return Err(DriverError::unavailable("Host capability queue is busy"))}q.ids.push_back(id);q.slots.insert(id,Pending{request,claimed:false,expires:std::time::Instant::now()+Duration::from_secs(150),result:tx});}
   let _guard=PendingGuard{broker:self.clone(),id}; self.inner.notify.notify_one();
   match tokio::time::timeout(Duration::from_secs(150),rx).await {Ok(Ok(result))=>result,_=>Err(DriverError::unavailable("Host capability receipt was not confirmed; no native command dispatched"))}
 }
 async fn next(&self)->Option<Value>{
   loop {let ready={let mut q=self.inner.state.lock().unwrap_or_else(|e|e.into_inner());let mut found=None;while let Some(id)=q.ids.pop_front(){if let Some(entry)=q.slots.get_mut(&id){if entry.claimed{continue}let remaining=entry.expires.saturating_duration_since(std::time::Instant::now()).as_millis().min(150_000) as u64; if remaining==0{continue} entry.claimed=true;found=Some(json!({"requestId":id,"remainingMs":remaining,"request":entry.request}));break}}found};if ready.is_some(){return ready}self.inner.notify.notified().await;}
 }
 fn complete(&self,receipt:Receipt)->bool {
   let entry={let mut q=self.inner.state.lock().unwrap_or_else(|e|e.into_inner());if !q.slots.get(&receipt.request_id).is_some_and(|p|p.claimed){return false}q.slots.remove(&receipt.request_id)};
   let Some(p)=entry else{return false};
   if p.expires<=std::time::Instant::now() {let _=p.result.send(Err(DriverError::unavailable("Platform host capability request expired")));return false;}
   let scope_valid=!receipt.success || receipt.result["runtimeId"].as_str().is_some_and(|observed| !observed.is_empty() && p.request.runtime_id.as_deref().is_none_or(|expected|expected==observed));
   if !scope_valid {let _=p.result.send(Err(DriverError::conflict("Platform host receipt runtime changed")));return false;}
   let result=if receipt.success{Ok(receipt.result)}else{Err(DriverError::unavailable(receipt.error.filter(|m|!m.is_empty()).unwrap_or_else(||"Host capability failed".into())))};
   p.result.send(result).is_ok()
 }
 pub(crate) fn has_pending_work(&self)->bool{self.inner.state.try_lock().map_or(true,|q|!q.slots.is_empty())}
 pub(crate) fn observed_activity(&self)->Option<super::residency::HostActivity>{self.inner.activity.lock().unwrap_or_else(|e|e.into_inner()).as_ref().and_then(super::residency::Observation::current)}
 pub fn routes<S:Clone+Send+Sync+'static>(&self)->Router<S>{Router::new().route("/api/local/session-host/next",post(next)).route("/api/local/session-host/receipt",post(receipt)).route("/api/local/session-host/activity",post(activity)).layer(DefaultBodyLimit::max(2*1024*1024)).with_state(self.clone())}
}
async fn next(State(broker):State<HostRequests>,headers:HeaderMap)->Response {if !broker.authorized(&headers){return (StatusCode::FORBIDDEN,Json(json!({"success":false,"error":"Host control authorization required"}))).into_response()}
 let item=tokio::time::timeout(Duration::from_secs(20),broker.next()).await.ok().flatten();Json(json!({"success":true,"item":item})).into_response()}
async fn receipt(State(broker):State<HostRequests>,headers:HeaderMap,Json(value):Json<Receipt>)->Response {if !broker.authorized(&headers){return (StatusCode::FORBIDDEN,Json(json!({"success":false,"error":"Host control authorization required"}))).into_response()}
 let accepted=broker.complete(value);Json(json!({"success":true,"accepted":accepted})).into_response()}
async fn activity(State(broker):State<HostRequests>,headers:HeaderMap,Json(sample):Json<super::residency::HostActivity>)->Response{
 if !broker.authorized(&headers){return (StatusCode::FORBIDDEN,Json(json!({"success":false}))).into_response()}
 if !valid_profile(&sample.profile)||sample.focus.as_ref().is_some_and(|f|f.profile!=sample.profile||f.runtime_id.is_empty()||f.runtime_id.chars().any(char::is_control)){return (StatusCode::BAD_REQUEST,Json(json!({"success":false}))).into_response()}
 *broker.inner.activity.lock().unwrap_or_else(|e|e.into_inner())=Some(super::residency::Observation{sample,at:std::time::Instant::now()});Json(json!({"success":true})).into_response()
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
