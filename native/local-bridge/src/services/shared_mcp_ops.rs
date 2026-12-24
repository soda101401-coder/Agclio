//! Shared registry grants and native readback transactions. No separate state or credential store.
use super::*;
use crate::session_runtime::{host_requests::HostRequest,types::{ProviderId,valid_profile}};
use axum::http::HeaderMap;

type Failure=(StatusCode,&'static str);
const CONFLICT:Failure=(StatusCode::CONFLICT,"Native MCP name/configuration conflict; no unverified native configuration modified");
const INVALID:Failure=(StatusCode::BAD_REQUEST,"Invalid shared MCP intent");
fn scope(profile:&str,runtime:&str)->bool{valid_profile(profile)&&!runtime.is_empty()&&!runtime.contains('|')&&!runtime.chars().any(char::is_control)}
fn scope_prefix(profile:&str,runtime:&str)->String{if profile=="default"{runtime.to_owned()}else{format!("profile:{profile}@{runtime}")}}
fn select_acp(catalog:&Value,profile:&str,runtime:&str)->Vec<Value>{
 let key=format!("{runtime}|ACP|profile:{profile}");let legacy=format!("{runtime}|ACP");
 catalog.as_array().into_iter().flatten().filter(|d|d["assignments"].as_array().is_some_and(|a|a.iter().any(|v|v.as_str()==Some(key.as_str())||(profile=="default"&&v.as_str()==Some(legacy.as_str()))))).cloned().collect()
}
pub(crate) fn assigned_acp(profile:&str,runtime:&str)->io::Result<Vec<Value>>{
 if !scope(profile,runtime){return Err(io::Error::new(io::ErrorKind::InvalidInput,"Invalid shared MCP scope"));}
 let Some(path)=std::env::var_os("AGCLIO_SHARED_MCP_CATALOG").map(PathBuf::from)else{return Ok(Vec::new())};
 if !path.is_absolute()||path.file_name().and_then(|s|s.to_str())!=Some("shared-mcp.json"){return Err(io::Error::other("Invalid shared MCP path"));}
 Ok(select_acp(&load(&path)?.0,profile,runtime))
}
pub(crate) fn validate_revealed_acp(before:&[Value],after:&[Value])->io::Result<()>{
 if before.len()!=after.len(){return Err(io::Error::other("Incomplete credential receipt"));}
 for (old,new) in before.iter().zip(after){if !valid_transport(new)||new.get("credential_v1").is_some()||["id","name","url","command","assignments"].iter().any(|k|old.get(*k)!=new.get(*k)){return Err(io::Error::other("Credential receipt changed registry identity"));}}
 Ok(())
}
pub(crate) fn merge_acp_servers(mut existing:Vec<Value>,definitions:&[Value],caps:u8)->Vec<Value>{
 let mut names:HashSet<String>=existing.iter().filter_map(|v|v["name"].as_str().map(str::to_owned)).collect();
 let strings=|v:&Value|->Vec<Value>{v.as_object().into_iter().flatten().map(|(k,x)|json!({"name":k,"value":x})).collect()};
 for def in definitions{
  let Some(name)=def["name"].as_str()else{continue};if names.contains(name){continue;}
  let wire=if let Some(url)=def["url"].as_str().filter(|u|!u.trim().is_empty()){
   let phone=url::Url::parse(url).is_ok_and(|u|u.scheme()=="http"&&u.host_str()==Some("127.0.0.1")&&u.path()=="/android"&&u.port().is_some())&&def["headers"].as_object().is_some_and(|h|h.len()==1&&h.iter().any(|(k,v)|k.eq_ignore_ascii_case("X-Device-Id")&&v.as_str().is_some_and(|s|s.len()>5)));
   let prefers_sse=url.split('?').next().unwrap_or_default().trim_end_matches('/').to_ascii_lowercase().ends_with("/sse");
   let transport=if prefers_sse&&caps&4!=0&&!phone{"sse"}else if caps&2!=0{"http"}else if caps&4!=0&&!phone{"sse"}else{continue};
   json!({"type":transport,"name":name,"url":url,"headers":strings(&def["headers"])})
  }else{if caps&1==0{continue;}let Some(command)=def["command"].as_array().filter(|a|!a.is_empty())else{continue};json!({"name":name,"command":command[0],"args":&command[1..],"env":strings(&def["env"])})};
  names.insert(name.to_owned());existing.push(wire);
 }
 existing
}
pub(super) fn credential_migration_only(old:&Value,next:&Value)->bool{
 use base64::Engine as _;
 let (Some(before),Some(after))=(old.as_array(),next.as_array())else{return false};if before.len()!=after.len(){return false;}
 let legacy=before.iter().any(|v|["headers","env"].iter().any(|k|v[*k].as_object().is_some_and(|m|!m.is_empty()))||v["credential_v1"].as_str().and_then(|s|base64::engine::general_purpose::STANDARD.decode(s).ok()).is_some_and(|v|v.first()==Some(&1)));
 legacy&&before.iter().zip(after).all(|(a,b)|["id","name","url","command","assignments"].iter().all(|k|a.get(*k)==b.get(*k)))
}
fn index(catalog:&Value,id:&str)->Option<usize>{catalog.as_array()?.iter().position(|v|v["id"].as_str()==Some(id))}
fn granted(def:&Value,key:&str)->bool{def["assignments"].as_array().is_some_and(|a|a.iter().any(|v|v.as_str()==Some(key)))}
fn set_grant(def:&mut Value,key:&str,enable:bool){let mut grants=def["assignments"].as_array().cloned().unwrap_or_default();grants.retain(|v|v.as_str()!=Some(key));if enable{grants.push(json!(key));}def["assignments"]=json!(grants);}
fn exact_profile(headers:&HeaderMap,profile:&str)->bool{super::super::storage::resolve_profile(headers).ok().as_deref()==Some(profile)}
fn save(state:&Catalog,catalog:&Value,revision:&str)->Result<String,Failure>{store(&state.path,Update{revision:revision.to_owned(),catalog:catalog.clone()}).map_err(|_|(StatusCode::BAD_REQUEST,"Cannot save shared MCP catalog"))?.ok_or((StatusCode::CONFLICT,"Shared MCP catalog changed; reload"))}
#[derive(Deserialize)]#[serde(rename_all="camelCase")]
pub(super) struct Change{revision:String,operation:String,id:String,#[serde(default)]definition:Value,#[serde(default)]profile:String,#[serde(default)]runtime_id:String,#[serde(default)]enabled:bool}
fn apply_change(catalog:&mut Value,change:&Change)->Result<(),Failure>{
 let i=index(catalog,&change.id);let list=catalog.as_array_mut().ok_or(INVALID)?;
 let unassigned=|v:&Value|v["assignments"].as_array().is_none_or(|a|a.is_empty());
 match change.operation.as_str(){
  "register"=>{if i.is_some()||change.definition["id"].as_str()!=Some(change.id.as_str())||!unassigned(&change.definition){return Err(INVALID)}let name=change.definition["name"].as_str().ok_or(INVALID)?;if list.iter().any(|v|v["name"].as_str().is_some_and(|s|s.eq_ignore_ascii_case(name))){return Err((StatusCode::CONFLICT,"A shared MCP with this name already exists"))}list.push(change.definition.clone());},
  "replaceUnassigned"=>{let item=list.get_mut(i.ok_or(INVALID)?).ok_or(INVALID)?;if !unassigned(item)||!unassigned(&change.definition)||item["id"]!=change.definition["id"]||item["name"]!=change.definition["name"]{return Err((StatusCode::CONFLICT,"Detach this MCP before changing it"))}*item=change.definition.clone();},
  "remove"=>{let i=i.ok_or(INVALID)?;if !unassigned(&list[i]){return Err((StatusCode::CONFLICT,"Detach this MCP from all runtimes before removing it"))}list.remove(i);},
  "assignAcp"=>{if !scope(&change.profile,&change.runtime_id){return Err(INVALID)}let def=list.get_mut(i.ok_or(INVALID)?).ok_or(INVALID)?;let key=format!("{}|ACP|profile:{}",change.runtime_id,change.profile);if change.profile=="default"{set_grant(def,&format!("{}|ACP",change.runtime_id),false);}set_grant(def,&key,change.enabled);},
  _=>return Err(INVALID)
 }
 validate(catalog).map_err(|_|INVALID)
}
pub(super) async fn change(State(state):State<Catalog>,headers:HeaderMap,Json(change):Json<Change>)->Response{
 let _lock=state.lock.clone().lock_owned().await;
 let result=(||{if !exact_profile(&headers,&change.profile){return Err((StatusCode::CONFLICT,"Shared MCP profile changed"))}let (mut catalog,revision)=load(&state.path).map_err(|_|(StatusCode::INTERNAL_SERVER_ERROR,"Cannot read shared MCP catalog"))?;if revision!=change.revision{return Err((StatusCode::CONFLICT,"Shared MCP catalog changed; reload"))}apply_change(&mut catalog,&change)?;let next=save(&state,&catalog,&revision)?;Ok::<_,Failure>(json!({"success":true,"catalog":catalog,"revision":next}))})();
 match result{Ok(v)=>response(StatusCode::OK,v),Err((status,msg))=>failure(status,msg)}
}
#[derive(Clone,Deserialize)]#[serde(rename_all="camelCase")]
pub(super) struct NativeAssignment {profile:String,runtime_id:String,provider:ProviderId,id:String,operation:String,#[serde(default)]enabled:bool,workspace:Option<String>,revision:Option<String>,replacement:Option<Value>,#[serde(skip)]target_path:Option<String>}
#[derive(Debug,Clone,Deserialize)]#[serde(rename_all="camelCase")]
struct Observation {present:bool,matching:bool,removable:bool,name:Option<String>,path:Option<String>,enabled:Option<bool>}
fn assignment_key(req:&NativeAssignment,actual:&Observation)->Option<String>{
 let prefix=scope_prefix(&req.profile,&req.runtime_id);let agent=req.provider.as_str().to_ascii_uppercase();
 if let Some(path)=actual.path.as_deref(){if req.provider!=ProviderId::Agy||!path.starts_with('/')||path.contains('|')||path.chars().any(char::is_control){return None}Some(format!("{prefix}|{agent}|native|{path}"))}else{Some(format!("{prefix}|{agent}"))}
}
fn state_for(tracked:bool,actual:&Observation)->&'static str{if !actual.present{if tracked{"MISSING"}else{"OFF"}}else if tracked&&actual.matching{"ASSIGNED"}else{"CONFLICT"}}
async fn observe(state:&Catalog,req:&NativeAssignment,def:&Value,operation:&str,previous:Option<&Observation>)->Result<Observation,Failure>{
 let broker=state.broker.as_ref().ok_or((StatusCode::SERVICE_UNAVAILABLE,"Native shared MCP host unavailable"))?;
 let result=broker.request(HostRequest{provider:req.provider,profile:req.profile.clone(),runtime_id:Some(req.runtime_id.clone()),conversation_id:None,kind:"sharedMcpNative".into(),intent:json!({"operation":operation,"definition":def,"workspace":req.workspace,"expectedName":previous.and_then(|v|v.name.as_deref()),"expectedPath":previous.and_then(|v|v.path.as_deref()),"enabled":req.enabled,"replacement":req.replacement,"targetPath":req.target_path})}).await.map_err(|e|(e.status,"Native shared MCP operation unconfirmed"))?;
 serde_json::from_value(result["observation"].clone()).map_err(|_|(StatusCode::SERVICE_UNAVAILABLE,"Native shared MCP readback unavailable"))
}
async fn replace_native(state:&Catalog,req:&NativeAssignment,catalog:&mut Value,index:usize,revision:&str,def:&Value)->Result<Value,Failure>{
 let invalid=(StatusCode::BAD_REQUEST,"Detach other native assignments before editing");if req.provider!=ProviderId::Agy{return Err(invalid)}
 let mut replacement=req.replacement.clone().ok_or(invalid)?;
 if replacement["id"]!=def["id"]||replacement["name"]!=def["name"]||replacement["assignments"].as_array().is_some_and(|a|!a.is_empty())||!valid_transport(&replacement)||replacement["url"].as_str().is_some_and(|u|!u.trim().is_empty())!=def["url"].as_str().is_some_and(|u|!u.trim().is_empty()){return Err(invalid)}
 let prefix=format!("{}|AGY|native|",scope_prefix(&req.profile,&req.runtime_id));let grants=def["assignments"].as_array().filter(|a|!a.is_empty()).ok_or(invalid)?;let mut plans=Vec::new();
 for grant in grants{let path=grant.as_str().and_then(|s|s.strip_prefix(&prefix)).filter(|p|p.starts_with('/')&&!p.contains('|')).ok_or(invalid)?;let mut plan=req.clone();plan.target_path=Some(path.to_owned());plan.replacement=Some(replacement.clone());let before=observe(state,&plan,def,"observe",None).await?;if before.path.as_deref()!=Some(path)||!before.present||!before.matching||assignment_key(&plan,&before).as_deref()!=grant.as_str(){return Err(CONFLICT)}plans.push((plan,before));}
 let mut written=Vec::new();let mut failed=None;
 for (plan,before) in plans{match observe(state,&plan,def,"replace",Some(&before)).await{Ok(after)if after.path==before.path&&after.present&&after.matching=>written.push((plan,after)),_=>{failed=Some((StatusCode::CONFLICT,"Native MCP update unconfirmed; refresh"));break;}}}
 if failed.is_none(){replacement["assignments"]=def["assignments"].clone();catalog[index]=replacement.clone();match save(state,catalog,revision){Ok(next)=>return Ok(json!({"success":true,"state":"ASSIGNED","revision":next,"nativeScope":true})),Err(e)=>failed=Some(e)}}
 // Roll back only native files whose write was confirmed. An unknown receipt is not retried.
 for (mut plan,after) in written.into_iter().rev(){plan.replacement=Some(def.clone());let _=observe(state,&plan,&replacement,"replace",Some(&after)).await;}
 Err(failed.unwrap_or(CONFLICT))
}
pub(super) async fn native_assignment(State(state):State<Catalog>,headers:HeaderMap,Json(req):Json<NativeAssignment>)->Response{
 let _lock=if req.operation=="inspect"{None}else{Some(state.lock.clone().lock_owned().await)};
 let result=async{
  if !exact_profile(&headers,&req.profile)||!scope(&req.profile,&req.runtime_id){return Err(INVALID)}
  let (mut catalog,mut revision)=load(&state.path).map_err(|_|(StatusCode::INTERNAL_SERVER_ERROR,"Cannot read shared MCP catalog"))?;
  if req.operation!="inspect"&&req.revision.as_deref()!=Some(revision.as_str()){return Err((StatusCode::CONFLICT,"Shared MCP catalog changed; reload"))}
  let i=index(&catalog,&req.id).ok_or((StatusCode::NOT_FOUND,"Shared MCP not found"))?;let def=catalog[i].clone();
  if req.operation=="replace"{return replace_native(&state,&req,&mut catalog,i,&revision,&def).await;}
  let before=observe(&state,&req,&def,"observe",None).await?;let key=assignment_key(&req,&before).ok_or(CONFLICT)?;let tracked=granted(&def,&key);
  let legacy=(req.profile=="default"&&req.workspace.is_none()&&before.path.is_some()).then(||format!("{}|AGY|acp",req.runtime_id)).filter(|k|granted(&def,k));let mut after=before.clone();
  match req.operation.as_str(){
   "inspect"=>{if load(&state.path).map_err(|_|(StatusCode::SERVICE_UNAVAILABLE,"Catalog unavailable"))?.1!=revision{return Err((StatusCode::CONFLICT,"Catalog changed; reload"));}},
   "assign" if req.enabled=>{if before.present{if !tracked||!before.matching{return Err(CONFLICT)}}else{if !tracked||legacy.is_some(){set_grant(&mut catalog[i],&key,true);if let Some(old)=legacy.as_deref(){set_grant(&mut catalog[i],old,false)}revision=save(&state,&catalog,&revision)?;}after=observe(&state,&req,&def,"attach",Some(&before)).await?;if assignment_key(&req,&after).as_deref()!=Some(key.as_str())||!after.present||!after.matching{return Err(CONFLICT)}}},
   "assign"=>{if before.present{if !tracked||!before.matching||!before.removable{return Err(CONFLICT)}after=observe(&state,&req,&def,"detach",Some(&before)).await?;if assignment_key(&req,&after).as_deref()!=Some(key.as_str())||after.present{return Err(CONFLICT)}}if tracked||legacy.is_some(){set_grant(&mut catalog[i],&key,false);if let Some(old)=legacy.as_deref(){set_grant(&mut catalog[i],old,false)}revision=save(&state,&catalog,&revision)?;}},
   "toggle"=>{if !tracked||!before.present||!before.matching||before.path.is_none(){return Err(CONFLICT)}after=observe(&state,&req,&def,"toggle",Some(&before)).await?;if assignment_key(&req,&after).as_deref()!=Some(key.as_str())||!after.present||!after.matching||after.enabled!=Some(req.enabled){return Err(CONFLICT)}},
   _=>return Err(INVALID)
  }
  Ok::<_,Failure>(json!({"success":true,"state":state_for(granted(&catalog[i],&key)||(req.operation=="inspect"&&legacy.is_some()&&!after.present),&after),"enabled":after.enabled,"nativeScope":after.path.is_some(),"revision":revision}))
 }.await;
 match result{Ok(v)=>response(StatusCode::OK,v),Err((status,msg))=>failure(status,msg)}
}
#[cfg(test)]mod tests{use super::*;
 #[test]fn external_grants_are_runtime_profile_transport_scoped(){
 let phone=json!({"id":"1234567890abcdef1234567890abcdef","name":"phone","url":"http://127.0.0.1:20817/android","headers":{"X-Device-Id":"fixture-device"},"assignments":["r|ACP|profile:work"]});let sse=json!({"id":"1234567890abcdef1234567890abcdea","name":"sse","url":"https://example.invalid/sse","assignments":["r|ACP|profile:work"]});let local=json!({"id":"1234567890abcdef1234567890abcdeb","name":"local","command":["tool"],"env":{"TOKEN":"test"},"assignments":["r|ACP"]});let catalog=json!([phone.clone(),sse.clone(),local.clone()]);assert_eq!(select_acp(&catalog,"work","r"),vec![phone.clone(),sse.clone()]);assert!(select_acp(&catalog,"personal","r").is_empty());assert!(select_acp(&catalog,"work","other").is_empty());assert_eq!(select_acp(&catalog,"default","r"),vec![local.clone()]);assert_eq!(merge_acp_servers(vec![],&[phone.clone(),sse.clone()],4)[0]["name"],"sse");assert_eq!(merge_acp_servers(vec![],&[phone.clone(),sse],6)[0]["type"],"http");assert_eq!(merge_acp_servers(vec![],&[local],1)[0]["env"][0]["value"],"test");let mut changed=phone.clone();changed["url"]=json!("https://other.invalid");assert!(validate_revealed_acp(&[phone],&[changed]).is_err());
 }
 #[test]fn typed_registry_keeps_identity_and_grants_authoritative(){let record=json!({"id":"1234567890abcdef1234567890abcdef","name":"native","url":"https://example.invalid/mcp","assignments":[]});let request=|op:&str,body:Value|serde_json::from_value::<Change>(json!({"revision":"rev","operation":op,"id":record["id"],"definition":body,"profile":"work","runtimeId":"r","enabled":true})).unwrap();let mut catalog=json!([]);apply_change(&mut catalog,&request("register",record.clone())).unwrap();assert!(apply_change(&mut catalog,&request("register",record.clone())).is_err());apply_change(&mut catalog,&request("assignAcp",Value::Null)).unwrap();assert!(apply_change(&mut catalog,&request("replaceUnassigned",record.clone())).is_err());assert!(apply_change(&mut catalog,&request("remove",Value::Null)).is_err());let mut revoke=request("assignAcp",Value::Null);revoke.enabled=false;apply_change(&mut catalog,&revoke).unwrap();apply_change(&mut catalog,&request("remove",Value::Null)).unwrap();assert_eq!(catalog,json!([]));}
 #[test]fn native_observation_never_adopts_untracked_or_foreign_profile(){let req=NativeAssignment{profile:"work".into(),runtime_id:"r".into(),provider:ProviderId::Codex,id:"fixture".into(),operation:"inspect".into(),enabled:false,workspace:None,revision:None,replacement:None,target_path:None};let seen=Observation{present:true,matching:true,removable:true,name:Some("native".into()),path:None,enabled:None};let key=assignment_key(&req,&seen).unwrap();let mut def=json!({"assignments":["r|CODEX"]});assert_eq!(state_for(granted(&def,&key),&seen),"CONFLICT");set_grant(&mut def,&key,true);assert_eq!(state_for(granted(&def,&key),&seen),"ASSIGNED");set_grant(&mut def,&key,false);assert_eq!(def["assignments"],json!(["r|CODEX"]));}
}
