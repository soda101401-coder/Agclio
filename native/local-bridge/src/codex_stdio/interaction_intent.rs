//! Translate only common request intents; explicit native replies remain untouched.
use crate::session_runtime::{driver::DriverError, question_intent};
use serde_json::{json, Map, Value};

pub(super) fn native_reply(frame: &Value, field: &'static str, value: Value)
    -> Result<(&'static str, Value), DriverError> {
    let method = frame["method"].as_str().unwrap_or("");
    let params = &frame["params"];
    if field == "error" && value["cancelled"].as_bool() == Some(true) {
        let reply = match method {
            "item/tool/requestUserInput" => json!({"answers":{}}),
            "item/permissions/requestApproval" => json!({"permissions":{},"scope":"turn"}),
            "item/commandExecution/requestApproval" | "item/fileChange/requestApproval" => json!({"decision":"cancel"}),
            "applyPatchApproval" | "execCommandApproval" => json!({"decision":"abort"}),
            "mcpServer/elicitation/request" => json!({"action":"cancel","content":null,"_meta":null}),
            _ => return Ok(("error", json!({"code":-32800,"message":"Request cancelled"}))),
        };
        return Ok(("result", reply));
    }
    if field != "result" { return Ok((field, value)); }
    if method == "item/tool/requestUserInput" && question_intent::is_structured_response(&value) {
        let questions = params["questions"].as_array()
            .ok_or_else(|| DriverError::conflict("Codex questions are unavailable"))?;
        let ordered = question_intent::ordered_responses(questions, value["responses"].as_array().unwrap())?;
        let mut answers = Map::new();
        let skip_all = ordered.iter().all(|(_, row)| row["skipped"].as_bool() == Some(true));
        if !skip_all {
            for (question, row) in ordered {
                let id = question["id"].as_str().filter(|id| !id.trim().is_empty())
                    .ok_or_else(|| DriverError::conflict("Missing native Codex question ID"))?;
                let mut answer = if row["skipped"].as_bool() == Some(true) { vec![] } else { row["selectedOptionIds"].as_array().unwrap().clone() };
                if row["skipped"].as_bool() != Some(true) {
                    if let Some(note) = row["customText"].as_str().map(str::trim).filter(|s| !s.is_empty()) {
                        answer.push(json!(format!("user_note: {note}")));
                    }
                }
                answers.insert(id.to_owned(), json!({"answers":answer}));
            }
        }
        return Ok(("result", json!({"answers":answers})));
    }
    if method == "mcpServer/elicitation/request" && value.get("_meta").is_none() {
        if let Some(action) = value["action"].as_str().filter(|a| matches!(*a,"accept"|"decline"|"cancel")) {
            let content = if action == "accept" { value["content"].clone() } else { Value::Null };
            return Ok(("result", json!({"action":action,"content":content,"_meta":null})));
        }
    }
    let Some(choice) = value["choiceId"].as_str() else { return Ok((field, value)); };
    let reply = match method {
        "item/permissions/requestApproval" => match choice {
            "allow" | "accept" => json!({"permissions":params["permissions"].as_object().cloned().unwrap_or_default(),"scope":"turn"}),
            "deny" | "decline" | "cancel" => json!({"permissions":{},"scope":"turn"}),
            _ => return Err(DriverError::bad_request("Unknown Codex permission choice")),
        },
        "item/commandExecution/requestApproval" | "item/fileChange/requestApproval" => {
            if let Some(available) = params["availableDecisions"].as_array() {
                if !available.contains(&json!(choice)) {
                    return Err(DriverError::bad_request("Codex did not offer this decision"));
                }
            }
            json!({"decision":choice})
        }
        "applyPatchApproval" | "execCommandApproval" => {
            let decision = match choice {
                "accept" => "approved",
                "acceptForSession" => "approved_for_session",
                "decline" => "denied",
                "cancel" => "abort",
                other => other,
            };
            json!({"decision":decision})
        }
        _ => return Ok((field,value)),
    };
    Ok(("result", reply))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn question_notes_skip_and_cancel_preserve_native_wire() {
        let frame = json!({"method":"item/tool/requestUserInput","params":{"questions":[{"id":"first","question":"Same"},{"id":"second","question":"Same"}]}});
        let result = json!({"answers":{"wrong":[]}, "responses":[{"questionId":"second","selectedOptionIds":["B"],"skipped":true},{"questionId":"first","selectedOptionIds":["A"],"customText":"note"}]});
        assert_eq!(native_reply(&frame,"result",result.clone()).unwrap().1,json!({"answers":{"first":{"answers":["A","user_note: note"]},"second":{"answers":[]}}}));
        let mut skipped=result.clone();skipped["responses"][1]["skipped"]=json!(true);
        assert_eq!(native_reply(&frame,"result",skipped).unwrap().1,json!({"answers":{}}));
        assert_eq!(native_reply(&frame,"error",json!({"cancelled":true})).unwrap(),("result",json!({"answers":{}})));
        let mut invalid=result;invalid["responses"][0]["questionId"]=json!("bogus");
        assert!(native_reply(&frame,"result",invalid).is_err());
    }

    #[test]
    fn decisions_keep_native_permissions_and_explicit_specialized_replies() {
        let f=json!({"method":"item/commandExecution/requestApproval","params":{"availableDecisions":["acceptForSession","decline"]}});
        assert_eq!(native_reply(&f,"result",json!({"choiceId":"acceptForSession","decision":"acceptForSession"})).unwrap().1,json!({"decision":"acceptForSession"}));
        assert!(native_reply(&f,"result",json!({"choiceId":"accept"})).is_err());
        let explicit=json!({"decision":{"acceptWithExecpolicyAmendment":{"execpolicy_amendment":["git","status"]}}});
        assert_eq!(native_reply(&f,"result",explicit.clone()).unwrap().1,explicit);
        let p=json!({"method":"item/permissions/requestApproval","params":{"permissions":{"fileSystem":{"read":["/root"]}}}});
        assert_eq!(native_reply(&p,"result",json!({"choiceId":"allow"})).unwrap().1,json!({"permissions":{"fileSystem":{"read":["/root"]}},"scope":"turn"}));
    }
}
