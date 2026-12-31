//! OpenCode's process-private native device callback. Browser and phone share
//! only the verified native ToolContext/permission/cancellation identity.
use super::{ProviderHostScope, Response, StatusCode, Json, Value, json, IntoResponse};
use crate::session_runtime::{
    host_requests::{DeviceCapability,HostRequests,PHONE_DISCOVERY,PhoneDiscoveryRequest,phone_catalog_with_discovery,browser_catalog_with_discovery,resolve_device_request},
    store::SessionStore,
    types::{ProviderId,SessionKey},
};
use std::{collections::HashMap,sync::Mutex};
use tokio::sync::watch;
#[path = "mcp_provider_extension.rs"]
mod extension;

#[derive(Clone)]
pub(crate) struct OpenCodePhoneHost {
    broker: HostRequests,
    owners: SessionStore,
}
impl OpenCodePhoneHost {
    pub(crate) fn new(broker: HostRequests, owners: SessionStore) -> Self { Self { broker,owners } }
}

#[derive(Clone, Eq, PartialEq, Hash)]
struct NativeCall {
    session: String,
    message: String,
    call: String,
    phase: u8,
}
impl NativeCall {
    fn from_request(req:&Value) -> Option<Self> {
        fn id(value:&Value)->Option<String>{
            value.as_str().filter(|s|!s.is_empty()&&!s.chars().any(char::is_control)).map(str::to_owned)
        }
        Some(Self{session:id(&req["sessionId"])?,message:id(&req["messageId"])?,call:id(&req["callId"])?,phase:0})
    }
}

#[derive(Default)]
struct Calls {
    revoked: bool,
    // Native call identities are single-use until this process is retired.
    // None marks known cancelled/finished identities, including cancellation before dispatch.
    slots: HashMap<NativeCall, Option<watch::Sender<bool>>>,
}

pub(super) struct ProviderPhone {
    host: OpenCodePhoneHost,
    calls: Mutex<Calls>,
}
impl ProviderPhone {
    pub(super) fn new(host:OpenCodePhoneHost)->Self{Self{host,calls:Mutex::new(Calls::default())}}
    pub(super) fn revoke(&self){
        let mut calls=self.calls.lock().unwrap_or_else(|e|e.into_inner());
        calls.revoked=true;
        for slot in calls.slots.values_mut(){if let Some(tx)=slot.take(){tx.send_replace(true);}}
    }
    pub(super) fn cancel_session(&self, session:&str){
        let mut calls=self.calls.lock().unwrap_or_else(|e|e.into_inner());
        // A native extension request may be between its preview/approval and
        // publication. Retire every phase of its same tool identity together.
        let extension_calls:Vec<_>=calls.slots.keys().filter(|call|call.session==session&&call.phase!=0).cloned().collect();
        for (call,slot) in &mut calls.slots{
            if call.session==session{if let Some(tx)=slot.take(){tx.send_replace(true);}}
        }
        for call in extension_calls{
            for phase in 1..=3{
                if let Some(Some(tx))=calls.slots.insert(NativeCall{phase,..call.clone()},None){tx.send_replace(true);}
            }
        }
    }
    fn owns(&self, owner:&ProviderHostScope, key:&SessionKey)->bool{
        owner.provider==ProviderId::Opencode && owner.live() &&
        key.profile==owner.profile && key.provider==owner.provider &&
        self.host.owners.inspect_snapshot(key, |s| s.native_ext["openCodeRuntimeId"].as_str()==Some(owner.runtime.as_str())).unwrap_or(false)
    }
    fn start(&self, call:&NativeCall)->Option<watch::Receiver<bool>>{
        let mut calls=self.calls.lock().unwrap_or_else(|e|e.into_inner());
        if calls.revoked||calls.slots.contains_key(call){return None}
        let (tx,rx)=watch::channel(false);
        calls.slots.insert(call.clone(),Some(tx));Some(rx)
    }
    fn stop(&self, call:NativeCall){
        let mut calls=self.calls.lock().unwrap_or_else(|e|e.into_inner());
        if let Some(Some(tx))=calls.slots.insert(call,None){tx.send_replace(true);}
    }
}
struct Finish<'a> { phone:&'a ProviderPhone, call:NativeCall }
impl Drop for Finish<'_>{fn drop(&mut self){self.phone.stop(self.call.clone());}}

fn catalog(phone: &ProviderPhone, profile: &str, extension_tools: Value) -> Value {
    json!({
        "androidLocal": phone.host.broker.has_android_binding(),
        "tools": if phone.host.broker.has_android_binding() {
            phone_catalog_with_discovery(phone.host.broker.phone_catalog_now(profile))
        } else { phone.host.broker.phone_catalog_now(profile).unwrap_or_else(|| json!([])) },
        "browserTools": if phone.host.broker.has_android_binding() {
            browser_catalog_with_discovery(phone.host.broker.device_catalog_now(DeviceCapability::Browser, profile))
        } else { phone.host.broker.device_catalog_now(DeviceCapability::Browser, profile).unwrap_or_else(|| json!([])) },
        "extensionTools": extension_tools,
    })
}

pub(super) async fn dispatch(owner:&ProviderHostScope,req:&Value)->Response{
    let denied=|| (StatusCode::FORBIDDEN,Json(json!({"ok":false}))).into_response();
    let unavailable=|| (StatusCode::SERVICE_UNAVAILABLE,Json(json!({"error":"Device unavailable or outcome unconfirmed. Stop and do not replay."}))).into_response();
    let phone={owner.phone.lock().unwrap_or_else(|e|e.into_inner()).clone()};
    let Some(phone)=phone else{return denied()};
    let action=req["action"].as_str().unwrap_or_default();
    // Process-private inventory is schema only; it cannot issue any tool call.
    if action=="phone-catalog" && req["sessionId"].is_null(){
        return Json(catalog(&phone,&owner.profile,extension::catalog(owner,&phone,req,None))).into_response()
    }
    let Some(session)=req["sessionId"].as_str() else{return denied()};
    let Ok(key)=SessionKey::validated(&owner.profile,owner.provider,session) else{return denied()};
    if matches!(action,"phone-cancel"|"browser-cancel"|"extension-cancel"){
        let Some(call)=NativeCall::from_request(req)else{return denied()};
        // Revocation is safe even when the owner is being retired.
        if action=="extension-cancel"{
            for phase in 1..=3 { phone.stop(NativeCall{phase,..call.clone()}); }
        }else{phone.stop(call);}
        return StatusCode::ACCEPTED.into_response()
    }
    if !phone.owns(owner,&key){return denied()}
    if action=="phone-catalog"{
        return Json(catalog(&phone,&owner.profile,extension::catalog(owner,&phone,req,Some(&key)))).into_response()
    }
    if matches!(action,"extension-preview"|"extension-call"|"extension-confirm"){
        return extension::dispatch(owner,&phone,&key,req,action).await;
    }
    let capability=match action{
        "phone-call"=>DeviceCapability::Phone,
        "browser-call"=>DeviceCapability::Browser,
        _=>return denied(),
    };
    let Some(call)=NativeCall::from_request(req)else{return denied()};
    let Some(tool)=req["name"].as_str()else{return denied()};
    if !req["arguments"].is_object(){return denied()}
    let Some(mut cancelled)=phone.start(&call)else{return unavailable()};
    let _finish=Finish{phone:&phone,call:call.clone()};
    // The native plugin supplied the real assistant message ID from its ToolContext,
    // not from arguments or the asynchronous SSE/UI projection.
    let action = if phone.host.broker.has_android_binding() {
        resolve_device_request(capability, || phone.host.broker.device_catalog_now(capability, &key.profile),
            tool, req["arguments"].clone())
    } else { Some(PhoneDiscoveryRequest::Call(tool.to_owned(), req["arguments"].clone())) };
    let result=match action{
        Some(PhoneDiscoveryRequest::Reply(reply))=>Some(reply),
        Some(PhoneDiscoveryRequest::Call(tool,args))=>tokio::select!{
            biased;
            _=cancelled.wait_for(|v|*v)=>None,
            result=phone.host.broker.device_call_owned(capability,&key,&owner.runtime,&owner.generation,&call.message,&tool,args)=>result,
        },
        None=>None,
    };
    if !phone.owns(owner,&key)||*cancelled.borrow(){return unavailable()}
    match result{Some(result)=>Json(json!({"result":result})).into_response(),None=>unavailable()}
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn catalog_reports_android_owner_without_live_device() {
        let store = SessionStore::new();
        let android = ProviderPhone::new(OpenCodePhoneHost::new(
            HostRequests::new_android("a".repeat(64), "owner".into()).unwrap(), store.clone()));
        let remote = ProviderPhone::new(OpenCodePhoneHost::new(
            HostRequests::new("b".repeat(64)).unwrap(), store));
        assert_eq!(catalog(&android, "default", json!([]))["androidLocal"], true);
        assert_eq!(catalog(&android, "default", json!([]))["tools"][0]["name"], PHONE_DISCOVERY);
        assert_eq!(catalog(&android, "default", json!([]))["browserTools"][0]["name"], "agclio_browser_discover");
        assert_eq!(catalog(&remote, "default", json!([]))["browserTools"], json!([]));
        assert_eq!(catalog(&remote, "default", json!([]))["androidLocal"], false);
    }
    #[tokio::test]
    async fn browser_catalog_and_call_use_native_owner_without_phone() {
        use futures_util::{SinkExt, StreamExt};
        use std::{sync::{Arc, atomic::AtomicBool}, time::Duration};
        use tokio::net::{TcpListener, TcpStream};
        use tokio_tungstenite::{client_async, tungstenite::{Message,client::IntoClientRequest}};
        let secret="a".repeat(64);
        let broker=HostRequests::new_android(secret.clone(),"owner".into()).unwrap();
        let store=SessionStore::new();
        let owner=ProviderHostScope{
            profile:"default".into(),provider:ProviderId::Opencode,runtime:"runtime".into(),generation:"generation".into(),
            published:AtomicBool::new(true),registered:Default::default(),guard:Arc::new(||true),
            phone:Mutex::new(Some(Arc::new(ProviderPhone::new(OpenCodePhoneHost::new(broker.clone(),store.clone()))))),
        };
        for (id,runtime) in [("actual","runtime"),("foreign","another-runtime")] {
            let key=SessionKey::validated("default",ProviderId::Opencode,id).unwrap();
            let mut snapshot=crate::session_runtime::types::SessionSnapshot::empty(key);
            snapshot.native_ext=json!({"openCodeRuntimeId":runtime});
            store.replace_snapshot(snapshot);
        }
        let app=broker.routes::<()>();
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr=listener.local_addr().unwrap();
        let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap()});
        let http=reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(3)).build().unwrap();
        let grant:Value=http.post(format!("http://{addr}/api/local/browser/ticket")).header("x-agclio-host-control",secret)
            .json(&json!({"profile":"default"})).send().await.unwrap().json().await.unwrap();
        let mut ws_req=format!("ws://{addr}/api/local/browser/ws").into_client_request().unwrap();
        ws_req.headers_mut().insert("x-agclio-browser-ticket",grant["ticket"].as_str().unwrap().parse().unwrap());
        let (mut ws,_)=client_async(ws_req,TcpStream::connect(addr).await.unwrap()).await.unwrap();
        ws.send(Message::Text(r#"[{"name":"web_preview_screenshot"}]"#.into())).await.unwrap();
        tokio::time::timeout(Duration::from_secs(2),async{while broker.device_catalog_now(DeviceCapability::Browser,"default").is_none(){
            tokio::task::yield_now().await;
        }}).await.unwrap();
        let catalogue=dispatch(&owner,&json!({"action":"phone-catalog","sessionId":"actual"})).await;
        let value:Value=serde_json::from_slice(&axum::body::to_bytes(catalogue.into_body(),4096).await.unwrap()).unwrap();
        assert_eq!(value["tools"][0]["name"], PHONE_DISCOVERY);
        assert_eq!(value["browserTools"][0]["name"],"web_preview_screenshot");
        let request=|session:&str|json!({"action":"browser-call","sessionId":session,"messageId":"native-message","callId":"native-call",
            "name":"agclio_browser_discover","arguments":{"action":"call","tool":"web_preview_screenshot","args":{"sessionId":"foreign"}}});
        assert_eq!(dispatch(&owner,&request("foreign")).await.status(),StatusCode::FORBIDDEN);
        let call=request("actual");
        let respond=async{
            let frame=ws.next().await.unwrap().unwrap();
            let command:Value=serde_json::from_str(frame.to_text().unwrap()).unwrap();
            assert_eq!(command["request"]["kind"],"androidBrowser");
            assert_eq!(command["request"]["conversationId"],"actual");
            assert_eq!(command["request"]["runtimeId"],"runtime");
            assert_eq!(command["request"]["intent"]["turnId"],"native-message");
            assert_eq!(command["request"]["intent"]["generation"],"generation");
            assert_eq!(command["request"]["intent"]["args"]["sessionId"],"foreign");
            ws.send(Message::Text(json!({"id":command["id"],"content":[{"type":"image","mimeType":"image/jpeg","data":"AA=="}]}).to_string().into())).await.unwrap();
        };
        let (result,_)=tokio::time::timeout(Duration::from_secs(3),async{tokio::join!(dispatch(&owner,&call),respond)}).await.unwrap();
        assert_eq!(result.status(),StatusCode::OK);
        let value:Value=serde_json::from_slice(&axum::body::to_bytes(result.into_body(),4096).await.unwrap()).unwrap();
        assert_eq!(value["result"]["content"][0]["imageUrl"],"data:image/jpeg;base64,AA==");
        assert_eq!(dispatch(&owner,&call).await.status(),StatusCode::SERVICE_UNAVAILABLE);
        server.abort();
    }

    #[test]
    fn cancellation_and_duplicate_native_identity_do_not_readmit() {
        let phone=ProviderPhone::new(OpenCodePhoneHost::new(HostRequests::new("a".repeat(64)).unwrap(),SessionStore::new()));
        let call=NativeCall{session:"session".into(),message:"assistant".into(),call:"tool".into(),phase:0};
        phone.stop(call.clone());assert!(phone.start(&call).is_none());
        let other=NativeCall{call:"other-tool".into(),..call.clone()};
        let rx=phone.start(&other).unwrap();assert!(phone.start(&other).is_none());
        phone.revoke();assert!(*rx.borrow());assert!(phone.start(&other).is_none());
        let next=NativeCall{call:"next-tool".into(),..call};assert!(phone.start(&next).is_none());
    }
}
