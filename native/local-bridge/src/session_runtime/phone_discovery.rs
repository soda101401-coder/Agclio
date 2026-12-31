//! Stable discovery for app-owned device adapters. Actual capabilities
//! come from the authenticated current Android connection.
use serde_json::{Value, json};
pub(crate) const PHONE_DISCOVERY: &str = "agclio_phone";

pub(crate) fn phone_discovery_spec() -> Value {
    json!({
        "name": PHONE_DISCOVERY,
        "description": "Discover and operate the Android phone through the currently authorized display. First use action=discover; specify a tool name to get its exact schema. Then use action=call with that tool and its arguments. If unavailable, report the limitation; never substitute shell input.",
        "inputSchema": {"type":"object","properties":{
            "action":{"type":"string","enum":["discover","call"]},
            "tool":{"type":"string","description":"Exact advertised Android tool name, e.g. android_type_text; omit when listing names"},
            "args":{"type":"object","description":"Arguments matching the discovered tool schema"}
        },"required":["action"],"additionalProperties":false}
    })
}

pub(crate) fn discover_phone(catalog: Option<Value>, tool: Option<&str>) -> Value {
    discover_catalog(catalog, tool, "Android phone control is not ready for this profile. Enable the phone-control permission and wait for the connection; never substitute shell or main-display actions.", super::PHONE_MCP_INSTRUCTIONS)
}

fn discover_catalog(catalog: Option<Value>, tool: Option<&str>, unavailable: &str, instructions: &str) -> Value {
    let Some(Value::Array(tools)) = catalog else {
        return json!({"isError":true,"content":[{"type":"text","text":unavailable}]});
    };
    let found: Vec<Value> = tools.into_iter().filter(|spec| tool.is_none_or(|name| spec["name"].as_str()==Some(name)))
        .map(|spec| if tool.is_some() { spec } else { json!({"name":spec["name"],"description":spec["description"]}) })
        .collect();
    let details = json!({"tools":found,"instructions":instructions});
    json!({"isError":found.is_empty(),"content":[{"type":"text","text":details.to_string()}]})
}

pub(crate) fn phone_catalog_with_discovery(catalog: Option<Value>) -> Value {
    let mut tools = catalog.and_then(|value| value.as_array().cloned()).unwrap_or_default();
    if !tools.iter().any(|spec| spec["name"] == PHONE_DISCOVERY) {
        tools.push(phone_discovery_spec());
    }
    Value::Array(tools)
}

pub(crate) enum PhoneDiscoveryRequest {
    Reply(Value),
    Call(String, Value),
}

pub(crate) fn resolve_phone_discovery(catalog: Option<Value>, args: &Value) -> Option<PhoneDiscoveryRequest> {
    match args["action"].as_str()? {
        "discover" => Some(PhoneDiscoveryRequest::Reply(discover_phone(catalog, args["tool"].as_str()))),
        "call" => {
            let tool = args["tool"].as_str()?.to_owned();
            let input = args.get("args").cloned().unwrap_or_else(|| json!({}));
            input.is_object().then_some(PhoneDiscoveryRequest::Call(tool, input))
        }
        _ => None,
    }
}

pub(crate) const BROWSER_DISCOVERY: &str = "agclio_browser_discover";

pub(crate) fn browser_discovery_spec() -> Value {
    let mut schema = phone_discovery_spec()["inputSchema"].clone();
    schema["properties"]["tool"]["description"] = json!("Exact advertised browser tool name; omit when listing names");
    json!({"name":BROWSER_DISCOVERY,
        "description":"Discover Agclio browser tools. Use action=discover to list names, or include a tool name for its exact schema. Use action=call with the discovered tool and its arguments. Browser availability follows the current host connection; do not substitute phone control.",
        "inputSchema":schema})
}

pub(crate) fn resolve_browser_discovery(catalog: Option<Value>, args: &Value) -> Option<PhoneDiscoveryRequest> {
    if args["action"].as_str()? == "discover" {
        return Some(PhoneDiscoveryRequest::Reply(discover_catalog(catalog, args["tool"].as_str(),
            "Agclio browser connection is not ready for this profile.",
            "Use the browser for navigation, inspection and batched actions; request user handoff for login or verification.")));
    }
    // Invocation still goes through the browser socket's own exact live tool,
    // profile and owner checks. No guessed or stale name may reach a host.
    let request = resolve_phone_discovery(None, args)?;
    match &request {
        PhoneDiscoveryRequest::Call(tool, _) if catalog.as_ref()?.as_array()?.iter()
            .any(|spec| spec["name"].as_str() == Some(tool.as_str())) => Some(request),
        _ => None,
    }
}
