//! Unary MCP commands go to the selected native Hub; no disk editing here.
use super::*;

pub(super) async fn execute(
    driver: &AgyDriver, ctx: &DriverContext, key: &SessionKey, action: &str, params: Value,
) -> Result<Value, DriverError> {
    let oauth = matches!(action,"PrepareMcpOAuth"|"CompleteMcpOAuth"|"complete_mcp_oauth");
    if oauth && (!params["expectedAccount"].is_string() || !params["generation"].is_u64()) {
        return Err(DriverError::conflict("Native MCP authorization owner must be reviewed"));
    }
    let (method, body) = if oauth {("GetMcpServerStates",json!({}))} else {request(action, &params)?};
    let target = resolve_owner(driver,ctx,key,&params).await?;
    confirm_account(&target, &params).await?;
    driver.confirm_read_owner(ctx, &target).await?;
    let mut receipt = native_receipt(&target, method, &body).await?;
    let completing = oauth && action != "PrepareMcpOAuth";
    if oauth {
        let name = params["serverName"].as_str().filter(|s| !s.trim().is_empty())
            .ok_or_else(|| DriverError::bad_request("Native MCP server name missing"))?;
        let url = oauth_url(&receipt,name)?;
        if completing {
            if params["expectedAuthUrl"].as_str()!=Some(url) {
                return Err(DriverError::conflict("Native MCP authorization challenge changed"));
            }
            let code=params["authorizationCode"].as_str().map(str::trim)
                .filter(|s| !s.is_empty() && s.len()<=4096 && !s.contains("://") &&
                    !s.chars().any(|c|c.is_whitespace()||c.is_control()))
                .ok_or_else(||DriverError::bad_request("Invalid native MCP authorization code"))?;
            driver.confirm_read_owner(ctx,&target).await?;
            confirm_account(&target,&params).await?;
            driver.rpc(&target,"CompleteMcpOAuth",&json!({"serverName":name,"authorizationCode":code}),DEFAULT_RPC_TIMEOUT)
                .await.map_err(unknown_oauth)?;
            receipt=json!({"confirmed":true});
        } else { receipt=json!({"authUrl":url}); }
    }
    // A mutation may have reached the original Hub; a changed owner invalidates
    // its receipt, never authorizes replay on the new owner.
    let observed=async {
        driver.confirm_read_owner(ctx, &target).await?;
        confirm_account(&target, &params).await
    }.await;
    if completing { observed.map_err(unknown_oauth)?; } else { observed?; }
    Ok(receipt)
}


pub(super) async fn resolve_owner(driver:&AgyDriver,ctx:&DriverContext,key:&SessionKey,params:&Value)->Result<AgyHubTarget,DriverError>{
    let target = if ctx.runtime_selection().is_none() && !params["runtimeId"].is_string()
        && key.conversation_id == "provider-defaults" && key.profile == ctx.profile
        && params["generation"].is_u64()
        && driver.persisted_binding(key).is_none()
        && !driver.session_configs.lock().unwrap_or_else(|e| e.into_inner())
            .get(key).is_some_and(|config| config.discovered_hub.is_some())
    {
        // A desktop settings caller can pin the sole native Hub without a
        // cascade. Never bypass an existing session owner, even for this key.
        let target = driver.resolve_target(ctx, params).await?;
        if target.runtime_binding.as_ref().is_none_or(|(_, generation)|
            Some(*generation) != params["generation"].as_u64()) {
            return Err(DriverError::conflict("AGY MCP Hub generation changed"));
        }
        target
    } else {
        // The catalog resolver verifies either the persisted/discovered native
        // session owner or an explicit runtime; it refuses unowned requests.
        driver.resolve_catalog_target(ctx, key, &params).await?
    };
    Ok(target)
}

fn unknown_oauth(mut error:DriverError)->DriverError{
    error.outcome=Some("unknown");
    error.message="Native MCP authorization outcome unconfirmed; refresh before retrying".into();
    error
}

fn oauth_url<'a>(receipt:&'a Value,name:&str)->Result<&'a str,DriverError>{
    let rows=receipt["states"].as_array().ok_or_else(||DriverError::unavailable("Native MCP state unavailable"))?;
    let mut matching=rows.iter().filter(|row|row.pointer("/spec/serverName").and_then(Value::as_str)==Some(name));
    let native=matching.next().ok_or_else(||DriverError::conflict("Native MCP server changed"))?;
    if matching.next().is_some(){return Err(DriverError::conflict("Native MCP server ambiguous"));}
    let plugin=native["needsPluginSignIn"].as_bool().or_else(||native["needsPluginSignIn"].as_str().map(|s|s.eq_ignore_ascii_case("true"))).unwrap_or(false);
    if plugin{return Err(DriverError::conflict("This plugin requires its native plugin authorization"));}
    let raw=native["authUrl"].as_str().filter(|s|!s.trim().is_empty()&&s.len()<=8192)
        .ok_or_else(||DriverError::unavailable("Native MCP authorization URL missing"))?;
    let url=reqwest::Url::parse(raw).map_err(|_|DriverError::unavailable("Native MCP authorization URL invalid"))?;
    if url.scheme()!="https"||url.host_str().is_none()||!url.username().is_empty()||url.password().is_some(){
        return Err(DriverError::unavailable("Native MCP authorization URL invalid"));
    }
    Ok(raw)
}

fn request(action: &str, params: &Value) -> Result<(&'static str, Value), DriverError> {
    let name = || params["serverName"].as_str().filter(|name| !name.trim().is_empty());
    match action {
        "GetMcpServerStates" | "get_mcp_server_states" => Ok(("GetMcpServerStates", json!({}))),
        "ToggleMcpServer" | "toggle_mcp_server" => Ok(("ToggleMcpServer", json!({
            "serverName": name().ok_or_else(|| DriverError::bad_request("ToggleMcpServer requires serverName"))?,
            "enabled": params["enabled"].as_bool().ok_or_else(|| DriverError::bad_request("ToggleMcpServer requires enabled"))?,
        }))),
        "RefreshMcpServers" | "refresh_mcp_servers" => {
            let mut body = json!({});
            if let Some(shallow) = params["shallow"].as_bool() { body["shallow"] = json!(shallow); }
            if let Some(name) = name() { body["serverName"] = json!(name); }
            Ok(("RefreshMcpServers", body))
        }
        _ => Err(DriverError::bad_request("Unknown native MCP operation")),
    }
}

pub(super) async fn confirm_account(target: &AgyHubTarget, params: &Value) -> Result<(), DriverError> {
    // Older explicitly scoped session clients don't send an observed account.
    let Some(expected) = params.get("expectedAccount") else { return Ok(()); };
    let expected = expected.as_str().ok_or_else(|| DriverError::bad_request("Invalid AGY MCP account"))?;
    let port = target.base_url.rsplit(':').next().and_then(|part| part.parse().ok())
        .ok_or_else(|| DriverError::unavailable("AGY MCP Hub endpoint is unconfirmed"))?;
    let (signed_in, identity, _) = agy_hub_rpc::auth(port, target.framed_header.clone(), &target.csrf, true)
        .await.map_err(|_| DriverError::unavailable("AGY MCP account observation failed"))?;
    let actual = match signed_in {
        Some(true) => identity.as_deref(),
        Some(false) => Some("signed-out"),
        None => None,
    };
    if actual != Some(expected) { return Err(DriverError::conflict("AGY MCP account changed")); }
    Ok(())
}

pub(super) async fn native_receipt(target: &AgyHubTarget, method: &str, body: &Value) -> Result<Value, DriverError> {
    let mut receipt = agy_hub_rpc::unary_rpc_with_body(
        &target.base_url, target.framed_header.clone(), &target.csrf, method, body, DEFAULT_RPC_TIMEOUT,
    ).await.map_err(map_rpc_error)?;
    if !receipt.is_object() || (method == "GetMcpServerStates" && receipt.get("states").is_some_and(|states| !states.is_array())) {
        return Err(DriverError::unavailable("Invalid native AGY MCP response"));
    }
    if method == "GetMcpServerStates" && receipt.get("states").is_none() {
        // This is the Proto3 default only after receiving an actual response message.
        receipt["states"] = json!([]);
    }
    Ok(receipt)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{body::Bytes, extract::State, routing::post, Router};
    use std::sync::{Arc, Mutex};

    async fn mock_native_mcp(
        State(calls): State<Arc<Mutex<Vec<Value>>>>, bytes: Bytes,
    ) -> Vec<u8> {
        let value: Value = serde_json::from_slice(&bytes[5..]).unwrap();
        calls.lock().unwrap().push(value.clone());
        let mut wire = Vec::new();
        if value["serverName"] != "disconnected" {
            let answer = if value.get("serverName").is_some() { json!({}) } else { json!({
                "states":[{"spec":{"serverName":"live", "serverUrl":"https://tools.example.test/mcp",
                    "headers":{"X-Example":"opaque"}, "env":{"TOKEN":"unchanged"}},
                    "tools":[{"name":"probe","jsonSchemaString":"{}"}],
                    "serverInfo":{"version":"1.2"},"status":"MCP_SERVER_STATUS_READY"}],
            }) };
            let body = serde_json::to_vec(&answer).unwrap();
            wire.push(0);
            wire.extend((body.len() as u32).to_be_bytes());
            wire.extend(body);
        }
        let status: &[u8] = if value["serverName"] == "denied" { b"grpc-status: 7\r\n" } else { b"grpc-status: 0\r\n" };
        wire.push(0x80);
        wire.extend((status.len() as u32).to_be_bytes());
        wire.extend(status);
        wire
    }

    #[test]
    fn oauth_requires_exact_native_challenge_and_no_plugin_override(){
        let mut receipt=json!({"states":[{"spec":{"serverName":"a"},"authUrl":"https://example.test/oauth?nonce=1"}]});
        assert_eq!(oauth_url(&receipt,"a").unwrap(),"https://example.test/oauth?nonce=1");
        assert!(oauth_url(&receipt,"b").is_err());
        receipt["states"][0]["needsPluginSignIn"]=json!(true);
        assert!(oauth_url(&receipt,"a").is_err());
        receipt["states"][0]["needsPluginSignIn"]=json!(false);
        receipt["states"][0]["authUrl"]=json!("https://embedded:secret@example.test/oauth");
        assert!(oauth_url(&receipt,"a").is_err());
        receipt["states"][0]["authUrl"]=json!("https://example.test/oauth?nonce=1");
        let duplicate=receipt["states"][0].clone();
        receipt["states"].as_array_mut().unwrap().push(duplicate);
        assert!(oauth_url(&receipt,"a").is_err());
    }

    #[tokio::test]
    async fn native_mcp_unary_preserves_wire_fields_and_does_not_fake_a_receipt() {
        let calls = Arc::new(Mutex::new(Vec::new()));
        let app = Router::new().route("/{*path}", post(mock_native_mcp)).with_state(calls.clone());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let task = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let target = AgyHubTarget { base_url: format!("http://127.0.0.1:{port}"),
            csrf: "fixture".into(), framed_header: reqwest::header::HeaderName::from_static("x-test"),
            profile: "default".into(), runtime_binding: Some(("app:termux".into(), 7)) };
        let (method, body) = request("GetMcpServerStates", &json!({"generation":7})).unwrap();
        let state = native_receipt(&target, method, &body).await.unwrap();
        assert_eq!(state["states"][0]["spec"]["env"]["TOKEN"], "unchanged");
        assert_eq!(state["states"][0]["spec"]["headers"]["X-Example"], "opaque");
        let (method, body) = request("RefreshMcpServers", &json!({"serverName":"live","shallow":true})).unwrap();
        assert_eq!(native_receipt(&target, method, &body).await.unwrap(), json!({}));
        let (method, body) = request("ToggleMcpServer", &json!({"serverName":"denied","enabled":false})).unwrap();
        assert!(native_receipt(&target, method, &body).await.is_err());
        let (method, body) = request("ToggleMcpServer", &json!({"serverName":"disconnected","enabled":true})).unwrap();
        assert!(native_receipt(&target, method, &body).await.is_err(), "trailers alone cannot confirm native dispatch");
        assert_eq!(*calls.lock().unwrap(), vec![json!({}),json!({"serverName":"live","shallow":true}),
            json!({"serverName":"denied","enabled":false}), json!({"serverName":"disconnected","enabled":true})]);
        task.abort();
    }
}
