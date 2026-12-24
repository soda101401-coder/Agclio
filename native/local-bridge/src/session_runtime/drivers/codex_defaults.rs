//! Agclio-owned new-chat choices, never a substitute for Codex native settings.
use super::*;
use serde::{Deserialize,Serialize};
use std::{collections::BTreeMap,path::{Path,PathBuf},io};
static DEFAULTS_LOCK:Mutex<()>=Mutex::new(());
#[derive(Debug,Clone,Default,Deserialize,Serialize,PartialEq)]
#[serde(rename_all="camelCase")]
pub(super) struct ChatDefaults{pub model:Option<String>,pub effort:Option<String>,#[serde(default)]pub legacy_imported:bool}
fn storage_error(error:io::Error)->DriverError{DriverError::unavailable(format!("Codex defaults storage: {error}"))}
fn path(root:&Path,profile:&str)->Result<PathBuf,DriverError>{
 if !crate::session_runtime::types::valid_profile(profile){return Err(DriverError::bad_request("Invalid profile"));}
 let mut dir=root.canonicalize().map_err(storage_error)?;
 for part in [".agclio","codex-chat-defaults"]{dir.push(part);match std::fs::symlink_metadata(&dir){Ok(m) if m.is_dir()=>{},Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Ok(_)=>return Err(DriverError::bad_request("Invalid defaults directory")),Err(e)=>return Err(storage_error(e))}}
 let file=dir.join(format!("{profile}.json"));
 match std::fs::symlink_metadata(&file){Ok(m) if m.is_file() && m.len()<=1024*1024=>{},Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Ok(_)=>return Err(DriverError::bad_request("Invalid defaults file")),Err(e)=>return Err(storage_error(e))}
 Ok(file)
}
fn read(path:&Path)->Result<BTreeMap<String,ChatDefaults>,DriverError>{
 match std::fs::read(path){Ok(bytes)=>serde_json::from_slice(&bytes).map_err(|_|DriverError::unavailable("Codex defaults file is unreadable")),Err(e) if e.kind()==io::ErrorKind::NotFound=>Ok(BTreeMap::new()),Err(e)=>Err(storage_error(e))}
}
fn selected(v:&Value)->Result<Option<String>,DriverError>{
 if v.is_null(){return Ok(None);}
 let raw=v.as_str().ok_or_else(||DriverError::bad_request("Model or effort must be a string"))?.trim();
 if raw.len()>256||raw.chars().any(char::is_control){return Err(DriverError::bad_request("Invalid model or effort identifier"));}
 Ok((!raw.is_empty()).then(||raw.to_owned()))
}
fn merge(defaults:&mut ChatDefaults,action:&str,params:&Value)->Result<(),DriverError>{
 match action{
 "chat/defaults/read"=>{},
 "chat/defaults/update"=>{if let Some(v)=params.get("model"){defaults.model=selected(v)?;}if let Some(v)=params.get("effort"){defaults.effort=selected(v)?;}},
 "chat/defaults/importAndroidLegacy"=>{if !defaults.legacy_imported{if defaults.model.is_none(){defaults.model=selected(&params["model"])?;}if defaults.effort.is_none(){defaults.effort=selected(&params["effort"])?;}defaults.legacy_imported=true;}},
 _=>return Err(DriverError::bad_request("Unknown defaults action"))
 };Ok(())
}
impl CodexDriver{
 fn defaults_scope(&self,ctx:&DriverContext)->Result<(PathBuf,String),DriverError>{
  let root=self.store.sync().ok_or_else(||DriverError::unavailable("Codex product defaults require persistent storage"))?.home_dir();
  let runtime=match &self.source{CodexSource::Hosted(host)=>{let native=self.resolve_codex(ctx)?;host.runtime_for_generation(native.generation()).ok_or_else(||DriverError::conflict("Codex binding changed"))?},_=>"native".into()};
  Ok((path(root,&ctx.profile)?,runtime))
 }
 pub(super) fn chat_defaults(&self,ctx:&DriverContext)->Result<ChatDefaults,DriverError>{
  let (file,runtime)=self.defaults_scope(ctx)?;let _guard=DEFAULTS_LOCK.lock().unwrap_or_else(|e|e.into_inner());
  Ok(read(&file)?.remove(&runtime).unwrap_or_default())
 }
 pub(super) fn chat_defaults_action(&self,ctx:&DriverContext,action:&str,params:&Value)->Result<Value,DriverError>{
  let (file,runtime)=self.defaults_scope(ctx)?;let _guard=DEFAULTS_LOCK.lock().unwrap_or_else(|e|e.into_inner());let mut table=read(&file)?;
  let entry=table.entry(runtime.clone()).or_default();let before=entry.clone();merge(entry,action,params)?;let changed=before!=*entry;
  let result=serde_json::to_value(entry.clone()).map_err(|_|DriverError::internal("Cannot encode chat defaults"))?;
  if changed{crate::services::storage::write_json_atomic(&file,&table).map_err(storage_error)?;}
  Ok(result)
 }
 pub(super) async fn native_model_catalog(&self,ctx:&DriverContext,provider:Option<&str>)->Result<Vec<Value>,DriverError>{
  let mut models=Vec::new();let mut cursor=None::<String>;let mut seen=HashSet::new();
  loop{let mut params=json!({"limit":100});if let Some(token)=cursor.as_ref(){params["cursor"]=json!(token);}if let Some(provider)=provider{params["modelProvider"]=json!(provider);}
   let reply=self.rpc(ctx,"model/list",params,Duration::from_secs(30)).await?;let body=extract_rpc_result(&reply)?;
   let rows=body["data"].as_array().ok_or_else(||DriverError::internal("Invalid Codex model catalog"))?;
   models.extend(rows.iter().filter(|m|m["id"].as_str().is_some_and(|id|!id.is_empty())).cloned());
   cursor=body["nextCursor"].as_str().filter(|s|!s.is_empty()&&*s!="null").map(str::to_owned);if let Some(token)=cursor.as_ref(){if !seen.insert(token.clone()){return Err(DriverError::internal("Repeated Codex model cursor"));}}else{break;}
  }Ok(models)
 }
 pub(super) async fn apply_chat_defaults(&self,ctx:&DriverContext,params:&mut Value)->Result<(),DriverError>{
  let Ok(defaults)=self.chat_defaults(ctx)else{return Ok(())};
  if defaults.model.is_none()&&defaults.effort.is_none(){return Ok(());}
  let explicit_model=params["model"].as_str().or_else(||params["config"]["model"].as_str()).filter(|s|!s.is_empty()).map(str::to_owned);
  let models=self.native_model_catalog(ctx,params["modelProvider"].as_str()).await?;
  let selected=explicit_model.as_deref().or_else(||defaults.model.as_deref()).and_then(|id|models.iter().find(|m|m["id"]==id&&m["hidden"]!=true));
  let Some(selected)=selected else{return Ok(())};
  if explicit_model.is_none(){params["model"]=selected["id"].clone();}
  if params.get("effort").is_none() && params.get("reasoningEffort").is_none() && params["config"].get("model_reasoning_effort").is_none(){
   if let Some(effort)=defaults.effort.as_ref().filter(|e|selected["supportedReasoningEfforts"].as_array().is_some_and(|rows|rows.iter().any(|r|r["reasoningEffort"].as_str()==Some(e.as_str())))){
    if params["config"].is_null(){params["config"]=json!({});}
    if params["config"].is_object(){params["config"]["model_reasoning_effort"]=json!(effort);}
   }
  }Ok(())
 }
}
#[cfg(test)]mod tests{use super::*;
 #[test]fn legacy_import_is_once_and_never_imports_permissions(){let mut d=ChatDefaults::default();merge(&mut d,"chat/defaults/update",&json!({"model":"current"})).unwrap();merge(&mut d,"chat/defaults/importAndroidLegacy",&json!({"model":"old","effort":"high","permissionMode":"full"})).unwrap();assert_eq!(d.model.as_deref(),Some("current"));assert_eq!(d.effort.as_deref(),Some("high"));merge(&mut d,"chat/defaults/importAndroidLegacy",&json!({"effort":"low"})).unwrap();assert_eq!(d.effort.as_deref(),Some("high"));assert!(serde_json::to_value(d).unwrap().get("permissionMode").is_none());}
}
