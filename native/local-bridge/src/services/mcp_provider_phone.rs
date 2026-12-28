//! OpenCode's process-private native tool callback. No Team actor enrollment
//! or globally persisted phone credential participates in this path.
use super::{ProviderHostScope, Response, StatusCode, Json, Value, json, IntoResponse};
use crate::session_runtime::{
    host_requests::HostRequests,
    store::SessionStore,
    types::{ProviderId,SessionKey},
};
use std::{collections::HashMap,sync::Mutex};
use tokio::sync::watch;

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
}
impl NativeCall {
    fn from_request(req:&Value) -> Option<Self> {
        fn id(value:&Value)->Option<String>{
            value.as_str().filter(|s|!s.is_empty()&&!s.chars().any(char::is_control)).map(str::to_owned)
        }
        Some(Self{session:id(&req["sessionId"])?,message:id(&req["messageId"])?,call:id(&req["callId"])?})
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
        for (call,slot) in &mut calls.slots{
            if call.session==session{if let Some(tx)=slot.take(){tx.send_replace(true);}}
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

pub(super) async fn dispatch(owner:&ProviderHostScope,req:&Value)->Response{
    let denied=|| (StatusCode::FORBIDDEN,Json(json!({"ok":false}))).into_response();
    let unavailable=|| (StatusCode::SERVICE_UNAVAILABLE,Json(json!({"error":"Phone unavailable or outcome unconfirmed. Stop and do not replay."}))).into_response();
    let phone={owner.phone.lock().unwrap_or_else(|e|e.into_inner()).clone()};
    let Some(phone)=phone else{return denied()};
    let action=req["action"].as_str().unwrap_or_default();
    // Process-private inventory is schema only; it cannot issue any tool call.
    if action=="phone-catalog" && req["sessionId"].is_null(){
        return Json(json!({"tools":phone.host.broker.phone_catalog_now(&owner.profile).unwrap_or_else(||json!([]))})).into_response()
    }
    let Some(session)=req["sessionId"].as_str() else{return denied()};
    let Ok(key)=SessionKey::validated(&owner.profile,owner.provider,session) else{return denied()};
    if action=="phone-cancel"{
        let Some(call)=NativeCall::from_request(req)else{return denied()};
        // Revocation is safe even when the owner is being retired.
        phone.stop(call);
        return StatusCode::ACCEPTED.into_response()
    }
    if !phone.owns(owner,&key){return denied()}
    if action=="phone-catalog"{
        return Json(json!({"tools":phone.host.broker.phone_catalog_now(&owner.profile).unwrap_or_else(||json!([]))})).into_response()
    }
    let Some(call)=NativeCall::from_request(req)else{return denied()};
    let Some(tool)=req["name"].as_str()else{return denied()};
    if !req["arguments"].is_object(){return denied()}
    let Some(mut cancelled)=phone.start(&call)else{return unavailable()};
    let _finish=Finish{phone:&phone,call:call.clone()};
    // The native plugin supplied the real assistant message ID from its ToolContext,
    // not from arguments or the asynchronous SSE/UI projection.
    let result=tokio::select!{
        biased;
        _=cancelled.wait_for(|v|*v)=>None,
        result=phone.host.broker.phone_call_owned(&key,&owner.runtime,&owner.generation,&call.message,tool,req["arguments"].clone())=>result,
    };
    if !phone.owns(owner,&key)||*cancelled.borrow(){return unavailable()}
    match result{Some(result)=>Json(json!({"result":result})).into_response(),None=>unavailable()}
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cancellation_and_duplicate_native_identity_do_not_readmit() {
        let phone=ProviderPhone::new(OpenCodePhoneHost::new(HostRequests::new("a".repeat(64)).unwrap(),SessionStore::new()));
        let call=NativeCall{session:"session".into(),message:"assistant".into(),call:"tool".into()};
        phone.stop(call.clone());assert!(phone.start(&call).is_none());
        let other=NativeCall{call:"other-tool".into(),..call.clone()};
        let rx=phone.start(&other).unwrap();assert!(phone.start(&other).is_none());
        phone.revoke();assert!(*rx.borrow());assert!(phone.start(&other).is_none());
        let next=NativeCall{call:"next-tool".into(),..call};assert!(phone.start(&next).is_none());
    }
}
