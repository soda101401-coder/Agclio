//! Native Cloud repository and plugin operations, bound to the same owner as project edits.
use super::{cloud_projects::{owner, Owner, RemoteResource, resource_map}, REMOTE_BACKEND, RPC_TIMEOUT};
use crate::{agy_hub_host::CloudHubOwner, agy_hub_rpc::{unary_rpc, unary_rpc_with_body}, session_runtime::driver::DriverError};
use serde::Deserialize;
use serde_json::{json, Value};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Request {
    owner: Option<Owner>,
    generation: Option<u64>,
    #[serde(flatten)]
    action: Action,
}

#[derive(Deserialize)]
#[serde(tag = "operation", rename_all = "camelCase", rename_all_fields = "camelCase")]
enum Action {
    Providers,
    Resources { provider_type: String },
    Plugins,
    Authorize { plugin_id: String },
    Disconnect { plugin_id: String, account: String, connection_id: String },
}

fn text<'a>(value: &'a Value, key: &str) -> &'a str {
    value[key].as_str().unwrap_or("")
}

fn rows<'a>(value: &'a Value, key: &str) -> Result<&'a [Value], String> {
    if !value.is_object() { return Err("Invalid native cloud response".into()); }
    match value.get(key) {
        None => Ok(&[]), // An omitted protobuf repeated field is empty.
        Some(Value::Array(items)) if items.iter().all(Value::is_object) => Ok(items),
        _ => Err(format!("Invalid native cloud {key} inventory")),
    }
}

fn unique<'a>(items: &'a [Value], key: &str, id: &str) -> Result<&'a Value, String> {
    if id.trim().is_empty() { return Err("Native cloud identity missing".into()); }
    let mut found = items.iter().filter(|item| text(item, key) == id);
    let entry = found.next().ok_or("Native cloud identity changed")?;
    if found.next().is_some() { return Err("Native cloud identity ambiguous".into()); }
    Ok(entry)
}

fn connection_state(row: &Value) -> String {
    let state = &row["state"];
    let raw = state.as_str().map(str::trim).filter(|s| !s.is_empty());
    if let Some(n) = state.as_i64().or_else(|| raw.and_then(|s| s.parse().ok())) {
        return match n {
            1 => "REMOTEAGENTPROXYPLUGINCONNECTION_STATE_CONNECTED",
            2 => "EXPIRED",
            _ => "REMOTEAGENTPROXYPLUGINCONNECTION_STATE_STATE_UNSPECIFIED",
        }.into();
    }
    raw.unwrap_or("REMOTEAGENTPROXYPLUGINCONNECTION_STATE_STATE_UNSPECIFIED").into()
}

fn connected(state: &str) -> bool {
    matches!(state, "REMOTEAGENTPROXYPLUGINCONNECTION_STATE_CONNECTED" | "CONNECTED" | "STATE_CONNECTED")
}

fn expired(state: &str) -> bool { state == "EXPIRED" || state.ends_with("_EXPIRED") }

fn optional_label<'a>(row: &'a Value, id: &'a str) -> &'a str {
    let name = text(row, "displayName");
    if name.trim().is_empty() { id } else { name }
}

fn project_providers(value: &Value) -> Result<Value, String> {
    let items = rows(value, "providers")?;
    let projected: Vec<_> = items.iter().filter_map(|row| {
        let kind = text(row, "type");
        if kind.trim().is_empty() || items.iter().filter(|other| text(other, "type") == kind).count() != 1 { return None; }
        Some(json!({"type":kind,"name":optional_label(row,kind)}))
    }).collect();
    Ok(json!(projected))
}

fn project_resources(value: &Value) -> Result<Value, String> {
    let mut resources = rows(value, "resources")?.iter()
        .map(|row| serde_json::from_value::<RemoteResource>(row.clone()).map_err(|_| "Invalid native cloud resource descriptor".to_owned()))
        .collect::<Result<Vec<_>,_>>()?;
    resource_map(&resources)?;
    resources.sort_by_cached_key(|row| row.display_name.to_lowercase());
    Ok(json!(resources))
}

fn project_plugins(value: &Value) -> Result<Value, String> {
    let items = rows(value, "plugins")?;
    let mut projected = Vec::new();
    for plugin in items {
        let id = text(plugin, "pluginId");
        if unique(items, "pluginId", id).is_err() { continue; }
        let connections = rows(plugin,"connections")?;
        let live = connections.iter().find(|row| connected(&connection_state(row)));
        let descriptors: Vec<_> = connections.iter().filter_map(|row| {
            let id = text(row,"connectionId");
            let account = text(row,"account");
            if connections.iter().filter(|other| text(other,"connectionId") == id).count() != 1 { return None; }
            let state = connection_state(row);
            let active = connected(&state);
            let can_disconnect = active && !id.trim().is_empty() && !account.trim().is_empty()
                && connections.iter().filter(|other| text(other,"account") == account).count() == 1;
            Some(json!({"id":id,"account":account,"state":state,"connected":active,
                "expired":expired(&state),"canDisconnect":can_disconnect}))
        }).collect();
        projected.push(json!({"id":id,"name":optional_label(plugin,id),
            "description":text(plugin,"description"),"logoUrl":text(plugin,"logoUri"),
            "connected":live.is_some(),"expired":live.is_none() && connections.iter().any(|row| expired(&connection_state(row))),
            "account":live.map(|row| text(row,"account")).unwrap_or(""),"connections":descriptors}));
    }
    Ok(json!(projected))
}

fn checked_connection<'a>(value: &'a Value, plugin_id: &str, account: &str, connection_id: &str) -> Result<&'a Value,String> {
    let plugin = unique(rows(value,"plugins")?, "pluginId", plugin_id)?;
    let connections = rows(plugin,"connections")?;
    let candidate = unique(connections,"account",account)?;
    let by_id = unique(connections,"connectionId",connection_id)?;
    if candidate != by_id || !connected(&connection_state(candidate)) {
        return Err("Native cloud connection changed".into());
    }
    Ok(candidate)
}

fn confirmed_disconnected(value: &Value, plugin_id: &str, account: &str) -> Result<(),String> {
    let plugins = rows(value,"plugins")?;
    let mut found = plugins.iter().filter(|row| text(row,"pluginId") == plugin_id);
    if let Some(plugin) = found.next() {
        if found.next().is_some() { return Err("Native plugin identity ambiguous after disconnect".into()); }
        for row in rows(plugin,"connections")?.iter().filter(|row| text(row,"account") == account) {
            let state = connection_state(row);
            if connected(&state) || !(expired(&state) || state == "DISCONNECTED" || state.ends_with("_DISCONNECTED")) {
                return Err("Native cloud disconnect has no terminal confirmation".into());
            }
        }
    }
    Ok(())
}

fn safe_https(raw: &str) -> Option<reqwest::Url> {
    let url = reqwest::Url::parse(raw).ok()?;
    (raw.len() <= 8192 && url.scheme() == "https" && url.host_str().is_some()
        && url.username().is_empty() && url.password().is_none() && url.port().is_none()).then_some(url)
}

async fn read(lease: &CloudHubOwner, method: &str, request: Value) -> Result<Value,String> {
    let ep = &lease.endpoint;
    unary_rpc_with_body(&ep.base_url,ep.framed_header.clone(),&ep.csrf,method,&request,RPC_TIMEOUT).await
}

fn backend() -> Value { json!({"backend":REMOTE_BACKEND}) }
async fn native_plugins(lease: &CloudHubOwner) -> Result<Value,String> {
    read(lease,"ListRemotePlugins",backend()).await
}

async fn authorize(lease: &CloudHubOwner, plugin_id: &str) -> Result<Value,String> {
    let value = native_plugins(lease).await?;
    let plugin = unique(rows(&value,"plugins")?,"pluginId",plugin_id)?;
    if let Some(page) = safe_https(text(plugin,"connectUri")).filter(|url| url.host_str() == Some("antigravity.google.com")) {
        let status = read(lease,"GetUserStatus",json!({"metadata":{}})).await?;
        let email = text(&status["userStatus"],"email");
        if email.trim().is_empty() || email == "null" { return Ok(json!(page.as_str())); }
        let mut chooser = reqwest::Url::parse("https://accounts.google.com/AccountChooser").expect("constant URL");
        chooser.query_pairs_mut().append_pair("Email",email).append_pair("continue",page.as_str());
        return Ok(json!(chooser.as_str()));
    }
    safe_https(text(plugin,"authorizeUri")).map(|url| json!(url.as_str()))
        .ok_or_else(|| "Native cloud plugin did not return a safe authorization URL".into())
}

fn unknown(error: String) -> DriverError {
    DriverError { status:axum::http::StatusCode::BAD_GATEWAY,
        message:format!("Native cloud disconnect outcome unconfirmed; refresh before retrying: {error}"),outcome:Some("unknown") }
}

async fn run(lease: CloudHubOwner, request: Action) -> Result<Value, DriverError> {
    let result = match request {
        Action::Providers => project_providers(&read(&lease,"ListResourceProviders",backend()).await.map_err(DriverError::unavailable)?),
        Action::Resources { provider_type } => {
            let providers = read(&lease,"ListResourceProviders",backend()).await.map_err(DriverError::unavailable)?;
            unique(rows(&providers,"providers").map_err(DriverError::unavailable)?,"type",&provider_type).map_err(DriverError::conflict)?;
            project_resources(&read(&lease,"ListAvailableResources",json!({"backend":REMOTE_BACKEND,"type":provider_type})).await.map_err(DriverError::unavailable)?)
        }
        Action::Plugins => project_plugins(&native_plugins(&lease).await.map_err(DriverError::unavailable)?),
        Action::Authorize { plugin_id } => authorize(&lease,&plugin_id).await,
        Action::Disconnect { plugin_id, account, connection_id } => {
            let before = native_plugins(&lease).await.map_err(DriverError::unavailable)?;
            checked_connection(&before,&plugin_id,&account,&connection_id).map_err(DriverError::conflict)?;
            // Do not let HTTP cancellation abandon a dispatched mutation's lease, and never retry it.
            lease.verify().await.map_err(DriverError::conflict)?;
            return tokio::spawn(async move {
                let ep = &lease.endpoint;
                unary_rpc(&ep.base_url,ep.framed_header.clone(),&ep.csrf,"DisconnectRemotePlugin",
                    &json!({"backend":REMOTE_BACKEND,"pluginId":plugin_id,"account":account}),RPC_TIMEOUT)
                    .await.map_err(unknown)?;
                let after = native_plugins(&lease).await.map_err(unknown)?;
                confirmed_disconnected(&after,&plugin_id,&account).map_err(unknown)?;
                lease.verify().await.map_err(unknown)?;
                Ok(json!({"owner":owner(&lease),"value":true}))
            }).await.map_err(|_| unknown("Native disconnect task did not settle".into()))?;
        }
    }.map_err(DriverError::unavailable)?;
    lease.verify().await.map_err(DriverError::conflict)?;
    Ok(json!({"owner":owner(&lease),"value":result}))
}

pub(crate) async fn execute(profile: &str, runtime: Option<&str>, params: Value) -> Result<Value,DriverError> {
    let request: Request = serde_json::from_value(params).map_err(|_| DriverError::bad_request("Invalid AGY Cloud extension intent"))?;
    let must_review = matches!(&request.action, Action::Authorize { .. } | Action::Disconnect { .. });
    if must_review && request.owner.is_none() { return Err(DriverError::conflict("Cloud connection must be reviewed first")); }
    let expected = request.owner.as_ref();
    if expected.is_some_and(|o| o.profile != profile || runtime.is_some_and(|id| id != o.runtime_id.as_str())
        || request.generation.is_some_and(|n| n != o.generation)) {
        return Err(DriverError::conflict("AGY cloud owner changed"));
    }
    let lease = CloudHubOwner::acquire(expected.map(|o| o.runtime_id.as_str()).or(runtime),
        expected.map(|o| o.generation).or(request.generation),profile).await.map_err(DriverError::unavailable)?;
    if expected.is_some_and(|o| o != &owner(&lease)) { return Err(DriverError::conflict("AGY cloud owner changed")); }
    run(lease,request.action).await
}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture() -> Value {
        json!({"plugins":[{"pluginId":"github","connections":[{"connectionId":"a","account":"alice","state":1},
            {"connectionId":"b","account":"bob","state":"CONNECTED"}]}]})
    }
    #[test]
    fn exact_account_and_connection_id_required() {
        let mut list = fixture();
        assert!(checked_connection(&list,"github","alice","a").is_ok());
        assert!(checked_connection(&list,"github","alice","b").is_err());
        list["plugins"][0]["connections"].as_array_mut().unwrap().push(json!({"connectionId":"c","account":"alice","state":1}));
        assert!(checked_connection(&list,"github","alice","a").is_err());
        assert!(!project_plugins(&list).unwrap()[0]["connections"][0]["canDisconnect"].as_bool().unwrap());
    }
    #[test]
    fn readback_must_not_hide_a_remaining_connection() {
        let mut list = fixture();
        assert!(confirmed_disconnected(&list,"github","alice").is_err());
        list["plugins"][0]["connections"][0]["state"] = json!(2);
        assert!(confirmed_disconnected(&list,"github","alice").is_ok());
        assert!(confirmed_disconnected(&list,"github","bob").is_err());
        list["plugins"][0]["connections"][0]["state"] = json!(0);
        assert!(confirmed_disconnected(&list,"github","alice").is_err());
        assert!(confirmed_disconnected(&json!({"plugins":"malformed"}),"github","alice").is_err());
    }
    #[test]
    fn cloud_resource_inventory_and_urls_preserve_native_scope() {
        assert!(project_resources(&json!({"resources":[{"type":"native.repo","resourceId":"x","displayName":"repo","defaultBranch":"trunk","isPrivate":true}]})).unwrap()[0]["isPrivate"].as_bool().unwrap());
        assert!(project_resources(&json!({"resources":[{"type":"native.repo","resourceId":"x"},{"type":"native.repo","resourceId":"x"}]})).is_err());
        assert!(safe_https("https://example.com/oauth").is_some());
        assert!(safe_https("https://user@example.com/oauth").is_none());
        assert!(safe_https("http://example.com/oauth").is_none());
    }
}
