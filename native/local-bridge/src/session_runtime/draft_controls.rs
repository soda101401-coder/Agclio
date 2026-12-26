//! Apply one frozen pre-send control intent through the provider's established wire contract.
//! The catalog/route owning the choice is checked by the caller; validation and native
//! confirmation remain with the same driver that creates/starts the actual turn.
use super::{driver::DriverError, types::ProviderId};
use serde_json::{Map, Value, json};

pub(super) const FIELD: &str = "agclioDraftControls";
const RESERVED: [&str; 3] = ["agclioPaseoInitialControls", "agclioAcpInitialControls", "agclioClaudeInitialControls"];
type Controls = Map<String, Value>;

fn take(params: &mut Value) -> Result<Controls, DriverError> {
    if RESERVED.iter().any(|name| params.get(*name).is_some()) {
        return Err(DriverError::bad_request("Reserved native draft option field"));
    }
    let Some(options) = params.as_object_mut().and_then(|params| params.remove(FIELD)) else {
        return Ok(Map::new());
    };
    let Value::Object(options) = options else {
        return Err(DriverError::bad_request("Draft controls must be an object"));
    };
    if options.len() > 32 || options.iter().any(|(id, value)| {
        id.is_empty() || id.len() > 128 || id.chars().any(char::is_control) ||
            !(value.is_string() || value.is_boolean() || value.is_number() || value.is_null())
    }) {
        return Err(DriverError::bad_request("Invalid native draft control"));
    }
    Ok(options)
}

fn string<'a>(id: &str, value: &'a Value) -> Result<&'a str, DriverError> {
    value.as_str().filter(|s| !s.is_empty() && !s.chars().any(char::is_control))
        .ok_or_else(|| DriverError::bad_request(format!("Invalid draft control value for {id}")))
}

fn bool_value(id: &str, value: &Value) -> Result<Value, DriverError> {
    match value {
        Value::Bool(_) => Ok(value.clone()),
        Value::String(s) if s == "on" => Ok(json!(true)),
        Value::String(s) if s == "off" => Ok(json!(false)),
        _ => Err(DriverError::bad_request(format!("Invalid draft boolean control {id}"))),
    }
}

fn unsupported(provider: ProviderId, id: &str) -> DriverError {
    DriverError::bad_request(format!("The selected {provider:?} draft has no native control {id}"))
}

fn put_string(params: &mut Value, wire: &str, id: &str, value: &Value) -> Result<(), DriverError> {
    params[wire] = json!(string(id, value)?);
    Ok(())
}

fn object(value: &mut Value) -> Result<&mut Map<String, Value>, DriverError> {
    if value.is_null() { *value = json!({}); }
    value.as_object_mut().ok_or_else(|| DriverError::bad_request("Invalid native draft target"))
}

fn apply_codex(params: &mut Value, options: &Controls, turn: bool) -> Result<(), DriverError> {
    for (id, value) in options {
        match id.as_str() {
            "model" | "approvalPolicy" => put_string(params, id, id, value)?,
            "effort" => {
                let effort = string(id, value)?;
                if turn { params["effort"] = json!(effort); }
                else { object(&mut params["config"])?.insert("model_reasoning_effort".into(), json!(effort)); }
            }
            "permissionProfile" => params["permissionMode"] = json!(format!("native:{}", string(id, value)?)),
            "sandboxMode" => {
                let mode = string(id, value)?;
                if turn { params["sandboxMode"] = json!(mode); }
                else { params["sandbox"] = json!(match mode {
                    "readOnly" | "read-only" => "read-only",
                    "workspaceWrite" | "workspace-write" | "auto" => "workspace-write",
                    "dangerFullAccess" | "danger-full-access" | "full" => "danger-full-access",
                    _ => return Err(unsupported(ProviderId::Codex, id)),
                }); }
            }
            "collaborationMode" | "serviceTier" => {
                let _ = string(id, value)?;
                if turn && id == "serviceTier" { params[id.as_str()] = value.clone(); }
            }
            _ => return Err(unsupported(ProviderId::Codex, id)),
        }
    }
    if turn {
        if let Some(mode) = options.get("collaborationMode") {
            let model = params["model"].as_str().filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("Codex requires a confirmed model for this native mode"))?;
            params["collaborationMode"] = json!({ "mode": string("collaborationMode", mode)?,
                "settings": { "model": model, "reasoning_effort": params["effort"], "developer_instructions": null } });
        }
    }
    Ok(())
}

fn apply_agy(params: &mut Value, options: &Controls) -> Result<(), DriverError> {
    for (id, value) in options {
        match id.as_str() {
            "model" | "autoExecutionPolicy" => put_string(params, id, id, value)?,
            "thinking" | "planningMode" => params[id.as_str()] = bool_value(id, value)?,
            _ => return Err(unsupported(ProviderId::Agy, id)),
        }
    }
    Ok(())
}

fn apply_opencode(params: &mut Value, options: &Controls, turn: bool) -> Result<(), DriverError> {
    if options.contains_key("model") && !options.contains_key("variant") {
        object(params)?.remove("variant");
    }
    for (id, value) in options {
        match id.as_str() {
            "model" | "agent" => put_string(params, id, id, value)?,
            "permission" => {
                let mode = string(id, value)?;
                if !turn { params["permissionMode"] = json!(mode); }
            }
            "variant" if value.is_null() => params["variant"] = Value::Null,
            "variant" => put_string(params, id, id, value)?,
            _ => return Err(unsupported(ProviderId::Opencode, id)),
        }
    }
    Ok(())
}

fn apply_dsh(params: &mut Value, options: &Controls) -> Result<(), DriverError> {
    if let Some(model) = options.get("model") {
        put_string(params, "model", "model", model)?;
    }
    let model = params["model"].as_str().map(str::to_owned);
    let draft = object(&mut params["dshDraft"])?;
    if options.contains_key("model") && !options.contains_key("reasoningEffort") {
        draft.remove("reasoningEffort");
        draft.remove("reasoningModel");
    }
    for (id, value) in options {
        match id.as_str() {
            "model" => (),
            "reasoningEffort" => {
                let model = model.as_ref().ok_or_else(|| DriverError::bad_request("DSH requires a selected model for reasoning"))?;
                draft.insert("reasoningModel".into(), json!(model));
                draft.insert(id.clone(), json!(string(id, value)?));
            }
            "permissionPreset" | "agentPreset" => { draft.insert(id.clone(), json!(string(id, value)?)); }
            "mode" => {
                if !value.is_boolean() { let _ = string(id, value)?; }
                draft.insert(id.clone(), value.clone());
            }
            _ => return Err(unsupported(ProviderId::Dsh, id)),
        }
    }
    Ok(())
}

pub(super) fn create(provider: ProviderId, params: &mut Value) -> Result<(), DriverError> {
    let options = take(params)?;
    if options.is_empty() { return Ok(()); }
    match provider {
        ProviderId::Agy => apply_agy(params, &options),
        ProviderId::Codex => apply_codex(params, &options, false),
        ProviderId::Opencode => apply_opencode(params, &options, false),
        ProviderId::Dsh => apply_dsh(params, &options),
        ProviderId::Claude => {
            if let Some(model) = options.get("model") { put_string(params, "model", "model", model)?; }
            // Claude receives the remaining controls at native prepare/first prompt.
            Ok(())
        }
        ProviderId::Paseo => {
            for (id, value) in &options {
                match id.as_str() {
                    "model" => {
                        object(params)?.remove("modelId");
                        put_string(params, "model", id, value)?;
                    }
                    "provider" | "modeId" | "thinkingOptionId" => put_string(params, id, id, value)?,
                    _ => return Err(unsupported(provider, id)),
                }
            }
            // Paseo create includes the initial prompt; no late settings request may change it.
            params["agclioPaseoInitialControls"] = json!(options);
            Ok(())
        }
        ProviderId::Acp => {
            let mut encoded = Vec::with_capacity(options.len());
            for (id, value) in &options {
                if !value.is_string() && !value.is_boolean() {
                    return Err(DriverError::bad_request(format!("Unsupported ACP draft value for {id}")));
                }
                encoded.push(json!({ "configId": id, "value": value }));
            }
            params["configOptions"] = json!(encoded);
            params["agclioAcpInitialControls"] = json!(options);
            Ok(())
        }
    }
}

pub(super) fn turn(provider: ProviderId, params: &mut Value) -> Result<(), DriverError> {
    let options = take(params)?;
    if options.is_empty() { return Ok(()); }
    if params["agclioComposer"]["firstTurn"] != true {
        return Err(DriverError::bad_request("Native draft controls only apply to the first turn"));
    }
    match provider {
        ProviderId::Agy => apply_agy(params, &options),
        ProviderId::Codex => apply_codex(params, &options, true),
        ProviderId::Opencode => apply_opencode(params, &options, true),
        ProviderId::Claude => {
            let mut control = Map::new();
            for (id, value) in &options {
                let wire = match id.as_str() {
                    "model" | "effort" | "thinking" => id.as_str(),
                    "permission_mode" => "permissionMode",
                    "fast_mode" => "fastMode",
                    "thinking_budget" => "thinkingBudget",
                    _ => return Err(unsupported(provider, id)),
                };
                let native = match id.as_str() {
                    "fast_mode" | "thinking" => bool_value(id, value)?,
                    "thinking_budget" if value.as_u64().is_some() => value.clone(),
                    "effort" if value.is_null() => Value::Null,
                    _ => json!(string(id, value)?),
                };
                params[wire] = native.clone();
                control.insert(wire.to_owned(), native);
            }
            params["agclioClaudeInitialControls"] = Value::Object(control);
            Ok(())
        }
        ProviderId::Acp | ProviderId::Dsh => Ok(()), // negotiated and verified at native create
        ProviderId::Paseo => Err(unsupported(provider, "post-create first-turn controls")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn projects_each_first_turns_native_schema_without_leaking_product_field() {
        let mut codex = json!({ "model": "old", "agclioComposer": {"firstTurn":true},
            "agclioDraftControls": {"model":"owned","effort":"high","permissionProfile":"work","collaborationMode":"plan"} });
        let mut codex_start = codex.clone();
        create(ProviderId::Codex, &mut codex_start).unwrap();
        turn(ProviderId::Codex, &mut codex).unwrap();
        assert_eq!(codex_start["config"]["model_reasoning_effort"], "high");
        assert_eq!(codex_start["permissionMode"], "native:work");
        assert_eq!(codex["collaborationMode"]["settings"]["model"], "owned");
        assert_eq!(codex["collaborationMode"]["settings"]["reasoning_effort"], "high");
        assert!(codex.get(FIELD).is_none());

        let mut dsh = json!({"model":"old","agclioDraftControls":{"model":"p:new","reasoningEffort":"high","permissionPreset":"safe","mode":"plan"}});
        create(ProviderId::Dsh, &mut dsh).unwrap();
        assert_eq!(dsh["model"], "p:new");
        assert_eq!(dsh["dshDraft"], json!({"reasoningModel":"p:new","reasoningEffort":"high","permissionPreset":"safe","mode":"plan"}));

        let mut paseo = json!({"initialPrompt":"keep","agclioDraftControls":{"model":"new","modeId":"review","thinkingOptionId":"high"}});
        create(ProviderId::Paseo, &mut paseo).unwrap();
        assert_eq!(paseo["initialPrompt"], "keep");
        assert_eq!(paseo["model"], "new");
        assert_eq!(paseo["modeId"], "review");
        assert_eq!(paseo["thinkingOptionId"], "high");
        assert!(paseo.get(FIELD).is_none());

        let mut acp = json!({"agclioDraftControls":{"approval":false,"mode":"review"}});
        create(ProviderId::Acp, &mut acp).unwrap();
        assert!(acp["configOptions"].as_array().unwrap().contains(&json!({"configId":"approval","value":false})));

        let mut open = json!({"variant":"old","agclioDraftControls":{"model":"p/new","permission":"ask"}});
        create(ProviderId::Opencode, &mut open).unwrap();
        assert_eq!(open, json!({"model":"p/new","permissionMode":"ask"}));

        let mut claude = json!({"agclioComposer":{"firstTurn":true},"agclioDraftControls":{"permission_mode":"plan","effort":"high","fast_mode":false}});
        turn(ProviderId::Claude, &mut claude).unwrap();
        assert_eq!(claude["agclioClaudeInitialControls"], json!({"permissionMode":"plan","effort":"high","fastMode":false}));

        let mut agy = json!({"agclioComposer":{"firstTurn":true},"agclioDraftControls":{"planningMode":false,"thinking":true}});
        turn(ProviderId::Agy, &mut agy).unwrap();
        assert_eq!(agy["planningMode"], false);
        assert_eq!(agy["thinking"], true);
    }

    #[test]
    fn rejects_non_first_turn_and_unrecognized_config_names() {
        let mut follow_up = json!({"agclioDraftControls":{"model":"owned"}});
        assert!(turn(ProviderId::Codex, &mut follow_up).is_err());
        let mut not_a_control = json!({"agclioDraftControls":{"runtimeId":"unowned"}});
        assert!(create(ProviderId::Agy, &mut not_a_control).is_err());
        let mut forged = json!({"agclioClaudeInitialControls":{"permissionMode":"plan"}});
        assert!(turn(ProviderId::Claude, &mut forged).is_err());
    }
}
