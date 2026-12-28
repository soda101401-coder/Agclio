//! Native Hub plugin inventory, bundled Skill and marketplace actions.
//! Cloud remote plugins and CLI filesystem plugin commands are separate native contracts.
use super::*;
use super::mcp_actions::{resolve_owner,confirm_account,native_receipt};

enum ReplyKind { Inventory(&'static str), Mutation }

fn native_request(action:&str,params:&Value)->Result<(&'static str,Value,ReplyKind),DriverError>{
    match action {
        "GetAvailableCascadePlugins" => Ok(("GetAvailableCascadePlugins",json!({
            "metadata":{}, "os":params["os"].as_str().unwrap_or("linux"),
            "searchQuery":params["searchQuery"].as_str().unwrap_or("")
        }),ReplyKind::Inventory("plugins"))),
        "GetAllPlugins" => Ok(("GetAllPlugins",json!({}),ReplyKind::Inventory("plugins"))),
        "GetBuildWithGooglePlugins" => Ok(("GetBuildWithGooglePlugins",json!({}),ReplyKind::Inventory("plugins"))),
        "GetAllSkills" => {
            let mut body=json!({});
            if let Some(uris)=params.get("workspaceUris"){
                let rows=uris.as_array().filter(|rows|rows.iter().all(Value::is_string))
                    .ok_or_else(||DriverError::bad_request("Invalid AGY native Skill workspaces"))?;
                if !rows.is_empty(){body["workspaceUris"]=uris.clone();}
            }
            Ok(("GetAllSkills",body,ReplyKind::Inventory("skills")))
        }
        "DownloadBuildWithGooglePlugin"|"DeletePlugin" => {
            let id=params["pluginId"].as_str().filter(|id|!id.trim().is_empty())
                .ok_or_else(||DriverError::bad_request("Native AGY plugin ID missing"))?;
            let method=if action=="DeletePlugin"{"DeletePlugin"}else{"DownloadBuildWithGooglePlugin"};
            Ok((method,json!({"pluginId":id}),ReplyKind::Mutation))
        }
        _=>Err(DriverError::bad_request("Unknown native AGY plugin operation")),
    }
}

fn native_success(value:&Value)->Option<bool>{
    value.as_bool().or_else(||value.as_str().and_then(|s|match s{"true"=>Some(true),"false"=>Some(false),_=>None}))
}

fn unknown_mutation(mut error:DriverError)->DriverError{
    error.outcome=Some("unknown");
    error.message="Native AGY plugin mutation outcome unconfirmed; refresh inventory before retrying".into();
    error
}

pub(super) async fn execute(driver:&AgyDriver,ctx:&DriverContext,key:&SessionKey,action:&str,params:Value)->Result<Value,DriverError>{
    // These entrypoints describe the selected Hub/account rather than a cloud
    // conversation or a local filesystem plugin manifest.
    if !params["expectedAccount"].is_string() || !params["generation"].is_u64(){
        return Err(DriverError::conflict("Native AGY plugin owner must be confirmed"));
    }
    let (method,body,kind)=native_request(action,&params)?;
    let target=resolve_owner(driver,ctx,key,&params).await?;
    confirm_account(&target,&params).await?;
    driver.confirm_read_owner(ctx,&target).await?;
    match kind {
        ReplyKind::Inventory(field)=>{
            let mut receipt=native_receipt(&target,method,&body).await?;
            if receipt.get(field).is_some_and(|rows|!rows.is_array()){
                return Err(DriverError::unavailable("Invalid native AGY plugin inventory"));
            }
            if receipt.get(field).is_none(){receipt[field]=json!([]);}
            driver.confirm_read_owner(ctx,&target).await?;
            confirm_account(&target,&params).await?;
            Ok(receipt)
        }
        ReplyKind::Mutation=>{
            let receipt=native_receipt(&target,method,&body).await.map_err(unknown_mutation)?;
            let message=receipt["message"].as_str().unwrap_or("");
            match native_success(&receipt["success"]){
                Some(true)=>{},
                Some(false)=>return Err(DriverError::bad_request(if message.is_empty(){"Native AGY plugin rejected operation"}else{message})),
                None=>return Err(unknown_mutation(DriverError::unavailable("Missing AGY plugin receipt"))),
            }
            driver.confirm_read_owner(ctx,&target).await.map_err(unknown_mutation)?;
            // Only refresh once on this same Hub. The plugin mutation is already
            // confirmed; never submit it again because its reload is uncertain.
            let reload_confirmed=native_receipt(&target,"RefreshMcpServers",&json!({})).await.is_ok();
            driver.confirm_read_owner(ctx,&target).await.map_err(unknown_mutation)?;
            confirm_account(&target,&params).await.map_err(unknown_mutation)?;
            Ok(json!({"mutationConfirmed":true,"reloadConfirmed":reload_confirmed,"message":message}))
        }
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn native_plugin_requests_use_their_actual_contract_and_keep_workspace_scope(){
        let (method,body,_)=native_request("GetAllSkills",&json!({"workspaceUris":["file:///workspace"],"expectedAccount":"private","generation":1})).unwrap();
        assert_eq!(method,"GetAllSkills");assert_eq!(body,json!({"workspaceUris":["file:///workspace"]}));
        let (method,body,_)=native_request("DeletePlugin",&json!({"pluginId":"native-id","connectionId":"cloud-id"})).unwrap();
        assert_eq!(method,"DeletePlugin");assert_eq!(body,json!({"pluginId":"native-id"}));
        assert!(native_request("DeletePlugin",&json!({"connectionId":"cloud-id"})).is_err());
        assert_eq!(native_success(&json!(true)),Some(true));
        assert_eq!(native_success(&json!(false)),Some(false));
        assert_eq!(native_success(&Value::Null),None);
    }
}
