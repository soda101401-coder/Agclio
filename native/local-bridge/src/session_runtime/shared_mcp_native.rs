//! Private shared-catalog protocol projected onto the existing provider drivers.
//! No transport or second configuration registry.
use super::{driver::DriverError, types::ProviderId};
use serde_json::{json, Value};

// Shared registry identities for system-owned public workflow endpoints. These
// names are the same ones already used by scoped native workflow injection.
pub(crate) const VIDEO_BUILTIN_ID:&str="faa251600787472fa5d342fbbf9c9643";
pub(crate) const NOVEL_BUILTIN_ID:&str="00158c259e5743aeb1b6a8dccce0509f";
pub(crate) fn workflow_builtin_name(id:&str,name:&str)->Option<&'static str>{
    match (id,name){
        (VIDEO_BUILTIN_ID,"agclio-video")=>Some("agclio-video"),
        (NOVEL_BUILTIN_ID,"agclio-novel-memory")=>Some("agclio-novel-memory"),
        _=>None,
    }
}

#[derive(Clone)]
pub(crate) struct NativeMcpIntent {
    pub definition: Value,
    pub operation: String,
    pub expected_name: Option<String>,
    pub expected_owner: Option<String>,
    pub prepare: bool,
    pub host_metadata: Value,
}

// ACP has a separate array-based wire format negotiated at initialize.
pub(crate) fn http_server(
    provider: ProviderId, url: &str, headers: &serde_json::Map<String, Value>,
) -> Option<Value> {
    Some(match provider {
        ProviderId::Codex => json!({"url":url,"http_headers":headers}),
        ProviderId::Dsh => json!({"transport":"streamable-http","enabled":true,"url":url,"headers":headers}),
        ProviderId::Opencode => json!({"type":"remote","url":url,"headers":headers}),
        ProviderId::Claude => json!({"type":"http","url":url,"headers":headers}),
        ProviderId::Agy => json!({"serverUrl":url,"headers":headers}),
        ProviderId::Acp => return None,
    })
}

impl NativeMcpIntent {
    pub fn names(&self)->Result<(String,String),DriverError>{
        let name=self.definition["name"].as_str().ok_or_else(||DriverError::bad_request("Invalid shared MCP name"))?;
        let id=self.definition["id"].as_str().filter(|s|s.len()==32&&s.is_ascii()).ok_or_else(||DriverError::bad_request("Invalid shared MCP ID"))?;
        if !name.is_ascii()||name.is_empty(){return Err(DriverError::bad_request("Invalid shared MCP name"))}
        if let Some(canonical)=workflow_builtin_name(id,name){return Ok((canonical.into(),canonical.into()))}
        Ok((format!("agclio_{}_{}",&name[..name.len().min(12)],&id[..12]),
            format!("agclio_{}_{}",&name[..name.len().min(32)],&id[..12])))
    }

    pub fn expected(&self,provider:ProviderId)->Result<Value,DriverError>{
        let def=&self.definition;
        let headers=def["headers"].as_object().cloned().unwrap_or_default();
        let env=def["env"].as_object().cloned().unwrap_or_default();
        let config=if let Some(url)=def["url"].as_str().filter(|url|!url.is_empty()){
            http_server(provider, url, &headers)
                .ok_or_else(|| DriverError::not_implemented("Native MCP adapter unavailable"))?
        } else {
            let command=def["command"].as_array().filter(|v|!v.is_empty()).ok_or_else(||DriverError::bad_request("Missing MCP command"))?;
            if provider==ProviderId::Opencode{return Ok(json!({"type":"local","command":command,"environment":env}))}
            let mut config=json!({"command":command[0],"args":&command[1..],"env":env});
            if provider==ProviderId::Dsh{
                config["transport"]=json!("stdio");
                config["enabled"]=json!(true);
            }
            config
        };
        Ok(config)
    }

    pub fn validate_observation(&self,name:Option<&str>,owner:&str)->Result<(),DriverError>{
        if self.operation!="observe" && (self.expected_name.as_deref()!=name || self.expected_owner.as_deref()!=Some(owner)){
            return Err(DriverError::conflict("Native MCP owner or name changed"))
        }
        Ok(())
    }
}

pub(crate) fn observation(present:bool,matching:bool,removable:bool,name:Option<&str>,owner:&str)->Value{
    json!({"present":present,"matching":matching,"removable":removable,"name":name,"path":null,"enabled":null,"nativeOwner":owner})
}


pub(crate) fn matches_config(expected: &serde_json::Map<String, Value>, effective: &Value) -> bool {
    let Some(actual) = effective.as_object() else {
        return false;
    };
    if !expected.iter().all(|(key, value)| {
        let found = actual.get(key);
        found == Some(value)
            || (found.is_none_or(Value::is_null)
                && (value.as_object().is_some_and(|v| v.is_empty())
                    || value.as_array().is_some_and(|v| v.is_empty())))
            || (key == "type" && found.is_none() && *value == "stdio")
    }) {
        return false;
    }
    if expected.contains_key("url") || expected.contains_key("serverUrl") {
        effective["command"].is_null()
    } else {
        effective["url"].is_null() && effective["serverUrl"].is_null()
    }
}

pub(crate) type NativeMcpRows=Vec<Result<Value,DriverError>>;
enum Dispatch{Single(NativeMcpIntent),ReadMany(Vec<NativeMcpIntent>)}

impl super::SessionRuntime {
    /// Keep the existing command accounting and provider settings lock.
    pub(crate) async fn dispatch_shared_mcp_native(
        &self, profile:&str, runtime_id:&str, provider:ProviderId, intent:NativeMcpIntent
    )->Result<Value,DriverError>{
        let mut results=self.dispatch_shared_mcp(profile,runtime_id,provider,Dispatch::Single(intent)).await?;
        results.pop().ok_or_else(||DriverError::internal("Native MCP receipt unavailable"))?
    }
    pub(crate) async fn dispatch_shared_mcp_batch(
        &self, profile:&str, runtime_id:&str, provider:ProviderId, intents:Vec<NativeMcpIntent>
    )->Result<NativeMcpRows,DriverError>{
        if intents.is_empty()||intents.iter().any(|intent|intent.operation!="observe"){
            return Err(DriverError::bad_request("Native MCP batch is read-only"));
        }
        self.dispatch_shared_mcp(profile,runtime_id,provider,Dispatch::ReadMany(intents)).await
    }
    async fn dispatch_shared_mcp(&self,profile:&str,runtime_id:&str,provider:ProviderId,command:Dispatch)->Result<NativeMcpRows,DriverError>{
        let _active=self.command_lease()?;
        if self.is_shutting_down(){return Err(DriverError::unavailable("Bridge is shutting down"))}
        let scope=super::types::SessionKey::validated(profile,provider,
            if provider==ProviderId::Codex{"mcp-settings"}else{"shared-mcp-settings"})
            .map_err(DriverError::bad_request)?;
        let _session=self.lock_session(&scope).await;
        let check_profile=||{
            if self.host_requests.as_ref().is_some_and(|host|host.current_binding()
                .is_some_and(|binding|binding.profile!=profile)){
                Err(DriverError::conflict("Native MCP host profile changed"))
            }else{Ok(())}
        };
        check_profile()?;
        let ctx=super::driver::DriverContext{profile:profile.into(),runtime_id:Some(runtime_id.into()),host_requests:self.host_requests.clone(),..Default::default()};
        let driver=self.driver(provider)?;
        let result=match command{
            Dispatch::Single(intent)=>vec![Ok(driver.shared_mcp_native(&ctx,intent).await?)],
            Dispatch::ReadMany(intents)=>driver.shared_mcp_batch(&ctx,intents).await?,
        };
        check_profile().map_err(|mut e|{e.outcome=Some("unknown");e})?;
        Ok(result)
    }
}

#[cfg(test)]mod tests{
 use super::*;
 #[test]fn canonical_names_and_wire_fields_keep_native_contracts(){
  let intent=NativeMcpIntent{definition:json!({"name":"novel-memory-example","id":"1234567890abcdef1234567890abcdef","url":"http://127.0.0.1:80/mcp","headers":{"X-test":"fixture"}}),
   operation:"observe".into(),expected_name:None,expected_owner:None,prepare:false,host_metadata:Value::Null};
  let (name,legacy)=intent.names().unwrap();assert_eq!(name,"agclio_novel-memory_1234567890ab");assert_eq!(legacy,"agclio_novel-memory-example_1234567890ab");
  assert_eq!(intent.expected(ProviderId::Codex).unwrap(),json!({"url":"http://127.0.0.1:80/mcp","http_headers":{"X-test":"fixture"}}));
  assert_eq!(intent.expected(ProviderId::Dsh).unwrap(),json!({"transport":"streamable-http","enabled":true,"url":"http://127.0.0.1:80/mcp","headers":{"X-test":"fixture"}}));
 }
}
