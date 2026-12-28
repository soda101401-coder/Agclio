use super::*;

pub(super) fn native_responses(payload: Option<&Value>, pending: Option<&ApprovalItem>, skip_all: bool)
    -> Result<Vec<Value>, DriverError> {
    if let Some(result) = payload.filter(|value| crate::session_runtime::question_intent::is_structured_response(value)) {
        let observed = pending.ok_or_else(|| DriverError::conflict("AGY question is no longer pending"))?;
        let native = &observed.payload;
        let params = native.get("presentation").filter(|v| v.is_object())
            .or_else(|| native["requestedInteraction"].get("askQuestion").filter(|v| v.is_object()))
            .or_else(|| native.get("params").filter(|v| v.is_object())).unwrap_or(native);
        let questions = params["questions"].as_array().ok_or_else(|| DriverError::conflict("AGY native questions are unavailable"))?;
        return crate::session_runtime::question_intent::ordered_responses(questions, result["responses"].as_array().unwrap())?
            .into_iter().map(|(question, answer)| {
                let prompt = ["question", "prompt", "text", "header"].iter().find_map(|key| question[*key].as_str().filter(|s| !s.trim().is_empty()))
                    .ok_or_else(|| DriverError::conflict("AGY native question has no prompt"))?;
                let options: Vec<Value> = question["options"].as_array().or_else(|| question["choices"].as_array())
                    .into_iter().flatten().filter_map(|opt| {
                        if let Some(text) = opt.as_str() { return Some(json!({"id": text.trim(), "text": text.trim()})); }
                        let label = ["label", "text", "name", "title", "value", "id"].iter().find_map(|key| opt[*key].as_str().map(str::trim).filter(|s| !s.is_empty()))?;
                        let id = opt["id"].as_str().or_else(|| opt["value"].as_str()).map(str::trim).filter(|s| !s.is_empty()).unwrap_or(label);
                        Some(json!({"id": id, "text": label}))
                    }).collect();
                let skipped = answer["skipped"].as_bool().unwrap_or(skip_all);
                let selected = if skipped { json!([]) } else { answer["selectedOptionIds"].clone() };
                let multi = question["multiSelect"].as_bool().or_else(|| question["isMultiSelect"].as_bool())
                    .or_else(|| question["multiple"].as_bool()).unwrap_or(false);
                Ok(json!({"question": prompt.trim(), "options": options, "isMultiSelect": multi,
                    "selectedOptionIds": selected, "writeInResponse": if skipped { "" } else { answer["customText"].as_str().unwrap_or("") },
                    "skipped": skipped}))
            }).collect();
    }
    // Legacy native DTO callers (including specialized transcript actions) preserve their exact contract.
    Ok(payload
        .and_then(|p| p["responses"].as_array())
        .map(|arr| {
            arr.iter()
                .map(|item| {
                    let options: Vec<Value> = item["options"]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .map(|opt| {
                            let text = opt["text"]
                                .as_str()
                                .filter(|s| !s.is_empty())
                                .or_else(|| opt["label"].as_str())
                                .unwrap_or("");
                            json!({
                                "id": opt["id"].as_str().unwrap_or(""),
                                "text": text
                            })
                        })
                        .collect();
                    let selected: Vec<String> = item["selectedOptionIds"]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .filter_map(Value::as_str)
                        .map(str::to_owned)
                        .collect();
                    json!({
                        "question": item["question"].as_str().unwrap_or(""),
                        "options": options,
                        "isMultiSelect": item["isMultiSelect"].as_bool().unwrap_or(selected.len() > 1),
                        "selectedOptionIds": selected,
                        "writeInResponse": item["writeInResponse"].as_str().unwrap_or(""),
                        "skipped": item["skipped"].as_bool().unwrap_or(skip_all)
                    })
                })
                .collect::<Vec<_>>()
        })
        .unwrap_or_default())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn generic_question_uses_published_native_metadata_and_ids() {
        let pending = ApprovalItem { request_id: "step:5".into(), kind: "ask_question".into(), title: "Ask".into(), preview: None, options: vec![],
            payload: json!({"requestedInteraction":{"askQuestion":{"questions":[
                {"id":"first","question":"Same","options":[{"id":"a","text":"Android"}],"isMultiSelect":true},
                {"id":"second","question":"Same","options":[{"id":"b","text":"Linux"}]}
            ]}}}) };
        let result = json!({"responses":[{"questionId":"second","selectedOptionIds":[],"skipped":true},
            {"questionId":"first","selectedOptionIds":["a"],"customText":"note","question":"forged"}]});
        let native = native_responses(Some(&result), Some(&pending), false).unwrap();
        assert_eq!(native, vec![
            json!({"question":"Same","options":[{"id":"a","text":"Android"}],"isMultiSelect":true,"selectedOptionIds":["a"],"writeInResponse":"note","skipped":false}),
            json!({"question":"Same","options":[{"id":"b","text":"Linux"}],"isMultiSelect":false,"selectedOptionIds":[],"writeInResponse":"","skipped":true})
        ]);
        let mut bad = result; bad["responses"][0]["questionId"] = json!("wrong");
        assert!(native_responses(Some(&bad), Some(&pending), false).is_err());
    }
}
