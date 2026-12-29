//! MCP configuration lives in Codex's native user layer, not the Android editor.

use super::{Codex, CodexDriver, DriverContext, DriverError, Duration, Value, extract_rpc_result, json};
use crate::codex_stdio::config_layer::{UserLayer, user_layer};
use std::future::Future;
use crate::session_runtime::shared_mcp_native::{NativeMcpIntent, NativeMcpRows, observation, matches_config as matches_effective};
use crate::session_runtime::types::ProviderId;

pub(super) const READ: &str = "mcp/config/read";
pub(super) const UPDATE: &str = "mcp/config/update";
pub(super) const SCOPE: &str = "mcp-settings";

pub(super) async fn on_binding(
    native: Codex,
    action: &str,
    params: Value,
) -> Result<Value, DriverError> {
    let dispatch = move |method: &'static str, params, limit| {
        let owner = native.clone();
        async move { owner.dispatch(method.to_owned(), params, limit).await }
    };
    if action == READ {
        return read_with(params, dispatch).await;
    }
    // Finish the bounded transaction on this exact process, even if the HTTP client leaves.
    tokio::spawn(update_with(params, dispatch))
        .await
        .unwrap_or_else(|_| Err(unconfirmed("Native Codex MCP outcome unconfirmed")))
}

pub(super) async fn read_with<F, Fut>(params: Value, mut dispatch: F) -> Result<Value, DriverError>
where
    F: FnMut(&'static str, Value, Duration) -> Fut,
    Fut: Future<Output = Value>,
{
    let include_user = params["includeUser"] == true;
    let mut request = json!({"includeLayers":include_user});
    if let Some(cwd) = params["cwd"].as_str() {
        request["cwd"] = json!(cwd);
    }
    let receipt = dispatch("config/read", request, Duration::from_secs(120)).await;
    let result = extract_rpc_result(&receipt)?;
    let effective = result["config"]["mcp_servers"].as_object();
    let user = if include_user {
        user_layer(&receipt).map(|layer| {
            layer.config["mcp_servers"]
                .as_object()
                .cloned()
                .unwrap_or_default()
        })
    } else {
        None
    };
    Ok(json!({"effective":effective.cloned().unwrap_or_default(),"user":user}))
}

pub(super) async fn update_with<F, Fut>(
    params: Value,
    mut dispatch: F,
) -> Result<Value, DriverError>
where
    F: FnMut(&'static str, Value, Duration) -> Fut,
    Fut: Future<Output = Value>,
{
    edit_fields(&params)?;
    let before=dispatch("config/read",json!({"includeLayers":true}),Duration::from_secs(10)).await;
    update_from(params,before,dispatch).await.map(|(receipt,_)|receipt)
}

fn edit_fields(params:&Value)->Result<(&str,&Value),DriverError>{
    let name = params["name"]
        .as_str()
        .filter(|value| !value.trim().is_empty())
        .ok_or_else(|| DriverError::bad_request("Missing MCP server name"))?;
    let proposed = params
        .get("value")
        .filter(|value| value.is_object() || value.is_null())
        .ok_or_else(|| DriverError::bad_request("Missing or invalid MCP configuration"))?;
    Ok((name,proposed))
}

async fn update_from<F,Fut>(params:Value,before:Value,mut dispatch:F)->Result<(Value,Value),DriverError>
where F:FnMut(&'static str,Value,Duration)->Fut,Fut:Future<Output=Value>{
    let (name,proposed)=edit_fields(&params)?;
    let read = json!({"includeLayers":true});
    let config = extract_rpc_result(&before)?;
    let user = user_layer(&before)
        .filter(|layer| layer.file.starts_with('/') && !layer.version.trim().is_empty())
        .ok_or_else(|| DriverError::conflict("当前服务未返回可确认的用户配置层。"))?;
    let old = server_in(&user, name).as_object();
    let effective = &config["config"]["mcp_servers"][name];
    if params["requireAbsent"] == true && (old.is_some() || !effective.is_null()) {
        return Err(DriverError::conflict("Native MCP name collision"));
    }
    if let Some(expected) = params.get("expectedExisting") {
        let expected = expected
            .as_object()
            .ok_or_else(|| DriverError::bad_request("Invalid native MCP configuration baseline"))?;
        if old != Some(expected) || !matches_effective(expected, effective) {
            return Err(DriverError::conflict("Native MCP configuration changed"));
        }
    }
    let replacement = if let Some(proposed) = proposed.as_object() {
        if old.is_none() {
            if params["editing"] == true {
                return Err(DriverError::conflict(
                    "该服务不属于用户配置层，请编辑其原生来源。",
                ));
            }
            if !effective.is_null() {
                return Err(DriverError::conflict(
                    "同名服务来自其他配置层，请使用不同名称。",
                ));
            }
        }
        // This editor owns the transport fields. Preserve unedited native
        // timeouts, tool filters, auth settings and future extension fields.
        let mut merged = old.cloned().unwrap_or_default();
        for field in ["command", "args", "env", "url", "http_headers"] {
            merged.remove(field);
        }
        merged.extend(proposed.clone());
        Value::Object(merged)
    } else {
        if old.is_none() {
            return Err(DriverError::conflict(
                "该服务不属于用户配置层，请编辑其原生来源。",
            ));
        }
        Value::Null
    };
    let write = dispatch("config/batchWrite", json!({
        "filePath": user.file,
        "expectedVersion": user.version,
        "reloadUserConfig": true,
        "edits":[{"keyPath":format!("mcp_servers.{}",json!(name)), "value": replacement, "mergeStrategy":"replace"}]
    }), Duration::from_secs(120)).await;
    let status = extract_rpc_result(&write)?["status"]
        .as_str()
        .filter(|status| matches!(*status, "ok" | "okOverridden"))
        .ok_or_else(|| unconfirmed("配置写入结果未知，请刷新。"))?;
    let reload = dispatch(
        "config/mcpServer/reload",
        json!({}),
        Duration::from_secs(120),
    )
    .await;
    if !extract_rpc_result(&reload)
        .map_err(|e| {
            unconfirmed(format!(
                "MCP 配置已写入，但原生重载未确认，请刷新：{}",
                e.message
            ))
        })?
        .is_object()
    {
        return Err(unconfirmed("MCP 配置已写入，但原生重载回执无效，请刷新。"));
    }
    let after = dispatch("config/read", read, Duration::from_secs(10)).await;
    extract_rpc_result(&after).map_err(|e| unconfirmed(e.message))?;
    if !user_layer(&after).is_some_and(|observed| {
        observed.file == user.file
            && observed.config.is_object()
            && observed
                .config
                .get("mcp_servers")
                .is_none_or(Value::is_object)
            && server_in(&observed, name) == &replacement
    }) {
        return Err(unconfirmed(
            "Native MCP user config readback did not confirm the write",
        ));
    }
    // This confirms the native user layer and reload receipt, not that an
    // overridden server is active or that its OAuth grant has completed.
    Ok((json!({"verified":true,"status":status}),after))
}


fn shared_observation(receipt:&Value,intent:&NativeMcpIntent,owner:&str)->Result<Value,DriverError>{
    let expected=intent.expected(ProviderId::Codex)?;
    let expected=expected.as_object().ok_or_else(||DriverError::bad_request("Invalid shared MCP config"))?;
    let result=extract_rpc_result(receipt)?;
    let effective=&result["config"]["mcp_servers"];
    let layer=user_layer(receipt);
    let (name,legacy)=intent.names()?;
    let native=[name.as_str(),legacy.as_str()].into_iter().find(|name|effective.get(name).is_some());
    let matched=native.is_some_and(|name|layer.as_ref().is_some_and(|layer|
        matches_effective(expected,server_in(layer,name))&&matches_effective(expected,&effective[name])));
    Ok(observation(native.is_some(),matched,matched,native,owner))
}

pub(super) async fn shared_with<F,Fut>(intent:NativeMcpIntent,owner:String,mut dispatch:F)->Result<Value,DriverError>
where F:FnMut(&'static str,Value,Duration)->Fut,Fut:Future<Output=Value>{
    let before=dispatch("config/read",json!({"includeLayers":true}),Duration::from_secs(if intent.operation=="observe"{120}else{10})).await;
    let observed=shared_observation(&before,&intent,&owner)?;
    if intent.operation=="observe"{return Ok(observed);}
    intent.validate_observation(observed["name"].as_str(),&owner)?;
    let params=match intent.operation.as_str(){
        "attach" if observed["present"]==false=>json!({"name":intent.names()?.0,"value":intent.expected(ProviderId::Codex)?,"requireAbsent":true}),
        "detach" if observed["present"]==true&&observed["matching"]==true&&observed["removable"]==true=>{
            let name=observed["name"].as_str().ok_or_else(||DriverError::conflict("Native MCP name unavailable"))?;
            let layer=user_layer(&before).ok_or_else(||DriverError::conflict("Native MCP user layer unavailable"))?;
            json!({"name":name,"value":null,"expectedExisting":server_in(&layer,name)})
        },
        _=>return Err(DriverError::conflict("Native MCP configuration changed")),
    };
    let (_,after)=update_from(params,before,dispatch).await?;
    shared_observation(&after,&intent,&owner).map_err(|_|unconfirmed("Native shared MCP readback unavailable"))
}

pub(super) async fn shared_for_driver(driver:&CodexDriver,ctx:&DriverContext,intent:NativeMcpIntent)->Result<Value,DriverError>{
    let scope=driver.ready_provider_context(ctx,intent.prepare).await?;
    let native=driver.resolve_codex(&scope)?;
    let result=shared_on_binding(native,intent).await?;
    driver.resolve_codex(&scope).map_err(|_|{let mut e=DriverError::unavailable("Native MCP owner changed; refresh");e.outcome=Some("unknown");e})?;
    Ok(result)
}

/// Evaluate every shared definition against one native user/effective-layer receipt.
pub(super) async fn shared_batch_with<F,Fut>(intents:Vec<NativeMcpIntent>,owner:String,mut dispatch:F)->Result<NativeMcpRows,DriverError>
where F:FnMut(&'static str,Value,Duration)->Fut,Fut:Future<Output=Value>{
    let before=dispatch("config/read",json!({"includeLayers":true}),Duration::from_secs(120)).await;
    // Reject an unconfirmed native config as a scope failure; each definition
    // still retains its independent name/config conflict.
    extract_rpc_result(&before)?;
    Ok(intents.iter().map(|intent|shared_observation(&before,intent,&owner)).collect())
}
pub(super) async fn shared_batch_for_driver(driver:&CodexDriver,ctx:&DriverContext,intents:Vec<NativeMcpIntent>)->Result<NativeMcpRows,DriverError>{
    let scope=driver.ready_provider_context(ctx,intents.iter().any(|intent|intent.prepare)).await?;
    let native=driver.resolve_codex(&scope)?;
    let owner=native.generation().to_string();
    let result=shared_batch_with(intents,owner.clone(),move|method,params,limit|{
        let native=native.clone();async move{native.dispatch(method.to_owned(),params,limit).await}
    }).await?;
    if driver.resolve_codex(&scope)?.generation().to_string()!=owner{return Err(DriverError::conflict("Native MCP owner changed; refresh"))}
    Ok(result)
}

async fn shared_on_binding(native:Codex,intent:NativeMcpIntent)->Result<Value,DriverError>{
    let owner=native.generation().to_string();
    if intent.operation!="observe"&&intent.expected_owner.as_deref()!=Some(owner.as_str()){
        return Err(DriverError::conflict("Native MCP owner changed"));
    }
    let write=intent.operation!="observe";
    let dispatch=move|method:&'static str,params,limit|{
        let native=native.clone();async move{native.dispatch(method.to_owned(),params,limit).await}
    };
    let task=shared_with(intent,owner,dispatch);
    if write {tokio::spawn(task).await.unwrap_or_else(|_|Err(unconfirmed("Native MCP outcome unknown")))} else {task.await}
}

fn server_in<'a>(layer: &UserLayer<'a>, name: &str) -> &'a Value {
    &layer.config["mcp_servers"][name]
}


fn unconfirmed(message: impl Into<String>) -> DriverError {
    let mut error = DriverError::internal(message);
    error.outcome = Some("unknown");
    error
}

#[cfg(test)]
#[path = "codex_mcp_config_tests.rs"]
mod tests;
