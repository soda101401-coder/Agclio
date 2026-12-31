//! Shared registry grants and native readback transactions. No separate state or credential store.
use super::*;
use crate::session_runtime::{host_requests::HostRequest,types::{ProviderId,valid_profile}};
use axum::http::HeaderMap;

#[path="shared_mcp_builtin.rs"]
mod builtin;
pub(super) use builtin::BuiltinReceipts;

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
 let Some(path)=crate::bootstrap::shared_mcp_catalog()else{return Ok(Vec::new())};
 if !path.is_absolute()||path.file_name().and_then(|s|s.to_str())!=Some("shared-mcp.json"){return Err(io::Error::other("Invalid shared MCP path"));}
 Ok(select_acp(&load(&path)?.0,profile,runtime))
}
pub(crate) fn validate_revealed_acp(before:&[Value],after:&[Value])->io::Result<()>{
 if before.len()!=after.len(){return Err(io::Error::other("Incomplete credential receipt"));}
 for (old,new) in before.iter().zip(after){if !valid_transport(new)||new.get("credential_v1").is_some()||["id","name","url","command","assignments","targetScopes"].iter().any(|k|old.get(*k)!=new.get(*k)){return Err(io::Error::other("Credential receipt changed registry identity"));}}
 Ok(())
}
// A native session's explicit endpoint takes precedence over an automatic
// public system attachment, including role-locked or differently authorized
// entries. This is not an ownership or successful-connection receipt.
fn explicit_acp_workflow(left:&Value,right:&Value)->bool{
    matches!(left["type"].as_str(),Some("http"|"sse"))&&left["command"].is_null()
        && left["url"].as_str().is_some()&&left["url"]==right["url"]
}
pub(crate) fn merge_acp_servers(mut existing:Vec<Value>,definitions:&[Value],caps:u8)->Vec<Value>{
 let mut names:HashSet<String>=existing.iter().filter_map(|v|v["name"].as_str().map(str::to_owned)).collect();
 let strings=|v:&Value|->Vec<Value>{v.as_object().into_iter().flatten().map(|(k,x)|json!({"name":k,"value":x})).collect()};
 for def in definitions{
  let Some(name)=def["name"].as_str()else{continue};if names.contains(name){continue;}
  let workflow=builtin::workflow_identity(def);
  let wire=if let Some(url)=def["url"].as_str().filter(|u|!u.trim().is_empty()){
   // Built-in workflows are Streamable HTTP endpoints, not SSE.
   if workflow && caps&2==0 {continue;}
   let phone=url::Url::parse(url).is_ok_and(|u|u.scheme()=="http"&&u.host_str()==Some("127.0.0.1")&&u.path()=="/android"&&u.port().is_some())&&def["headers"].as_object().is_some_and(|h|h.len()==1&&h.iter().any(|(k,v)|k.eq_ignore_ascii_case("X-Device-Id")&&v.as_str().is_some_and(|s|s.len()>5)));
   let prefers_sse=url.split('?').next().unwrap_or_default().trim_end_matches('/').to_ascii_lowercase().ends_with("/sse");
   let transport=if prefers_sse&&caps&4!=0&&!phone{"sse"}else if caps&2!=0{"http"}else if caps&4!=0&&!phone{"sse"}else{continue};
   json!({"type":transport,"name":name,"url":url,"headers":strings(&def["headers"])})
  }else{if caps&1==0{continue;}let Some(command)=def["command"].as_array().filter(|a|!a.is_empty())else{continue};json!({"name":name,"command":command[0],"args":&command[1..],"env":strings(&def["env"])})};
  if workflow&&existing.iter().any(|native|explicit_acp_workflow(native,&wire)){continue;}
  names.insert(name.to_owned());existing.push(wire);
 }
 existing
}
pub(super) fn credential_migration_only(old:&Value,next:&Value)->bool{
 use base64::Engine as _;
 let (Some(before),Some(after))=(old.as_array(),next.as_array())else{return false};if before.len()!=after.len(){return false;}
 let legacy=before.iter().any(|v|["headers","env"].iter().any(|k|v[*k].as_object().is_some_and(|m|!m.is_empty()))||v["credential_v1"].as_str().and_then(|s|base64::engine::general_purpose::STANDARD.decode(s).ok()).is_some_and(|v|v.first()==Some(&1)));
 legacy&&before.iter().zip(after).all(|(a,b)|["id","name","url","command","assignments","targetScopes"].iter().all(|k|a.get(*k)==b.get(*k)))
}
fn index(catalog:&Value,id:&str)->Option<usize>{catalog.as_array()?.iter().position(|v|v["id"].as_str()==Some(id))}
fn granted(def:&Value,key:&str)->bool{def["assignments"].as_array().is_some_and(|a|a.iter().any(|v|v.as_str()==Some(key)))}
fn set_grant(def:&mut Value,key:&str,enable:bool){let mut grants=def["assignments"].as_array().cloned().unwrap_or_default();grants.retain(|v|v.as_str()!=Some(key));if enable{grants.push(json!(key));}def["assignments"]=json!(grants);}
fn exact_profile(headers:&HeaderMap,profile:&str)->bool{super::super::storage::resolve_profile(headers).ok().as_deref()==Some(profile)}
fn save(state:&Catalog,catalog:&Value,revision:&str)->Result<String,Failure>{store(&state.path,Update{revision:revision.to_owned(),catalog:catalog.clone()}).map_err(|_|(StatusCode::BAD_REQUEST,"Cannot save shared MCP catalog"))?.ok_or((StatusCode::CONFLICT,"Shared MCP catalog changed; reload"))}
#[derive(Debug,Clone,PartialEq,Eq,Hash,Deserialize,serde::Serialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
struct Target {provider:ProviderId, workspace:Option<String>}
#[derive(Debug,Clone,Deserialize,serde::Serialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
struct TargetScope {profile:String,runtime_id:String,provider:ProviderId,workspace:Option<String>,enabled:bool}
impl TargetScope {
    fn target(&self)->Target{Target{provider:self.provider,workspace:self.workspace.clone()}}
}
fn valid_target(target:&Target)->bool{
    target.workspace.as_ref().is_none_or(|w|target.provider==ProviderId::Agy && !w.is_empty() && w.len()<=4096 && !w.chars().any(char::is_control))
}
pub(super) fn valid_target_scopes(record:&Value)->bool{
    let Some(raw)=record.get("targetScopes")else{return true};
    let Ok(scopes)=serde_json::from_value::<Vec<TargetScope>>(raw.clone())else{return false};
    let mut keys=HashSet::new();
    scopes.iter().all(|s|scope(&s.profile,&s.runtime_id)&&valid_target(&s.target())&&keys.insert((s.profile.clone(),s.runtime_id.clone(),s.target())))
}
fn remember_target(record:&mut Value,profile:&str,runtime_id:&str,target:&Target,enabled:bool){
    let mut values=record["targetScopes"].as_array().cloned().unwrap_or_default();
    values.retain(|v|!(v["profile"].as_str()==Some(profile)&&v["runtimeId"].as_str()==Some(runtime_id)&&v["provider"].as_str()==Some(target.provider.as_str())&&v["workspace"].as_str()==target.workspace.as_deref()));
    values.push(json!(TargetScope{profile:profile.into(),runtime_id:runtime_id.into(),provider:target.provider,workspace:target.workspace.clone(),enabled}));
    record["targetScopes"]=json!(values);
}
fn no_target_scopes(record:&Value)->bool{record.get("targetScopes").is_none_or(|v|v.as_array().is_some_and(Vec::is_empty))}
#[derive(Deserialize)]#[serde(rename_all="camelCase")]
pub(super) struct Change{revision:String,operation:String,id:String,#[serde(default)]definition:Value,#[serde(default)]profile:String,#[serde(default)]runtime_id:String,#[serde(default)]enabled:bool}
fn apply_change(catalog:&mut Value,change:&Change)->Result<(),Failure>{
 let i=index(catalog,&change.id);let list=catalog.as_array_mut().ok_or(INVALID)?;
 let unassigned=|v:&Value|v["assignments"].as_array().is_none_or(|a|a.is_empty());
 match change.operation.as_str(){
  "register"=>{if builtin::reserved_id(&change.id)||i.is_some()||change.definition["id"].as_str()!=Some(change.id.as_str())||!unassigned(&change.definition)||!no_target_scopes(&change.definition){return Err(INVALID)}let name=change.definition["name"].as_str().ok_or(INVALID)?;if list.iter().any(|v|v["name"].as_str().is_some_and(|s|s.eq_ignore_ascii_case(name))){return Err((StatusCode::CONFLICT,"A shared MCP with this name already exists"))}list.push(change.definition.clone());},
  "replaceUnassigned"=>{let item=list.get_mut(i.ok_or(INVALID)?).ok_or(INVALID)?;if builtin::reserved_id(&change.id)||!unassigned(item)||!unassigned(&change.definition)||item["id"]!=change.definition["id"]||item["name"]!=change.definition["name"]{return Err((StatusCode::CONFLICT,"Detach this MCP before changing it"))}let old_scopes=item.get("targetScopes").cloned();*item=change.definition.clone();if let Some(v)=old_scopes{item["targetScopes"]=v;}else if let Some(obj)=item.as_object_mut(){obj.remove("targetScopes");}},
  "remove"=>{let i=i.ok_or(INVALID)?;if !unassigned(&list[i]){return Err((StatusCode::CONFLICT,"Detach this MCP from all runtimes before removing it"))}list.remove(i);},
  "assignAcp"=>{if !scope(&change.profile,&change.runtime_id){return Err(INVALID)}let def=list.get_mut(i.ok_or(INVALID)?).ok_or(INVALID)?;let key=format!("{}|ACP|profile:{}",change.runtime_id,change.profile);if change.profile=="default"{set_grant(def,&format!("{}|ACP",change.runtime_id),false);}set_grant(def,&key,change.enabled);remember_target(def,&change.profile,&change.runtime_id,&Target{provider:ProviderId::Acp,workspace:None},change.enabled);},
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
pub(super) struct NativeAssignment {profile:String,runtime_id:String,provider:ProviderId,id:String,operation:String,#[serde(default)]enabled:bool,workspace:Option<String>,revision:Option<String>,replacement:Option<Value>,#[serde(skip)]target_path:Option<String>,#[serde(skip)]builtin_global:bool}
#[derive(Debug,Clone,Deserialize)]#[serde(rename_all="camelCase")]
struct Observation {present:bool,matching:bool,removable:bool,name:Option<String>,path:Option<String>,enabled:Option<bool>,native_owner:Option<String>,#[serde(default)]covered_native:bool}
fn assignment_key(req:&NativeAssignment,actual:&Observation)->Option<String>{
 let prefix=scope_prefix(&req.profile,&req.runtime_id);let agent=req.provider.as_str().to_ascii_uppercase();
 if let Some(path)=actual.path.as_deref(){if req.provider!=ProviderId::Agy||!path.starts_with('/')||path.contains('|')||path.chars().any(char::is_control){return None}Some(format!("{prefix}|{agent}|native|{path}"))}else{Some(format!("{prefix}|{agent}"))}
}
fn state_for(tracked:bool,actual:&Observation)->&'static str{if !actual.present{if tracked{"MISSING"}else{"OFF"}}else if tracked&&actual.matching{"ASSIGNED"}else{"CONFLICT"}}
fn native_core(state:&Catalog,req:&NativeAssignment)->bool{
    state.runtime.as_ref().and_then(|runtime|runtime.driver(req.provider).ok())
        .is_some_and(|driver|driver.handles_shared_mcp_native())
}
async fn reveal_native_definition(state:&Catalog,req:&NativeAssignment,def:&Value)->Result<Value,Failure>{
    reveal_native_definitions(state,req,std::slice::from_ref(def)).await
}
async fn reveal_native_definitions(state:&Catalog,req:&NativeAssignment,defs:&[Value])->Result<Value,Failure>{
    // One authenticated host callback proves the actual selected profile and
    // runtime access; Android keeps the Keystore secret. No native business
    // execution crosses this callback.
    let broker=state.broker.as_ref().ok_or((StatusCode::SERVICE_UNAVAILABLE,"Native shared MCP credential host unavailable"))?;
    let receipt=broker.request(HostRequest{provider:req.provider,profile:req.profile.clone(),runtime_id:Some(req.runtime_id.clone()),
        conversation_id:None,kind:"sharedMcpCredentials".into(),intent:json!({"definitions":defs})}).await
        .map_err(|e|(e.status,"Shared MCP credential receipt unavailable"))?;
    if receipt["runtimeId"].as_str()!=Some(req.runtime_id.as_str()){return Err(CONFLICT)}
    let after=receipt["definitions"].as_array().ok_or(CONFLICT)?;
    validate_revealed_acp(defs,after).map_err(|_|CONFLICT)?;
    Ok(receipt)
}
async fn observe(state:&Catalog,req:&NativeAssignment,def:&Value,operation:&str,previous:Option<&Observation>,host_metadata:Option<&Value>)->Result<Observation,Failure>{
 if native_core(state,req){
    let runtime=state.runtime.as_ref().ok_or(INVALID)?;
    let value=runtime.dispatch_shared_mcp_native(&req.profile,&req.runtime_id,req.provider,
        crate::session_runtime::shared_mcp_native::NativeMcpIntent{definition:def.clone(),operation:operation.into(),
            expected_name:previous.and_then(|v|v.name.clone()),expected_owner:previous.and_then(|v|v.native_owner.clone()),
            prepare:operation=="observe"&&(req.operation!="inspect"||req.provider==ProviderId::Dsh)&&!req.builtin_global,host_metadata:host_metadata.map(|receipt|json!({"opencodeConfig":receipt["opencodeConfig"]})).unwrap_or(Value::Null)}).await
        .map_err(|e|(e.status,"Native shared MCP operation unconfirmed"))?;
    let observed:Observation=serde_json::from_value(value).map_err(|_|(StatusCode::SERVICE_UNAVAILABLE,"Native shared MCP readback unavailable"))?;
    if observed.native_owner.is_none()||previous.is_some_and(|before|before.native_owner!=observed.native_owner){return Err(CONFLICT)}
    return Ok(observed)
 }
 let broker=state.broker.as_ref().ok_or((StatusCode::SERVICE_UNAVAILABLE,"Native shared MCP host unavailable"))?;
 let result=broker.request(HostRequest{provider:req.provider,profile:req.profile.clone(),runtime_id:Some(req.runtime_id.clone()),conversation_id:None,kind:"sharedMcpNative".into(),intent:json!({"operation":operation,"definition":def,"workspace":req.workspace,"expectedName":previous.and_then(|v|v.name.as_deref()),"expectedPath":previous.and_then(|v|v.path.as_deref()),"enabled":req.enabled,"replacement":req.replacement,"targetPath":req.target_path,"reconcileBuiltin":req.builtin_global&&req.operation=="assign"&&req.enabled})}).await.map_err(|e|(e.status,"Native shared MCP operation unconfirmed"))?;
 serde_json::from_value(result["observation"].clone()).map_err(|_|(StatusCode::SERVICE_UNAVAILABLE,"Native shared MCP readback unavailable"))
}
async fn replace_native(state:&Catalog,req:&NativeAssignment,catalog:&mut Value,index:usize,revision:&str,def:&Value)->Result<Value,Failure>{
 let invalid=(StatusCode::BAD_REQUEST,"Detach other native assignments before editing");if req.provider!=ProviderId::Agy{return Err(invalid)}
 let mut replacement=req.replacement.clone().ok_or(invalid)?;
 if builtin::reserved_id(&req.id)||replacement["id"]!=def["id"]||replacement["name"]!=def["name"]||replacement["assignments"].as_array().is_some_and(|a|!a.is_empty())||!valid_transport(&replacement)||replacement["url"].as_str().is_some_and(|u|!u.trim().is_empty())!=def["url"].as_str().is_some_and(|u|!u.trim().is_empty()){return Err(invalid)}
 let prefix=format!("{}|AGY|native|",scope_prefix(&req.profile,&req.runtime_id));let grants=def["assignments"].as_array().filter(|a|!a.is_empty()).ok_or(invalid)?;let mut plans=Vec::new();
 for grant in grants{let path=grant.as_str().and_then(|s|s.strip_prefix(&prefix)).filter(|p|p.starts_with('/')&&!p.contains('|')).ok_or(invalid)?;let mut plan=req.clone();plan.target_path=Some(path.to_owned());plan.replacement=Some(replacement.clone());let before=observe(state,&plan,def,"observe",None,None).await?;if before.path.as_deref()!=Some(path)||!before.present||!before.matching||assignment_key(&plan,&before).as_deref()!=grant.as_str(){return Err(CONFLICT)}plans.push((plan,before));}
 let mut written=Vec::new();let mut failed=None;
 for (plan,before) in plans{match observe(state,&plan,def,"replace",Some(&before),None).await{Ok(after)if after.path==before.path&&after.present&&after.matching=>written.push((plan,after)),_=>{failed=Some((StatusCode::CONFLICT,"Native MCP update unconfirmed; refresh"));break;}}}
 if failed.is_none(){replacement["assignments"]=def["assignments"].clone();if let Some(v)=def.get("targetScopes"){replacement["targetScopes"]=v.clone();}else if let Some(obj)=replacement.as_object_mut(){obj.remove("targetScopes");}catalog[index]=replacement.clone();match save(state,catalog,revision){Ok(next)=>return Ok(json!({"success":true,"state":"ASSIGNED","revision":next,"nativeScope":true})),Err(e)=>failed=Some(e)}}
 // Roll back only native files whose write was confirmed. An unknown receipt is not retried.
 for (mut plan,after) in written.into_iter().rev(){plan.replacement=Some(def.clone());let _=observe(state,&plan,&replacement,"replace",Some(&after),None).await;}
 Err(failed.unwrap_or(CONFLICT))
}
// The catalog transaction lock is held by the caller. Persist candidate state
// before publishing it in memory, so a failed CAS cannot corrupt later targets.
fn commit_catalog(state:&Catalog,catalog:&mut Value,revision:&mut String,next:Value)->Result<(),Failure>{
    let new_revision=save(state,&next,revision)?;
    *catalog=next; *revision=new_revision; Ok(())
}
async fn apply_native_assignment(state:&Catalog,req:&NativeAssignment,catalog:&mut Value,revision:&mut String)->Result<Value,Failure>{
    let i=index(catalog,&req.id).ok_or((StatusCode::NOT_FOUND,"Shared MCP not found"))?;
    let def=catalog[i].clone();
    if req.operation=="replace"{return replace_native(state,req,catalog,i,revision,&def).await;}
    let revealed=if native_core(state,req){Some(reveal_native_definition(state,req,&def).await?)}else{None};
    let native_def=revealed.as_ref().map(|receipt|&receipt["definitions"][0]).unwrap_or(&def);
    let before=observe(state,req,native_def,"observe",None,revealed.as_ref()).await?;
    if req.builtin_global&&before.path.is_some(){return Err(CONFLICT)}
    let key=assignment_key(req,&before).ok_or(CONFLICT)?;
    let tracked=granted(&def,&key);
    if req.builtin_global&&req.operation=="assign"&&req.enabled&&!tracked&&before.covered_native&&before.present
        &&before.enabled!=Some(false)&&(builtin::workflow_identity(&def)
            ||req.provider==ProviderId::Agy&&builtin::system_identity(&def)&&before.name.as_deref()==Some("web_preview_mcp")){
        // Existing canonical native attachment belongs to its original owner.
        // It covers this capability but is deliberately not a catalog grant.
        return Ok(json!({"success":true,"state":"NATIVE_PRESENT","enabled":before.enabled,"nativeScope":false,"revision":revision}));
    }
    let legacy=(req.profile=="default"&&req.workspace.is_none()&&before.path.is_some()).then(||format!("{}|AGY|acp",req.runtime_id)).filter(|k|granted(&def,k));
    let mut after=before.clone();
    match req.operation.as_str(){
        "inspect"=>{if load(&state.path).map_err(|_|(StatusCode::SERVICE_UNAVAILABLE,"Catalog unavailable"))?.1!=*revision{return Err((StatusCode::CONFLICT,"Catalog changed; reload"));}},
        "assign" if req.enabled=>{
            if before.present {
                if !tracked||!before.matching{return Err(CONFLICT)}
            } else {
                if !tracked||legacy.is_some(){
                    let mut next=catalog.clone(); set_grant(&mut next[i],&key,true);
                    if let Some(old)=legacy.as_deref(){set_grant(&mut next[i],old,false);}
                    commit_catalog(state,catalog,revision,next)?;
                }
                after=observe(state,req,native_def,"attach",Some(&before),revealed.as_ref()).await?;
                if assignment_key(req,&after).as_deref()!=Some(key.as_str()) || (after.present&&!after.matching){return Err(CONFLICT)}
            }
        },
        "assign"=>{
            if before.present {
                if !tracked||!before.matching||!before.removable{return Err(CONFLICT)}
                after=observe(state,req,native_def,"detach",Some(&before),revealed.as_ref()).await?;
                if assignment_key(req,&after).as_deref()!=Some(key.as_str())||after.present{return Err(CONFLICT)}
            }
            if tracked||legacy.is_some(){
                let mut next=catalog.clone();set_grant(&mut next[i],&key,false);
                if let Some(old)=legacy.as_deref(){set_grant(&mut next[i],old,false);}
                commit_catalog(state,catalog,revision,next)?;
            }
        },
        "toggle"=>{
            if !tracked||!before.present||!before.matching||before.path.is_none(){return Err(CONFLICT)}
            after=observe(state,req,native_def,"toggle",Some(&before),revealed.as_ref()).await?;
            if assignment_key(req,&after).as_deref()!=Some(key.as_str())||!after.present||!after.matching||after.enabled!=Some(req.enabled){return Err(CONFLICT)}
        },
        _=>return Err(INVALID)
    }
    project_assignment(req,&catalog[i],revision,&after,&key,legacy.is_some())
}
fn project_assignment(req:&NativeAssignment,def:&Value,revision:&str,after:&Observation,key:&str,legacy:bool)->Result<Value,Failure>{
    // A user's desired target without an actual native grant is not ownership.
    // Only a confirmed absent config is shown as missing rather than off.
    let desired_missing=req.operation=="inspect"&&!after.present&&def["targetScopes"].as_array().is_some_and(|rows|rows.iter().any(|v|
        v["profile"].as_str()==Some(req.profile.as_str())&&v["runtimeId"].as_str()==Some(req.runtime_id.as_str())&&
        v["provider"].as_str()==Some(req.provider.as_str())&&v["workspace"].as_str()==req.workspace.as_deref()&&v["enabled"]==true));
    Ok(json!({"success":true,"state":state_for(desired_missing||granted(def,key)||(req.operation=="inspect"&&legacy&&!after.present),after),"enabled":after.enabled,"nativeScope":after.path.is_some(),"revision":revision}))
}
#[derive(Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
pub(super) struct BatchInspect{profile:String,runtime_id:String,provider:ProviderId,workspace:Option<String>,revision:String,ids:Vec<String>}
async fn inspect_batch(state:&Catalog,headers:&HeaderMap,batch:BatchInspect)->Result<Value,Failure>{
    if !exact_profile(headers,&batch.profile)||!scope(&batch.profile,&batch.runtime_id)
        ||batch.ids.is_empty()||batch.ids.iter().collect::<HashSet<_>>().len()!=batch.ids.len()
        ||!valid_target(&Target{provider:batch.provider,workspace:batch.workspace.clone()}){return Err(INVALID)}
    let (mut catalog,mut revision)=load(&state.path).map_err(|_|(StatusCode::SERVICE_UNAVAILABLE,"Catalog unavailable"))?;
    if revision!=batch.revision{return Err((StatusCode::CONFLICT,"Catalog changed; reload"))}
    let defs=batch.ids.iter().map(|id|index(&catalog,id).map(|i|catalog[i].clone()).ok_or(INVALID)).collect::<Result<Vec<_>,_>>()?;
    let request=|id:String|NativeAssignment{profile:batch.profile.clone(),runtime_id:batch.runtime_id.clone(),
        provider:batch.provider,id,operation:"inspect".into(),enabled:false,workspace:batch.workspace.clone(),
        revision:Some(batch.revision.clone()),replacement:None,target_path:None,builtin_global:false};
    let row=|id:&str,result:Result<Value,Failure>|{
        let mut value=result.unwrap_or_else(|(status,_)|json!({"state":failure_state(status),"enabled":null,"nativeScope":false}));
        value["id"]=json!(id);value
    };
    let mut rows=Vec::with_capacity(defs.len());
    let runtime=state.runtime.as_ref();
    if runtime.and_then(|r|r.driver(batch.provider).ok()).is_some_and(|d|d.handles_shared_mcp_batch()){
        let req=request(batch.ids[0].clone());
        let receipt=reveal_native_definitions(state,&req,&defs).await?;
        let revealed=receipt["definitions"].as_array().ok_or(CONFLICT)?;
        let intents=revealed.iter().map(|def|crate::session_runtime::shared_mcp_native::NativeMcpIntent{
            definition:def.clone(),operation:"observe".into(),expected_name:None,expected_owner:None,
            prepare:batch.provider==ProviderId::Dsh,host_metadata:json!({"opencodeConfig":receipt["opencodeConfig"]})}).collect();
        let actual=runtime.ok_or(INVALID)?.dispatch_shared_mcp_batch(&batch.profile,&batch.runtime_id,batch.provider,intents).await
            .map_err(|e|(e.status,"Native shared MCP batch unconfirmed"))?;
        if actual.len()!=defs.len(){return Err(CONFLICT)}
        for ((id,def),value) in batch.ids.iter().zip(&defs).zip(actual){
            let result=value.map_err(|e|(e.status,"Native shared MCP row unavailable")).and_then(|value|{
                let after:Observation=serde_json::from_value(value).map_err(|_|(StatusCode::SERVICE_UNAVAILABLE,"Native shared MCP readback unavailable"))?;
                if after.native_owner.is_none(){return Err(CONFLICT)}
                let req=request(id.clone());
                let key=assignment_key(&req,&after).ok_or(CONFLICT)?;
                project_assignment(&req,def,&revision,&after,&key,false)
            });
            rows.push(row(id,result));
        }
    }else{
        // Preserve provider-specific legacy observation where there is no equivalent bulk native read.
        for id in &batch.ids{rows.push(row(id,apply_native_assignment(state,&request(id.clone()),&mut catalog,&mut revision).await));}
    }
    if load(&state.path).map_err(|_|(StatusCode::SERVICE_UNAVAILABLE,"Catalog unavailable"))?.1!=batch.revision{return Err((StatusCode::CONFLICT,"Catalog changed; reload"))}
    Ok(json!({"success":true,"revision":revision,"rows":rows}))
}
pub(super) async fn native_batch(State(state):State<Catalog>,headers:HeaderMap,Json(batch):Json<BatchInspect>)->Response{
    match inspect_batch(&state,&headers,batch).await{Ok(v)=>response(StatusCode::OK,v),Err((status,msg))=>failure(status,msg)}
}
pub(super) async fn native_assignment(State(state):State<Catalog>,headers:HeaderMap,Json(req):Json<NativeAssignment>)->Response{
    let _lock=if req.operation=="inspect"{None}else{Some(state.lock.clone().lock_owned().await)};
    let result=async{
        if !exact_profile(&headers,&req.profile)||!scope(&req.profile,&req.runtime_id){return Err(INVALID)}
        let (mut catalog,mut revision)=load(&state.path).map_err(|_|(StatusCode::INTERNAL_SERVER_ERROR,"Cannot read shared MCP catalog"))?;
        if req.operation!="inspect"&&req.revision.as_deref()!=Some(revision.as_str()){return Err((StatusCode::CONFLICT,"Shared MCP catalog changed; reload"))}
        let mut receipt=apply_native_assignment(&state,&req,&mut catalog,&mut revision).await?;
        if req.operation=="assign"{
            let i=index(&catalog,&req.id).ok_or(INVALID)?;
            let mut next=catalog.clone();
            remember_target(&mut next[i],&req.profile,&req.runtime_id,&Target{provider:req.provider,workspace:req.workspace.clone()},req.enabled);
            commit_catalog(&state,&mut catalog,&mut revision,next)?;
            receipt["revision"]=json!(revision);
        }
        Ok::<_,Failure>(receipt)
    }.await;
    match result{Ok(v)=>response(StatusCode::OK,v),Err((status,msg))=>failure(status,msg)}
}
#[derive(Deserialize)] #[serde(rename_all="camelCase",deny_unknown_fields)]
pub(super) struct Manage {revision:String,profile:String,runtime_id:String,id:String,operation:String,#[serde(default)]definition:Value,targets:Vec<Target>,#[serde(default)]owner_epoch:String}
fn failure_state(status:StatusCode)->&'static str{
    match status{StatusCode::CONFLICT=>"CONFLICT",StatusCode::UNAUTHORIZED|StatusCode::FORBIDDEN=>"PENDING_AUTHORIZATION",_=>"UNAVAILABLE"}
}
fn valid_manage_targets(targets:&[Target])->bool{
    let mut seen=HashSet::new();targets.len()<=32&&targets.iter().all(|v|valid_target(v)&&seen.insert(v.clone()))
}
async fn run_manage(state:&Catalog,headers:&HeaderMap,request:Manage)->Result<Value,Failure>{
    let _lock=state.lock.clone().lock_owned().await;
    if !exact_profile(headers,&request.profile)||!scope(&request.profile,&request.runtime_id)||!valid_manage_targets(&request.targets){return Err(INVALID)}
    if request.operation=="reconcileBuiltin"{return builtin::reconcile(state,request).await;}
    if !request.owner_epoch.is_empty(){return Err(INVALID)}
    let enabling=match request.operation.as_str(){"add"|"enable"=>true,"disable"=>false,_=>return Err(INVALID)};
    if request.operation!="add"&&(!request.definition.is_null()||request.targets.is_empty()){return Err(INVALID)}
    let (mut catalog,mut revision)=load(&state.path).map_err(|_|(StatusCode::INTERNAL_SERVER_ERROR,"Cannot read shared MCP catalog"))?;
    if revision!=request.revision{return Err((StatusCode::CONFLICT,"Shared MCP catalog changed; reload"))}
    let mut next=catalog.clone();
    if request.operation=="add"{
        apply_change(&mut next,&Change{revision:revision.clone(),operation:"register".into(),id:request.id.clone(),definition:request.definition,profile:request.profile.clone(),runtime_id:request.runtime_id.clone(),enabled:false})?;
    }
    let i=index(&next,&request.id).ok_or((StatusCode::NOT_FOUND,"Shared MCP not found"))?;
    for target in &request.targets{
        remember_target(&mut next[i],&request.profile,&request.runtime_id,target,enabling);
    }
    if next!=catalog{commit_catalog(state,&mut catalog,&mut revision,next)?;}
    let mut results=Vec::new();
    for target in request.targets{
        let result=if target.provider==ProviderId::Acp{
            let mut next=catalog.clone();
            let change=Change{revision:revision.clone(),operation:"assignAcp".into(),id:request.id.clone(),definition:Value::Null,profile:request.profile.clone(),runtime_id:request.runtime_id.clone(),enabled:enabling};
            apply_change(&mut next,&change).and_then(|()|commit_catalog(state,&mut catalog,&mut revision,next)).map(|()|json!({"state":if enabling{"NEXT_SESSION"}else{"OFF"},"enabled":enabling}))
        }else{
            let req=NativeAssignment{profile:request.profile.clone(),runtime_id:request.runtime_id.clone(),provider:target.provider,id:request.id.clone(),operation:"assign".into(),enabled:enabling,workspace:target.workspace.clone(),revision:None,replacement:None,target_path:None,builtin_global:false};
            let mut result=apply_native_assignment(state,&req,&mut catalog,&mut revision).await;
            if enabling&&result.as_ref().is_ok_and(|r|r["state"]=="ASSIGNED"&&r["nativeScope"]==true&&r["enabled"]==false){
                let mut toggle=req; toggle.operation="toggle".into();
                result=apply_native_assignment(state,&toggle,&mut catalog,&mut revision).await;
            }
            result
        };
        let mut row=match result{Ok(value)=>json!({"state":value["state"],"enabled":value["enabled"]}),Err((status,message))=>json!({"state":failure_state(status),"enabled":null,"error":message})};
        row["provider"]=json!(target.provider); row["workspace"]=json!(target.workspace);
        results.push(row);
    }
    Ok(json!({"success":true,"catalog":catalog,"revision":revision,"results":results}))
}
pub(super) async fn manage(State(state):State<Catalog>,headers:HeaderMap,Json(request):Json<Manage>)->Response{
    match run_manage(&state,&headers,request).await{Ok(v)=>response(StatusCode::OK,v),Err((status,msg))=>failure(status,msg)}
}
#[cfg(test)]mod tests{use super::*;
 #[test]
 fn acp_builtin_workflows_do_not_fabricate_sse_connections(){
    use crate::session_runtime::shared_mcp_native::{VIDEO_BUILTIN_ID,NOVEL_BUILTIN_ID};
    let definitions=vec![
        json!({"id":VIDEO_BUILTIN_ID,"name":"agclio-video","url":"http://127.0.0.1:1234/api/mcp/video","headers":{"x-ag000000000000_9qx":"1"}}),
        json!({"id":NOVEL_BUILTIN_ID,"name":"agclio-novel-memory","url":"http://127.0.0.1:1234/api/mcp/novel-memory","headers":{"x-ag000000000000_9qx":"1"}}),
        json!({"id":"1234567890abcdef1234567890abcdea","name":"sse","url":"https://example.invalid/sse"}),
    ];
    assert!(builtin::workflow_identity(&definitions[0]));
    assert!(builtin::workflow_identity(&definitions[1]));
    let sse=merge_acp_servers(Vec::new(),&definitions,4);
    assert_eq!(sse,vec![json!({"type":"sse","name":"sse","url":"https://example.invalid/sse","headers":[]})]);
    let both=merge_acp_servers(Vec::new(),&definitions,6);
    assert_eq!(both[0]["type"],"http");
    assert_eq!(both[1]["type"],"http");
    assert_eq!(both[2]["type"],"sse");
    let explicit=vec![json!({"type":"http","name":"locked","url":definitions[1]["url"],"headers":[{"name":"X-Agclio-Novel-Role","value":"writer"}]})];
    let merged=merge_acp_servers(explicit.clone(),&definitions,6);
    assert_eq!(merged[0],explicit[0]);
    assert_eq!(merged.len(),3);
 }

 #[tokio::test]async fn inspect_batch_is_revision_bound_and_does_not_commit(){
    let tmp=tempfile::tempdir().unwrap();let path=tmp.path().join("shared-mcp.json");
    let state=Catalog{path:path.clone(),lock:Arc::new(tokio::sync::Mutex::new(())),broker:None,runtime:None,builtin_receipts:Default::default()};
    let mut headers=HeaderMap::new();headers.insert("x-agclio-persistence-environment","work".parse().unwrap());
    let id="1234567890abcdef1234567890abcdef";
    let defs=json!([{"id":id,"name":"fixture","url":"https://example.invalid/mcp","assignments":[]}]);
    let rev=save(&state,&defs,&load(&path).unwrap().1).unwrap();
    let req=|revision:String,ids:Vec<String>|BatchInspect{profile:"work".into(),runtime_id:"r".into(),provider:ProviderId::Codex,workspace:None,revision,ids};
    assert!(inspect_batch(&state,&headers,req("stale".into(),vec![id.into()])).await.is_err());
    assert!(inspect_batch(&state,&headers,req(rev.clone(),vec![id.into(),id.into()])).await.is_err());
    let value=inspect_batch(&state,&headers,req(rev.clone(),vec![id.into()])).await.unwrap();
    assert_eq!(value["rows"][0]["state"],"UNAVAILABLE");
    assert_eq!(value["revision"],rev);assert_eq!(load(&path).unwrap(),(defs,rev));
 }
 #[tokio::test]async fn batch_register_and_scope_enable_are_one_catalog_owner(){
    let tmp=tempfile::tempdir().unwrap(); let path=tmp.path().join("shared-mcp.json");
    let state=Catalog{path:path.clone(),lock:Arc::new(tokio::sync::Mutex::new(())),broker:None,runtime:None,builtin_receipts:Default::default()};
    let revision=load(&path).unwrap().1;
    let mut headers=HeaderMap::new();headers.insert("x-agclio-persistence-environment","work".parse().unwrap());
    let id="1234567890abcdef1234567890abcdef";
    let definition=json!({"id":id,"name":"fixture","url":"https://example.invalid/mcp","assignments":[]});
    let targets=vec![Target{provider:ProviderId::Acp,workspace:None},Target{provider:ProviderId::Codex,workspace:None}];
    let add=Manage{revision,profile:"work".into(),runtime_id:"app:linux:debian".into(),id:id.into(),operation:"add".into(),definition,targets:targets.clone(),owner_epoch:String::new()};
    let value=run_manage(&state,&headers,add).await.unwrap();
    assert_eq!(value["results"][0]["state"],"NEXT_SESSION");
    assert_eq!(value["results"][1]["state"],"UNAVAILABLE");
    let record=&load(&path).unwrap().0[0];assert_eq!(record["targetScopes"].as_array().unwrap().len(),2);
    assert_eq!(select_acp(&json!([record]),"work","app:linux:debian").len(),1);
    assert!(select_acp(&json!([record]),"default","app:linux:debian").is_empty());
    let disable=Manage{revision:value["revision"].as_str().unwrap().into(),profile:"work".into(),runtime_id:"app:linux:debian".into(),id:id.into(),operation:"disable".into(),definition:Value::Null,targets:vec![targets[0].clone()],owner_epoch:String::new()};
    let value=run_manage(&state,&headers,disable).await.unwrap();assert_eq!(value["results"][0]["state"],"OFF");
    let record=&value["catalog"][0];assert!(select_acp(&value["catalog"],"work","app:linux:debian").is_empty());
    assert!(record["targetScopes"].as_array().unwrap().iter().any(|v|v["provider"]=="acp"&&v["enabled"]==false));
    assert!(record["targetScopes"].as_array().unwrap().iter().any(|v|v["provider"]=="codex"&&v["enabled"]==true));
    assert!(!valid_manage_targets(&vec![targets[0].clone(),targets[0].clone()]));
 }

 #[tokio::test]async fn batch_reads_native_receipts_and_never_adopts_an_unowned_entry(){
    use crate::session_runtime::host_requests::HostRequests;
    let host=HostRequests::new("a".repeat(64)).unwrap();
    let routes:Router<()> = host.routes();
    let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base=format!("http://{}",listener.local_addr().unwrap());
    let server=tokio::spawn(async move{axum::serve(listener,routes).await.unwrap()});
    let http=reqwest::Client::builder().no_proxy().timeout(std::time::Duration::from_secs(5)).build().unwrap();
    let tmp=tempfile::tempdir().unwrap();let path=tmp.path().join("shared-mcp.json");
    let state=Catalog{path:path.clone(),lock:Arc::new(tokio::sync::Mutex::new(())),broker:Some(host),runtime:None,builtin_receipts:Default::default()};
    let mut headers=HeaderMap::new();headers.insert("x-agclio-persistence-environment","work".parse().unwrap());
    let id="1234567890abcdef1234567890abcdef";
    let req=Manage{revision:load(&path).unwrap().1,profile:"work".into(),runtime_id:"runtime-a".into(),id:id.into(),operation:"add".into(),definition:json!({"id":id,"name":"fixture","url":"https://example.invalid/mcp","assignments":[]}),targets:vec![Target{provider:ProviderId::Codex,workspace:None},Target{provider:ProviderId::Claude,workspace:None}],owner_epoch:String::new()};
    let runner=tokio::spawn(async move{run_manage(&state,&headers,req).await});
    for (provider,operation,present,matching) in [("codex","observe",false,false),("codex","attach",true,true),("claude","observe",true,true)]{
        let result=http.post(format!("{base}/api/local/session-host/next")).header("x-agclio-host-control","a".repeat(64)).json(&json!({})).send().await.unwrap().json::<Value>().await.unwrap();
        let item=&result["item"];let request=&item["request"];
        assert_eq!(request["provider"],provider);assert_eq!(request["profile"],"work");assert_eq!(request["runtimeId"],"runtime-a");assert_eq!(request["intent"]["operation"],operation);
        let observation=json!({"present":present,"matching":matching,"removable":matching,"name":if present{Some("agclio_fixture")}else{None},"path":null,"enabled":null});
        let body=json!({"requestId":item["requestId"],"success":true,"result":{"runtimeId":"runtime-a","observation":observation}});
        let receipt=http.post(format!("{base}/api/local/session-host/receipt")).header("x-agclio-host-control","a".repeat(64)).json(&body).send().await.unwrap().json::<Value>().await.unwrap();assert_eq!(receipt["accepted"],true);
    }
    let value=tokio::time::timeout(std::time::Duration::from_secs(5),runner).await.unwrap().unwrap().unwrap();
    assert_eq!(value["results"][0]["state"],"ASSIGNED");assert_eq!(value["results"][1]["state"],"CONFLICT");
    let record=&load(&path).unwrap().0[0];assert!(granted(record,"profile:work@runtime-a|CODEX"));assert!(!granted(record,"profile:work@runtime-a|CLAUDE"));
    assert_eq!(record["targetScopes"].as_array().unwrap().len(),2);server.abort();
 }
 #[test]fn external_grants_are_runtime_profile_transport_scoped(){
 let phone=json!({"id":"1234567890abcdef1234567890abcdef","name":"phone","url":"http://127.0.0.1:20817/android","headers":{"X-Device-Id":"fixture-device"},"assignments":["r|ACP|profile:work"]});let sse=json!({"id":"1234567890abcdef1234567890abcdea","name":"sse","url":"https://example.invalid/sse","assignments":["r|ACP|profile:work"]});let local=json!({"id":"1234567890abcdef1234567890abcdeb","name":"local","command":["tool"],"env":{"TOKEN":"test"},"assignments":["r|ACP"]});let catalog=json!([phone.clone(),sse.clone(),local.clone()]);assert_eq!(select_acp(&catalog,"work","r"),vec![phone.clone(),sse.clone()]);assert!(select_acp(&catalog,"personal","r").is_empty());assert!(select_acp(&catalog,"work","other").is_empty());assert_eq!(select_acp(&catalog,"default","r"),vec![local.clone()]);assert_eq!(merge_acp_servers(vec![],&[phone.clone(),sse.clone()],4)[0]["name"],"sse");assert_eq!(merge_acp_servers(vec![],&[phone.clone(),sse],6)[0]["type"],"http");assert_eq!(merge_acp_servers(vec![],&[local],1)[0]["env"][0]["value"],"test");let mut changed=phone.clone();changed["url"]=json!("https://other.invalid");assert!(validate_revealed_acp(&[phone],&[changed]).is_err());
 }
 #[test]fn typed_registry_keeps_identity_and_grants_authoritative(){let record=json!({"id":"1234567890abcdef1234567890abcdef","name":"native","url":"https://example.invalid/mcp","assignments":[]});let request=|op:&str,body:Value|serde_json::from_value::<Change>(json!({"revision":"rev","operation":op,"id":record["id"],"definition":body,"profile":"work","runtimeId":"r","enabled":true})).unwrap();let mut catalog=json!([]);apply_change(&mut catalog,&request("register",record.clone())).unwrap();assert!(apply_change(&mut catalog,&request("register",record.clone())).is_err());apply_change(&mut catalog,&request("assignAcp",Value::Null)).unwrap();assert!(apply_change(&mut catalog,&request("replaceUnassigned",record.clone())).is_err());assert!(apply_change(&mut catalog,&request("remove",Value::Null)).is_err());let mut revoke=request("assignAcp",Value::Null);revoke.enabled=false;apply_change(&mut catalog,&revoke).unwrap();apply_change(&mut catalog,&request("remove",Value::Null)).unwrap();assert_eq!(catalog,json!([]));}
 #[test]fn native_observation_never_adopts_untracked_or_foreign_profile(){let req=NativeAssignment{profile:"work".into(),runtime_id:"r".into(),provider:ProviderId::Codex,id:"fixture".into(),operation:"inspect".into(),enabled:false,workspace:None,revision:None,replacement:None,target_path:None,builtin_global:false};let seen=Observation{present:true,matching:true,removable:true,name:Some("native".into()),path:None,enabled:None,native_owner:None,covered_native:false};let key=assignment_key(&req,&seen).unwrap();let mut def=json!({"assignments":["r|CODEX"]});assert_eq!(state_for(granted(&def,&key),&seen),"CONFLICT");set_grant(&mut def,&key,true);assert_eq!(state_for(granted(&def,&key),&seen),"ASSIGNED");set_grant(&mut def,&key,false);assert_eq!(def["assignments"],json!(["r|CODEX"]));}
}
