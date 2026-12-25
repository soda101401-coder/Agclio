//! Host-wide user-selected provider slots. A preference, never a provider admission/permission list.
use super::{driver::DriverError,types::ProviderId,host_requests::{HostRequests,HostRequest},err_response,transport_context};
use crate::services::storage::write_json_atomic;
use axum::{extract::State,http::HeaderMap,response::{Response,IntoResponse},routing::get,Json,Router};
use serde::{Deserialize,Serialize};use serde_json::json;use std::{path::PathBuf,sync::Arc};
#[derive(Clone,Debug,Serialize,Deserialize,Default)]#[serde(rename_all="camelCase")]
struct Selection{revision:u64,enabled:Vec<ProviderId>}
#[derive(Deserialize)]#[serde(rename_all="camelCase")]
struct Update{expected_revision:u64,enabled:Vec<ProviderId>,profile:Option<String>,runtime_id:Option<String>}
use crate::bootstrap::ProviderSeed as Seed;
#[derive(Clone)]struct SelectionState{path:Option<PathBuf>,memory:Arc<std::sync::Mutex<Selection>>,gate:Arc<tokio::sync::Mutex<()>>,host:Option<HostRequests>,seed:Option<Arc<Seed>>}
fn unique(mut ids:Vec<ProviderId>)->Vec<ProviderId>{ids.sort_by_key(|id|id.as_str());ids.dedup();ids}
impl SelectionState{
 fn read(&self)->Result<Selection,DriverError>{
   let Some(path)=self.path.as_ref()else{return Ok(self.memory.lock().unwrap_or_else(|e|e.into_inner()).clone())};
   match std::fs::read(path){Ok(bytes)=>serde_json::from_slice(&bytes).map_err(|_|DriverError::internal("Invalid saved host provider selection")),Err(e) if e.kind()==std::io::ErrorKind::NotFound=>{
      if let Some(seed)=self.seed.as_ref().filter(|seed|seed.chosen){let enabled=unique(seed.enabled.clone());if enabled.is_empty(){return Err(DriverError::bad_request("Choose at least one provider"));}let initial=Selection{revision:1,enabled};self.save(&initial)?;Ok(initial)}else{Ok(Selection::default())}
   },Err(_)=>Err(DriverError::internal("Host provider selection unavailable"))}
 }
 fn save(&self,next:&Selection)->Result<(),DriverError>{if let Some(path)=self.path.as_ref(){write_json_atomic(path,next).map_err(|_|DriverError::internal("Cannot save host provider selection"))}else{*self.memory.lock().unwrap_or_else(|e|e.into_inner())=next.clone();Ok(())}}
}
// Read the authoritative selection without initializing it or waking providers.
pub(super) fn external_enabled(path:Option<PathBuf>)->Result<Vec<ProviderId>,DriverError>{
 if let Some(path)=path{match std::fs::read(path){Ok(bytes)=>return serde_json::from_slice::<Selection>(&bytes).map(|v|v.enabled).map_err(|_|DriverError::internal("Invalid saved host provider selection")),Err(e) if e.kind()==std::io::ErrorKind::NotFound=>{},Err(_)=>return Err(DriverError::internal("Host provider selection unavailable"))}}
 Ok(crate::bootstrap::provider_seed().filter(|s|s.chosen).map(|s|unique(s.enabled)).unwrap_or_default())
}
pub(super) fn routes<S:Clone+Send+Sync+'static>(path:Option<PathBuf>,host:Option<HostRequests>)->Router<S>{
 let seed=if host.is_some(){crate::bootstrap::provider_seed().map(Arc::new)}else{None};
 let state=SelectionState{path,memory:Arc::new(std::sync::Mutex::new(Selection::default())),gate:Arc::new(tokio::sync::Mutex::new(())),host,seed};
 Router::new().route("/api/v2/providers/selection",get(read).post(update)).with_state(state)
}
async fn read(State(s):State<SelectionState>)->Response{let _gate=s.gate.lock().await;match s.read(){Ok(selection)=>Json(json!({"success":true,"selection":selection,"hostSelectable":s.seed.as_ref().map(|v|&v.selectable)})).into_response(),Err(err)=>err_response(err)}}
async fn update(State(s):State<SelectionState>,headers:HeaderMap,Json(req):Json<Update>)->Response{
 let ctx=match transport_context(&headers,req.profile,req.runtime_id){Ok(v)=>v,Err(e)=>return err_response(e)};let _gate=s.gate.lock().await;
 let current=match s.read(){Ok(v)=>v,Err(e)=>return err_response(e)};if current.revision!=req.expected_revision{return err_response(DriverError::conflict("Provider selection revision changed"));}
 let enabled=unique(req.enabled);if enabled.is_empty(){return err_response(DriverError::bad_request("Choose at least one provider"));}
 if s.seed.as_ref().is_some_and(|seed|!enabled.iter().any(|id|seed.selectable.contains(id))){return err_response(DriverError::bad_request("Choose at least one host provider slot"));}
 let next=if enabled==current.enabled&&current.revision!=0{current}else{let Some(rev)=current.revision.checked_add(1)else{return err_response(DriverError::conflict("Selection revision exhausted"));};let next=Selection{revision:rev,enabled};if let Err(e)=s.save(&next){return err_response(e)};next};
 let host_result=if let Some(host)=s.host.as_ref(){Some(host.request(HostRequest{provider:next.enabled[0],profile:ctx.profile,runtime_id:ctx.runtime_id.clone(),conversation_id:None,kind:"providerSelection".into(),intent:json!({"revision":next.revision,"enabled":next.enabled})}).await.map(|v|v["revision"].as_u64()==Some(next.revision)&&v["projected"]==true).unwrap_or(false))}else{None};
 Json(json!({"success":true,"selection":next,"hostApplied":host_result})).into_response()
}

#[cfg(test)]mod tests{
 use super::*;
 fn state(path:PathBuf,seed:Seed)->SelectionState{SelectionState{path:Some(path),memory:Arc::new(std::sync::Mutex::new(Selection::default())),gate:Arc::new(tokio::sync::Mutex::new(())),host:None,seed:Some(Arc::new(seed))}}
 #[test]fn unchosen_does_not_publish_default_then_existing_authority_wins(){let tmp=tempfile::tempdir().unwrap();let path=tmp.path().join("selection.json");let s=state(path.clone(),Seed{chosen:false,enabled:vec![ProviderId::Agy],selectable:vec![ProviderId::Agy,ProviderId::Codex]});assert_eq!(s.read().unwrap().revision,0);assert!(!path.exists());s.save(&Selection{revision:3,enabled:vec![ProviderId::Codex]}).unwrap();let after=state(path,Seed{chosen:true,enabled:vec![ProviderId::Agy],selectable:vec![ProviderId::Agy,ProviderId::Codex]});let recovered=after.read().unwrap();assert_eq!(recovered.revision,3);assert_eq!(recovered.enabled,vec![ProviderId::Codex]);}
 #[test]fn chosen_seed_imports_once_and_corrupt_authority_is_not_overwritten(){let tmp=tempfile::tempdir().unwrap();let path=tmp.path().join("selection.json");let s=state(path.clone(),Seed{chosen:true,enabled:vec![ProviderId::Agy,ProviderId::Agy],selectable:vec![ProviderId::Agy]});assert_eq!(s.read().unwrap().enabled,vec![ProviderId::Agy]);assert_eq!(s.read().unwrap().revision,1);std::fs::write(&path,b"broken").unwrap();assert!(s.read().is_err());assert_eq!(std::fs::read(&path).unwrap(),b"broken");}
}
