//! Shared Hub MCP row edits and native reload receipts. The physical storage
//! resolver and atomic write remain in agy_mcp_config.
use super::*;
use crate::{agy_hub_host::{live_endpoint, LiveHubEndpoint},agy_hub_rpc};
use serde::Deserialize;
use std::time::Duration;

const TIMEOUT:Duration=Duration::from_secs(15);

#[derive(Clone,Deserialize)]
#[serde(rename_all="camelCase")]
struct HubOwner { runtime_id:Option<String>, profile:String, generation:u64, expected_account:String }

#[derive(Clone,Deserialize)]
#[serde(tag="operation",rename_all="camelCase",rename_all_fields="camelCase")]
enum Mutation {
    Set{server_name:String, value:Value},
    Remove{server_name:String},
    Toggle{server_name:String, enabled:bool},
}

#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
pub(super) struct Intent {
    #[serde(flatten)] mutation:Mutation,
    expected_content:Option<String>,
    hub_owner:Option<HubOwner>,
    #[serde(default)] require_live_owner: bool,
}

impl Mutation {
    fn name(&self)->&str {
        match self {Self::Set{server_name,..}|Self::Remove{server_name}|Self::Toggle{server_name,..}=>server_name}
    }
}

fn conflict()->io::Error {io::Error::new(io::ErrorKind::AlreadyExists,"Original MCP configuration changed")}
fn invalid()->io::Error {io::Error::new(io::ErrorKind::InvalidData,"Invalid native MCP configuration intent")}

fn apply_row(mut current:Value, mutation:&Mutation)->io::Result<Value>{
    if mutation.name().trim().is_empty() || !valid_mcp_config(&current) {return Err(invalid());}
    let root=current.as_object_mut().ok_or_else(invalid)?;
    let servers=root.entry("mcpServers").or_insert_with(||json!({})).as_object_mut().ok_or_else(invalid)?;
    match mutation {
        Mutation::Set{server_name,value}=>{
            if !value.is_object(){return Err(invalid());}
            servers.insert(server_name.clone(),value.clone());
        }
        Mutation::Remove{server_name}=>{
            if servers.remove(server_name).is_none(){return Err(conflict());}
        }
        Mutation::Toggle{server_name,enabled}=>{
            if let Some(entry)=servers.get_mut(server_name).and_then(Value::as_object_mut) {
                entry.insert("disabled".into(),json!(!enabled));
            }
        }
    }
    Ok(current)
}

fn row<'a>(value:&'a Value,name:&str)->Option<&'a Value>{value.get("mcpServers")?.get(name)}
fn needs_toggle_write(row:&Value,enabled:bool)->bool {row["disabled"].as_bool().unwrap_or(false)==enabled}

fn expected(body:Option<String>)->Result<Option<Value>,Response>{
    body.map(|text|serde_json::from_str::<Value>(&text).ok().filter(valid_mcp_config)
        .ok_or_else(||mcp_error(StatusCode::BAD_REQUEST,"Invalid original MCP configuration"))).transpose()
}

fn confirm_same_endpoint(original:&LiveHubEndpoint,current:&LiveHubEndpoint)->bool{
    original.runtime_id==current.runtime_id && original.profile==current.profile &&
        original.generation==current.generation && original.base_url==current.base_url &&
        original.csrf==current.csrf && original.framed_header==current.framed_header
}

async fn bound_hub(access:&ConfigAccess,owner:&HubOwner)->Result<LiveHubEndpoint,String>{
    if owner.profile!=access.profile() || access.runtime().is_some_and(|id|owner.runtime_id.as_deref()!=Some(id)) {
        return Err("AGY MCP scope changed".into());
    }
    let endpoint=live_endpoint(owner.runtime_id.as_deref().or(access.runtime()),Some(owner.generation),Some(access.profile()))
        .await.ok_or("Native AGY Hub is unavailable")?;
    let port=endpoint.base_url.rsplit(':').next().and_then(|part|part.parse().ok())
        .ok_or("Native AGY Hub endpoint is unconfirmed")?;
    let (signed_in,identity,_)=agy_hub_rpc::auth(port,endpoint.framed_header.clone(),&endpoint.csrf,true)
        .await.map_err(|_|"Native AGY account observation failed")?;
    let actual=match signed_in {Some(true)=>identity.as_deref(),Some(false)=>Some("signed-out"),None=>None};
    if actual!=Some(owner.expected_account.as_str()){return Err("Native AGY account changed".into());}
    Ok(endpoint)
}

async fn native_command(endpoint:&LiveHubEndpoint,method:&str,body:&Value)->Result<(),String>{
    let receipt=agy_hub_rpc::unary_rpc_with_body(&endpoint.base_url,endpoint.framed_header.clone(),&endpoint.csrf,
        method,body,TIMEOUT).await?;
    if !receipt.is_object(){return Err("Native AGY MCP receipt is invalid".into());}
    Ok(())
}

fn unconfirmed(saved:bool,message:&str)->Response{
    (StatusCode::BAD_GATEWAY,Json(json!({"success":false,"saved":saved,"nativeConfirmed":false,
        "outcome":"unknown","error":message}))).into_response()
}
fn confirmed()->Response{
    Json(json!({"success":true,"nativeConfirmed":true})).into_response()
}

async fn mutate(access:ConfigAccess,intent:Intent)->Response{
    let old=match expected(intent.expected_content){Ok(v)=>v,Err(r)=>return r};
    let mutation=intent.mutation;
    if let Some(owner)=intent.hub_owner.as_ref() {
        if owner.profile!=access.profile() || access.runtime().is_some_and(|id|owner.runtime_id.as_deref()!=Some(id)) {
            return mcp_error(StatusCode::CONFLICT,"AGY MCP scope changed before edit");
        }
    }
    if let Mutation::Toggle{server_name,enabled}=&mutation {
        let Some(owner)=intent.hub_owner.as_ref() else {
            return mcp_error(StatusCode::CONFLICT,"Native AGY MCP connection is unconfirmed");
        };
        let initial=match access.run(|home|Ok(read_mcp_config(home)?.1)).await{
            Ok(v)=>v,Err(r)=>return r
        };
        if old.as_ref().is_some_and(|expected|expected!=&initial){return storage_error(conflict());}
        let endpoint=match bound_hub(&access,owner).await {
            Ok(ep)=>ep,Err(_)=>return mcp_error(StatusCode::CONFLICT,"Native AGY MCP connection changed")
        };
        if native_command(&endpoint,"ToggleMcpServer",&json!({"serverName":server_name,"enabled":enabled})).await.is_err(){
            return unconfirmed(false,"Native AGY MCP toggle outcome unconfirmed; refresh before retrying");
        }
        let next=match bound_hub(&access,owner).await{
            Ok(current) if confirm_same_endpoint(&endpoint,&current)=>current,
            _=>return unconfirmed(false,"Native AGY Hub changed after dispatch; refresh before retrying")
        };
        drop(next);
        let persist=mutation.clone();
        // Some AGY versions persist the toggle themselves. Only fill the missing
        // persisted bit using the original snapshot; never restore a deleted row.
        let result=access.run(move|home|{
            let (path,current)=read_mcp_config(home)?;
            let name=persist.name();
            let Mutation::Toggle{enabled,..}=&persist else {return Err(invalid());};
            if let Some(original)=row(&initial,name){
                let observed=row(&current,name).ok_or_else(conflict)?;
                let without_disabled=|value:&Value|{
                    let mut data=value.clone();
                    if let Some(o)=data.as_object_mut(){o.remove("disabled");}
                    data
                };
                if without_disabled(original)!=without_disabled(observed){return Err(conflict());}
                if !needs_toggle_write(observed,*enabled){return Ok(());}
                if current!=initial{return Err(conflict());}
                let updated=apply_row(current,&persist)?;
                write_mcp_config(&path,&updated)?;
                let observed=read_mcp_config(home)?.1;
                if row(&observed,name)!=row(&updated,name){return Err(conflict());}
            }
            Ok(())
        }).await;
        return if result.is_ok(){confirmed()}else{unconfirmed(false,"Native AGY toggle acknowledged, but persisted configuration is unconfirmed")};
    }

    // Team/marketplace edits belong to a specific live Hub/account. Resolve
    // that same endpoint before their disk mutation, then use it for reload.
    // Ordinary explicitly offline settings edits keep their separate contract.
    let pinned_endpoint=if intent.require_live_owner {
        let Some(owner)=intent.hub_owner.as_ref() else {
            return mcp_error(StatusCode::CONFLICT,"Native AGY MCP connection is unconfirmed");
        };
        match bound_hub(&access,owner).await {
            Ok(ep)=>Some(ep),Err(_)=>return mcp_error(StatusCode::CONFLICT,"Native AGY MCP connection changed")
        }
    } else {None};
    let edit=mutation.clone();
    let desired=match access.run(move|home|{
        let (path,current)=read_mcp_config(home)?;
        if old.as_ref().is_some_and(|expected|expected!=&current){return Err(conflict());}
        let updated=apply_row(current.clone(),&edit)?;
        if updated!=current{write_mcp_config(&path,&updated)?;}
        Ok(row(&updated,edit.name()).cloned())
    }).await{Ok(v)=>v,Err(r)=>return r};
    let Some(owner)=intent.hub_owner.as_ref() else{
        return unconfirmed(true,"Native MCP config saved, but Hub reload was not confirmed");
    };
    let endpoint=match pinned_endpoint {
        Some(ep)=>ep,
        None=>match bound_hub(&access,owner).await {
            Ok(ep)=>ep,Err(_)=>return unconfirmed(true,"Native MCP config saved, but its Hub changed before reload")
        }
    };
    if native_command(&endpoint,"RefreshMcpServers",&json!({})).await.is_err(){
        return unconfirmed(true,"Native MCP config saved, but Hub reload was not confirmed");
    }
    match bound_hub(&access,owner).await {
        Ok(current) if confirm_same_endpoint(&endpoint,&current)=>{},
        _=>return unconfirmed(true,"Native MCP config saved, but Hub owner changed after reload"),
    }
    let verification=access.run(move|home|{
        let current=read_mcp_config(home)?.1;
        if row(&current,mutation.name())!=desired.as_ref(){return Err(conflict());}
        Ok(())
    }).await;
    if verification.is_ok(){confirmed()}else{unconfirmed(true,"Native MCP config saved, but native configuration readback changed")}
}

pub(super) async fn perform(State(state):State<ConfigState>,headers:HeaderMap,Json(intent):Json<Intent>)->Response {
    let access=match ConfigAccess::resolve(state,headers).await{Ok(a)=>a,Err(r)=>return r};
    // Complete one admitted edit even if the original client cancels the HTTP
    // call. A disconnected caller must refresh, not resend an unknown intent.
    match tokio::spawn(mutate(access,intent)).await{
        Ok(response)=>response,Err(_)=>unconfirmed(false,"Native MCP mutation outcome unconfirmed; refresh before retrying")
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn row_edit_preserves_other_entries_and_top_level_configuration(){
        let base=json!({"mcpServers":{"keep":{"command":"keep"},"edit":{"command":"old"}},"other":true});
        let set=Mutation::Set{server_name:"edit".into(),value:json!({"command":"new","extension":{"opaque":true}})};
        let updated=apply_row(base.clone(),&set).unwrap();
        assert_eq!(updated["other"],base["other"]);assert_eq!(updated["mcpServers"]["keep"],base["mcpServers"]["keep"]);
        let removed=apply_row(updated,&Mutation::Remove{server_name:"edit".into()}).unwrap();
        assert_eq!(removed["mcpServers"],json!({"keep":{"command":"keep"}}));
        assert!(apply_row(removed,&Mutation::Remove{server_name:"edit".into()}).is_err());
    }
    #[test]
    fn toggle_touches_only_existing_user_row_and_keeps_unknown_fields(){
        let base=json!({"mcpServers":{"native":{"command":"old","extra":true}}});
        let toggle=Mutation::Toggle{server_name:"native".into(),enabled:false};
        assert!(needs_toggle_write(row(&base,"native").unwrap(),false));
        let updated=apply_row(base.clone(),&toggle).unwrap();
        assert_eq!(updated["mcpServers"]["native"],json!({"command":"old","extra":true,"disabled":true}));
        assert!(!needs_toggle_write(row(&updated,"native").unwrap(),false));
        let nonuser=Mutation::Toggle{server_name:"plugin".into(),enabled:false};
        assert_eq!(apply_row(base.clone(),&nonuser).unwrap(),base);
    }
}
