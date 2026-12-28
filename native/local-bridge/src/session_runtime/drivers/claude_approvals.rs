use super::*;

pub(crate) fn build_approval_frames(
    pending: Option<&ApprovalItem>,
    request_id: &str,
    result: Option<Value>,
    error: Option<Value>,
) -> Result<(Value, Option<Value>, Option<String>), DriverError> {
    let payload = pending.map(|p| &p.payload);
    let is_can_use_tool = payload.and_then(|p| p["subtype"].as_str()) == Some("can_use_tool");
    let tool_name = payload.and_then(|p| p["tool_name"].as_str()).unwrap_or("");
    let tool_use_id = payload
        .and_then(|p| p["tool_use_id"].as_str())
        .map(str::to_owned);
    let orig_input = payload
        .and_then(|p| p.get("input"))
        .filter(|v| v.is_object())
        .cloned()
        .unwrap_or_else(|| json!({}));

    if let (None, Some(err)) = (&result, &error) {
        if is_can_use_tool {
            let reason = err
                .as_str()
                .or_else(|| err["message"].as_str())
                .filter(|s| !s.is_empty())
                .unwrap_or("User rejected this tool call.");
            let interrupt = err["interrupt"].as_bool().filter(|b| *b);
            let mut body = json!({ "behavior": "deny", "message": reason });
            if let Some(i) = interrupt {
                body["interrupt"] = json!(i);
            }
            if let Some(tid) = &tool_use_id {
                body["toolUseID"] = json!(tid);
            }
            return Ok((
                json!({
                    "type": "control_response",
                    "response": { "subtype": "success", "request_id": request_id, "response": body }
                }),
                None,
                None,
            ));
        }
        return Ok((
            json!({
                "type": "control_response",
                "response": {
                    "subtype": "error",
                    "request_id": request_id,
                    "error": err.as_str().unwrap_or("denied")
                }
            }),
            None,
            None,
        ));
    }

    let Some(mut res) = result else {
        return Err(DriverError::bad_request(
            "Claude approval requires result or error",
        ));
    };

    // The common dock returns only the chosen native-projected ID. Resolve
    // indexed suggestions against the pending native request, never UI rules.
    let choice=res["choiceId"].as_str().or_else(||res["decision"].as_str()).map(str::to_owned);
    if let Some(choice)=choice.as_deref(){
        if let Some(mode)=choice.strip_prefix("plan:"){
            if !matches!(mode,"acceptEdits"|"default")||tool_name!="ExitPlanMode" {return Err(DriverError::bad_request("Invalid plan response"));}
            res["nextMode"]=json!(mode);
        }else if let Some(index)=choice.strip_prefix("suggestion:"){
            let index=index.parse::<usize>().map_err(|_|DriverError::bad_request("Invalid permission suggestion"))?;
            if payload.and_then(|p|p["permission_suggestions"].as_array()).and_then(|a|a.get(index)).is_none_or(|v|!v.is_object()){return Err(DriverError::bad_request("Claude did not offer this permission suggestion"));}
            res["suggestionIndex"]=json!(index);
        }
    }
    // 1. Plan approval with permission-mode switch
    let next_mode = res["nextMode"]
        .as_str()
        .or_else(|| res["permissionMode"].as_str())
        .or_else(|| res["mode"].as_str())
        .filter(|s| !s.is_empty());
    if let Some(mode) = next_mode {
        if tool_name != "ExitPlanMode" {
            return Err(DriverError::bad_request("Claude Plan exit mode requires an ExitPlanMode request"));
        }
        if !VALID_PERMISSION_MODES.contains(&mode) {
            return Err(DriverError::bad_request(format!(
                "Unsupported Claude permission mode '{mode}'"
            )));
        }
        let mut perm = json!({
            "behavior": "allow",
            "updatedInput": orig_input,
            "updatedPermissions": [{
                "type": "setMode",
                "mode": mode,
                "destination": "session"
            }]
        });
        if let Some(tid) = &tool_use_id {
            perm["toolUseID"] = json!(tid);
        }
        let mode_req = json!({
            "type": "control_request",
            "request_id": format!("mode-{}", new_uuid_v4()),
            "request": { "subtype": "set_permission_mode", "mode": mode }
        });
        return Ok((
            json!({
                "type": "control_response",
                "response": { "subtype": "success", "request_id": request_id, "response": perm }
            }),
            Some(mode_req),
            Some(mode.to_owned()),
        ));
    }

    // 2. AskUserQuestion structured answers
    let is_question = tool_name == "AskUserQuestion"
        || res.get("answers").is_some()
        || res.get("responses").is_some()
        || res["skip"].as_bool() == Some(true);
    if is_question {
        let updated_input = build_ask_user_question_input(&orig_input, &res)?;
        let mut perm = json!({
            "behavior": "allow",
            "updatedInput": updated_input
        });
        if let Some(tid) = &tool_use_id {
            perm["toolUseID"] = json!(tid);
        }
        return Ok((
            json!({
                "type": "control_response",
                "response": { "subtype": "success", "request_id": request_id, "response": perm }
            }),
            None,
            None,
        ));
    }

    let decision = res["decision"].as_str().or_else(|| res["choiceId"].as_str());
    // 3. Always-Allow rule update
    let is_always = res["alwaysAllow"].as_bool() == Some(true)
        || matches!(decision, Some("always_allow" | "alwaysAllow"))
        || res.get("suggestionIndex").is_some()
        || res.get("updatedPermissions").is_some()
        || res.get("rule").is_some();
    if is_always {
        let updated_permissions = if let Some(arr) = res["updatedPermissions"].as_array() {
            Value::Array(arr.clone())
        } else if let Some(rule) = res.get("rule").filter(|v| !v.is_null()) {
            let dest = res["destination"].as_str().unwrap_or("session");
            json!([{
                "type": "addRules",
                "rules": [rule],
                "behavior": "allow",
                "destination": dest,
            }])
        } else {
            let idx = res["suggestionIndex"].as_u64().unwrap_or(0) as usize;
            let suggestion = payload
                .and_then(|p| p["permission_suggestions"].as_array())
                .and_then(|arr| arr.get(idx))
                .filter(|item| item.is_object())
                .ok_or_else(|| DriverError::bad_request("Claude did not offer this permission suggestion"))?;
            json!([suggestion])
        };
        let mut perm = json!({
            "behavior": "allow",
            "updatedInput": orig_input,
            "updatedPermissions": updated_permissions,
        });
        if let Some(tid) = &tool_use_id {
            perm["toolUseID"] = json!(tid);
        }
        return Ok((
            json!({
                "type": "control_response",
                "response": { "subtype": "success", "request_id": request_id, "response": perm }
            }),
            None,
            None,
        ));
    }

    // 4. Deny / Reject / Keep planning via result object
    if matches!(decision, Some("deny" | "reject" | "keep_planning" | "cancel"))
        || res["approved"].as_bool() == Some(false)
    {
        let reason = res["message"]
            .as_str()
            .or_else(|| res["reason"].as_str())
            .or_else(|| res["feedback"].as_str())
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(if decision == Some("keep_planning") {
                "The user wants you to keep planning. Revise the plan before calling ExitPlanMode again."
            } else {
                "User rejected this tool call."
            });
        let mut perm = json!({ "behavior": "deny", "message": reason });
        if res["interrupt"].as_bool() == Some(true) || decision == Some("cancel") {
            perm["interrupt"] = json!(true);
        }
        if let Some(tid) = &tool_use_id {
            perm["toolUseID"] = json!(tid);
        }
        return Ok((
            json!({
                "type": "control_response",
                "response": { "subtype": "success", "request_id": request_id, "response": perm }
            }),
            None,
            None,
        ));
    }

    // 5. Plain allow or raw native response pass-through
    let mut final_res = if res["behavior"].is_string() {
        res
    } else if decision == Some("allow") || res["approved"].as_bool() == Some(true) {
        json!({ "behavior": "allow", "updatedInput": orig_input })
    } else {
        res
    };
    if let Some(obj) = final_res.as_object_mut() {
        if obj.get("behavior").and_then(Value::as_str) == Some("allow")
            && !obj.contains_key("updatedInput")
            && is_can_use_tool
        {
            obj.insert("updatedInput".to_owned(), orig_input);
        }
        if !obj.contains_key("toolUseID") {
            if let Some(tid) = tool_use_id {
                obj.insert("toolUseID".to_owned(), json!(tid));
            }
        }
    }
    Ok((
        json!({
            "type": "control_response",
            "response": { "subtype": "success", "request_id": request_id, "response": final_res }
        }),
        None,
        None,
    ))
}

fn build_ask_user_question_input(orig_input: &Value, res: &Value) -> Result<Value, DriverError> {
    let mut updated = orig_input.as_object().cloned().unwrap_or_default();
    updated.remove("annotations");
    let reports_unanswered = res["reportsUnanswered"].as_bool().unwrap_or(false);

    let structured = crate::session_runtime::question_intent::is_structured_response(res);
    if let Some(ans_obj) = res["answers"].as_object().filter(|_| !structured) {
        updated.insert("answers".to_owned(), Value::Object(ans_obj.clone()));
        if let Some(ann) = res["annotations"].as_object() {
            if !ann.is_empty() {
                updated.insert("annotations".to_owned(), Value::Object(ann.clone()));
            }
        }
        return Ok(Value::Object(updated));
    }

    let questions = orig_input["questions"].as_array().cloned().unwrap_or_default();
    let mut answers = Map::new();
    let mut annotations = Map::new();

    if res["skip"].as_bool() == Some(true) {
        if reports_unanswered {
            for q in &questions {
                if let Some(prompt) = q["question"].as_str() {
                    annotations.insert(prompt.to_owned(), json!({ "unanswered": "dismissed" }));
                }
            }
        }
    } else if let Some(responses) = res["responses"].as_array() {
        let ordered = if structured {
            crate::session_runtime::question_intent::ordered_responses(&questions, responses)?
                .into_iter().map(|(question, response)| (Some(question), response)).collect::<Vec<_>>()
        } else { responses.iter().enumerate().map(|(idx, response)| {
            let q = response["question"].as_str().and_then(|prompt| questions.iter().find(|q| q["question"].as_str() == Some(prompt))).or_else(|| questions.get(idx));
            (q, response)
        }).collect() };
        for (q, resp) in ordered {
            let prompt = if structured { q.and_then(|q| q["question"].as_str()) } else { resp["question"].as_str().or_else(|| q.and_then(|q| q["question"].as_str())) }
                .ok_or_else(|| DriverError::bad_request("AskUserQuestion response missing prompt"))?;
            let multi = q.and_then(|q| q["multiSelect"].as_bool()).unwrap_or(false);
            let skipped = resp["skipped"].as_bool().unwrap_or(false);
            let options = q
                .and_then(|q| q["options"].as_array())
                .cloned()
                .unwrap_or_default();

            let mut selected_labels = Vec::new();
            if !skipped {
                if let Some(ids) = resp["selectedOptionIds"].as_array() {
                    for id_val in ids {
                        let Some(raw) = id_val.as_str() else { continue };
                        let label = options
                            .iter()
                            .enumerate()
                            .find_map(|(opt_idx, opt)| {
                                let opt_id = opt["id"].as_str();
                                let opt_label = opt["label"].as_str()?;
                                if opt_id == Some(raw)
                                    || opt_label == raw
                                    || format!("opt_{opt_idx}") == raw
                                {
                                    Some(opt_label.to_owned())
                                } else {
                                    None
                                }
                            })
                            .unwrap_or_else(|| raw.to_owned());
                        selected_labels.push(label);
                    }
                }
            }
            let note = if skipped {
                ""
            } else {
                resp[if structured { "customText" } else { "writeInResponse" }].as_str().unwrap_or("").trim()
            };
            let answer = if multi {
                let mut parts = selected_labels.clone();
                if !note.is_empty() {
                    parts.push(note.to_owned());
                }
                parts
                    .into_iter()
                    .map(|p| {
                        if p.contains(", ") || p.contains('"') {
                            json!(p).to_string()
                        } else {
                            p
                        }
                    })
                    .collect::<Vec<_>>()
                    .join(", ")
            } else {
                selected_labels
                    .first()
                    .cloned()
                    .unwrap_or_else(|| note.to_owned())
            };

            if !answer.is_empty() {
                answers.insert(prompt.to_owned(), json!(answer));
                if !multi && !selected_labels.is_empty() && !note.is_empty() {
                    annotations.insert(prompt.to_owned(), json!({ "notes": note }));
                }
            } else if reports_unanswered {
                annotations.insert(prompt.to_owned(), json!({ "unanswered": "skipped" }));
            }
        }
    }

    updated.insert("answers".to_owned(), Value::Object(answers));
    if !annotations.is_empty() {
        updated.insert("annotations".to_owned(), Value::Object(annotations));
    }
    Ok(Value::Object(updated))
}

#[cfg(test)]
mod common_question_tests {
    use super::*;
    #[test]
    fn common_response_resolves_native_prompt_value_and_note() {
        let input = json!({"questions":[
            {"id":"a","question":"Choose","multiSelect":false,"options":[{"id":"first","label":"Native A"}]},
            {"question":"Other","multiSelect":false}
        ]});
        let response = json!({"answers":{"a":["wrong"]},"responses":[
            {"questionId":"q_2","selectedOptionIds":[],"skipped":true},
            {"questionId":"a","selectedOptionIds":["first"],"customText":"note"}
        ]});
        let native = build_ask_user_question_input(&input,&response).unwrap();
        assert_eq!(native["answers"],json!({"Choose":"Native A"}));
        assert_eq!(native["annotations"],json!({"Choose":{"notes":"note"}}));
        let mut bad=response;bad["responses"][0]["questionId"]=json!("other");
        assert!(build_ask_user_question_input(&input,&bad).is_err());
        let legacy=json!({"answers":{"Choose":"legacy"}});
        assert_eq!(build_ask_user_question_input(&input,&legacy).unwrap()["answers"],legacy["answers"]);
    }
}
