//! Stable discovery for app-owned device adapters. Actual capabilities
//! come from the authenticated current Android connection.
use serde_json::{Value, json};
use super::DeviceCapability;
#[path = "phone_command.rs"]
mod phone_command;
pub(crate) const PHONE_DISCOVERY: &str = "agclio_phone";

fn discovery_schema() -> Value {
    json!({"type":"object","properties":{
        "action":{"type":"string","enum":["discover","call"]},
        "tool":{"type":"string","description":"Exact advertised Android tool name, e.g. android_type_text; omit when listing names"},
        "args":{"type":"object","description":"Arguments matching the discovered tool schema"}
    },"required":["action"],"additionalProperties":false})
}

// Existing native threads persist the original discover/call contract in their rollout.
pub(crate) fn phone_discovery_v1() -> Value {
    json!({
        "name": PHONE_DISCOVERY,
        "description": "Discover and operate the Android phone through the currently authorized display. First use action=discover; specify a tool name to get its exact schema. Then use action=call with that tool and its arguments. If unavailable, report the limitation; never substitute shell input.",
        "inputSchema":discovery_schema()
    })
}

pub(crate) fn phone_discovery_spec() -> Value {
    let mut schema = discovery_schema();
    schema["properties"]["action"]["enum"] = json!(["discover","call","command"]);
    schema["properties"]["argv"] = json!({"type":"array","items":{"type":"string"},
        "minItems":1,"description":"For action=command only. Try [\"tap\",\"e1\",\"--double\"] or [\"help\"]."});
    json!({
        "name": PHONE_DISCOVERY,
        "description": "Discover and operate the Android phone through the currently authorized display. First use action=discover; specify a tool name to get its exact schema. Use action=call with that tool and its arguments, or action=command with argv for short commands. If unavailable, report the limitation; never substitute shell input.",
        "inputSchema":schema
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
    let mut tools = match catalog { Some(Value::Array(tools)) => tools, _ => Vec::new() };
    if !tools.iter().any(|spec| spec["name"] == PHONE_DISCOVERY) {
        tools.push(phone_discovery_spec());
    }
    Value::Array(tools)
}

pub(crate) enum PhoneDiscoveryRequest {
    Reply(Value),
    Call(String, Value),
}

pub(crate) fn resolve_phone_discovery(catalog: impl FnOnce() -> Option<Value>, args: &Value) -> Option<PhoneDiscoveryRequest> {
    match args["action"].as_str()? {
        "discover" => Some(PhoneDiscoveryRequest::Reply(discover_phone(catalog(), args["tool"].as_str()))),
        "command" => {
            let argv = &args["argv"];
            let reply = |message: &str, error: bool| PhoneDiscoveryRequest::Reply(
                json!({"isError":error,"content":[{"type":"text","text":message}]}));
            if args.get("tool").is_some() || args.get("args").is_some() {
                return Some(reply("Use argv alone with action=command.", true));
            }
            let Some((tool, input)) = phone_command::parse(argv) else {
                return Some(reply(phone_command::HELP, *argv != json!(["help"])));
            };
            let live = catalog();
            if !live.as_ref().and_then(Value::as_array).is_some_and(|tools|
                tools.iter().any(|spec| spec["name"].as_str() == Some(tool))) {
                return Some(reply("Command unavailable on the current phone connection. Use discover.", true));
            }
            Some(PhoneDiscoveryRequest::Call(tool.to_owned(), input))
        }
        "call" if args.get("argv").is_none() => {
            let tool = args["tool"].as_str()?.to_owned();
            let input = args.get("args").cloned().unwrap_or_else(|| json!({}));
            input.is_object().then_some(PhoneDiscoveryRequest::Call(tool, input))
        }
        _ => None,
    }
}

pub(crate) const BROWSER_DISCOVERY: &str = "agclio_browser_discover";

pub(crate) fn browser_discovery_spec() -> Value {
    let mut schema = discovery_schema();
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
    if args["action"] != "call" { return None; }
    let request = resolve_phone_discovery(|| None, args)?;
    match &request {
        PhoneDiscoveryRequest::Call(tool, _) if catalog.as_ref()?.as_array()?.iter()
            .any(|spec| spec["name"].as_str() == Some(tool.as_str())) => Some(request),
        _ => None,
    }
}

/// Stable browser entry, even if the host socket has not connected yet. The
/// actual catalog and invocation still come exclusively from the live host.
pub(crate) fn browser_catalog_with_discovery(catalog: Option<Value>) -> Value {
    let mut tools = match catalog { Some(Value::Array(tools)) => tools, _ => Vec::new() };
    if !tools.iter().any(|spec| spec["name"] == BROWSER_DISCOVERY) {
        tools.push(browser_discovery_spec());
    }
    Value::Array(tools)
}

pub(crate) fn device_discovery_instructions(phone_ready: bool) -> String {
    let phone = if phone_ready { super::PHONE_MCP_INSTRUCTIONS } else {
        "Phone control: use agclio_phone discovery/call when needed. For background work use android_display(action=start) when advertised, stop your display when done. Never substitute shell, ADB or Shizuku input when unavailable."
    };
    format!("{phone}\nBrowser workflow: use agclio_browser_discover for the current browser tools, navigation, inspection and batched actions. Reuse returned snapshot refs; request handoff for login or verification. Never substitute phone control for the browser.")
}

/// Native adapters pass their verified native owner to the same host call.
/// This is only the shared decoding of the app tool intent.
pub(crate) fn resolve_device_request(
    capability: DeviceCapability, catalog: impl FnOnce() -> Option<Value>, tool: &str, args: Value,
) -> Option<PhoneDiscoveryRequest> {
    match (capability, tool) {
        (DeviceCapability::Phone, PHONE_DISCOVERY) => resolve_phone_discovery(catalog, &args),
        (DeviceCapability::Browser, BROWSER_DISCOVERY) => resolve_browser_discovery(catalog(), &args),
        _ if args.is_object() => Some(PhoneDiscoveryRequest::Call(tool.to_owned(), args)),
        _ => None,
    }
}

#[cfg(test)]
mod command_tests {
    use super::*;

    #[test]
    fn command_is_bound_to_the_phone_catalog() {
        let invoke = json!({"action":"command","argv":["tap","e1"]});
        let tools = || Some(json!([{"name":"android_tap"}]));
        assert!(matches!(resolve_phone_discovery(tools, &invoke),
            Some(PhoneDiscoveryRequest::Call(name,args)) if name=="android_tap" && args["element_id"]=="e1"));
        assert!(matches!(resolve_phone_discovery(|| None, &invoke),
            Some(PhoneDiscoveryRequest::Reply(value)) if value["isError"]==true));
        assert!(resolve_browser_discovery(tools(), &invoke).is_none());
        assert!(browser_discovery_spec()["inputSchema"]["properties"].get("argv").is_none());
    }

    #[test]
    fn regular_calls_leave_the_live_check_to_device_dispatch() {
        let args = json!({"action":"call","tool":"android_get_status"});
        assert!(matches!(resolve_phone_discovery(|| panic!("unnecessary catalog clone"), &args),
            Some(PhoneDiscoveryRequest::Call(name,_)) if name=="android_get_status"));
    }
}
