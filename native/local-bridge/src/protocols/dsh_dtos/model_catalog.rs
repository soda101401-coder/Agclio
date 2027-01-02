//! Single native model-directory projection shared by settings and session controls.
use super::super::{obj_bool, obj_str};
use super::{non_empty_str, obj_i64};
use serde_json::{json, Map, Value};

fn native_id(map: &Map<String, Value>, key: &str) -> Option<String> {
    obj_str(map, key).filter(|id| !id.trim().is_empty()).map(str::to_owned)
}

pub fn normalize_model_catalog(native: &Value) -> Value {
    let default = native.get("default").or_else(|| native.get("defaultModel"))
        .and_then(Value::as_object).and_then(|m| Some(json!({
            "provider": native_id(m, "provider")?,
            "model": native_id(m, "model")?,
            "reasoningEffort": native_id(m, "reasoningEffort").or_else(|| native_id(m, "reasoning_effort"))
        })));
    let complete = native["groups"].is_array() && native["failures"].is_array();
    let failed: Option<Vec<String>> = complete.then(|| native["failures"].as_array().into_iter().flatten()
        .filter_map(|f| f["id"].as_str().map(str::to_owned)).collect());
    let providers: Vec<_> = native.get("groups").or_else(|| native.get("providers"))
        .and_then(Value::as_array).into_iter().flatten().filter_map(|p| {
            let group = p.as_object()?;
            let pid = native_id(group, "id").or_else(|| native_id(group, "provider"))?;
            let name = non_empty_str(group, "name").or_else(|| non_empty_str(group, "displayName"))
                .unwrap_or_else(|| pid.clone());
            let available = obj_bool(group, "available") != Some(false);
            let models: Vec<_> = p["models"].as_array().into_iter().flatten().filter_map(|m| {
                let model = m.as_object()?;
                let id = native_id(model, "id")?;
                let levels = m["reasoning"].get("efforts").or_else(|| m["reasoning"].get("levels"))
                    .or_else(|| m.get("reasoningEfforts")).or_else(|| m.get("reasoning_efforts"))
                    .or_else(|| m.get("thinkingLevels")).or_else(|| m.get("effortLevels"))
                    .and_then(Value::as_array);
                let choices: Vec<_> = levels.into_iter().flatten().filter_map(|v| {
                    let id = v.as_str().or_else(|| v["id"].as_str()).or_else(|| v["value"].as_str())
                        .or_else(|| v["level"].as_str())?;
                    if id.trim().is_empty() { return None; }
                    Some(json!({"id":id,"value":id,"label":v["name"].as_str().or_else(||v["label"].as_str()).unwrap_or(id)}))
                }).collect();
                let default_effort = m["reasoning"]["defaultEffort"].as_str()
                    .or_else(||m["reasoning"]["default_effort"].as_str())
                    .filter(|s| choices.iter().any(|e|e["id"].as_str()==Some(*s)));
                let inputs = m.get("inputModalities").or_else(||m.get("input_modalities")).or_else(||m.get("input"))
                    .or_else(||m["capabilities"].get("inputModalities")).or_else(||m["modalities"].get("input"))
                    .and_then(Value::as_array);
                let capabilities = m["capabilities"].as_object();
                let images = obj_bool(model, "supportsImages").or_else(||obj_bool(model,"supports_images"))
                    .or_else(||obj_bool(model,"imageInput")).or_else(||obj_bool(model,"image_input"))
                    .or_else(||capabilities.and_then(|c|obj_bool(c,"image").or_else(||obj_bool(c,"vision")).or_else(||obj_bool(c,"supportsImages"))))
                    .or_else(||inputs.filter(|v|!v.is_empty()).map(|v|v.iter().any(|x|x.as_str().is_some_and(|s|s.trim().eq_ignore_ascii_case("image")))));
                let efforts: Vec<_> = choices.iter().filter_map(|e|e["id"].as_str()).collect();
                Some(json!({
                    "providerId":pid,"providerName":name,"modelId":id,
                    "displayName":non_empty_str(model,"name").or_else(||non_empty_str(model,"displayName")).or_else(||non_empty_str(model,"label")).unwrap_or_else(||id.clone()),
                    "contextWindow":obj_i64(model,"contextWindow").or_else(||obj_i64(model,"context_window")),
                    "maxOutputTokens":obj_i64(model,"maxOutputTokens").or_else(||obj_i64(model,"max_output_tokens")).or_else(||obj_i64(model,"maxTokens")),
                    "reasoningEfforts":efforts,"reasoningEffortChoices":choices,
                    "effortsKnown":levels.is_some()||complete,"defaultReasoningEffort":default_effort,"supportsImages":images
                }))
            }).collect();
            Some(json!({"id":pid,"name":name,"available":available,"models":models}))
        }).collect();
    json!({"providers":providers,"defaultSelection":default,"failedModelProviders":failed})
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn model_directory_supports_nested_levels_and_input_modalities() {
        let catalog = normalize_model_catalog(&json!({"providers": [{"id": "p", "models": [{
            "id": "m",
            "reasoning": {"levels": [{"id": "low"}, {"level": "high"}]},
            "modalities": {"input": ["text", "image"]}
        }]}]}));
        let model = &catalog["providers"][0]["models"][0];
        assert_eq!(model["reasoningEfforts"], json!(["low", "high"]));
        assert_eq!(model["supportsImages"], true);
    }

    #[test]
    fn model_directory_preserves_disabled_groups_and_unknown_native_fields() {
        let catalog=normalize_model_catalog(&json!({"default":{"provider":"p","model":"m","reasoningEffort":"mid"},
            "groups":[{"id":"p","name":"Provider","models":[{"id":"m","reasoning":{"efforts":[{"id":"low","label":"Low"},"high"],"defaultEffort":"mid"},
                "inputModalities":["text","image"],"contextWindow":4096}, {"id":"unknown"}]},
                {"id":"disabled","available":false,"models":[{"id":"old"}]}],"failures":[{"id":"disabled"}]}));
        assert_eq!(catalog["defaultSelection"]["model"],"m");
        assert_eq!(catalog["failedModelProviders"],json!(["disabled"]));
        assert_eq!(catalog["providers"][1]["available"],false);
        assert_eq!(catalog["providers"][1]["models"][0]["modelId"],"old");
        let model=&catalog["providers"][0]["models"][0];
        assert_eq!(model["reasoningEfforts"],json!(["low","high"]));
        assert_eq!(model["reasoningEffortChoices"][0]["label"],"Low");
        assert!(model["defaultReasoningEffort"].is_null());
        assert_eq!(model["supportsImages"],true);
        assert_eq!(model["contextWindow"],4096);
        assert!(catalog["providers"][0]["models"][1]["supportsImages"].is_null());
        let partial=normalize_model_catalog(&json!({"providers":[{"id":"p","models":[{"id":"m","supportsImages":false}]}]}));
        assert!(partial["failedModelProviders"].is_null());
        assert_eq!(partial["providers"][0]["models"][0]["effortsKnown"],false);
        assert_eq!(partial["providers"][0]["models"][0]["supportsImages"],false);
        let exact=normalize_model_catalog(&json!({"groups":[{"id":" p ","models":[{"id":" m ","reasoning":{"efforts":[" custom "]}}]}]}));
        assert_eq!(exact["providers"][0]["id"]," p ");
        assert_eq!(exact["providers"][0]["models"][0]["modelId"]," m ");
        assert_eq!(exact["providers"][0]["models"][0]["reasoningEfforts"],json!([" custom "]));
    }
}
