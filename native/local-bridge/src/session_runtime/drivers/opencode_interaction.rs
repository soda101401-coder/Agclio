//! Native form/question responses and validation.
use super::*;

pub(super) fn native_interaction_reply(pending: &crate::session_runtime::types::ApprovalItem, result: Option<&Value>, error: Option<&Value>) -> Result<Option<(&'static str, Value)>, DriverError> {
    let id=&pending.request_id;
    let body=result.unwrap_or(&Value::Null);
    match pending.kind.as_str() {
        "form.created" => {
            if error.is_some() || matches!(body["action"].as_str(), Some("cancel"|"decline")) { return Ok(Some(("form_cancel",json!({"formId":id})))); }
            if body.get("action").is_some()&&body["action"]!="accept" {return Err(DriverError::bad_request("Invalid OpenCode form action"));}
            let answer=body.get("answer").or_else(||body.get("content")).filter(|v|v.is_object()).ok_or_else(||DriverError::bad_request("OpenCode form requires an answer object"))?;
            let fields=pending.payload["fields"].as_array().ok_or_else(||DriverError::conflict("OpenCode form fields are unavailable"))?;
            let keys:std::collections::HashSet<&str>=fields.iter().filter_map(|f|f["key"].as_str()).collect();
            if keys.len()!=fields.len()||answer.as_object().unwrap().keys().any(|k|!keys.contains(k.as_str())){return Err(DriverError::bad_request("OpenCode form answer fields changed"));}
            return Ok(Some(("form_reply",json!({"formId":id,"answer":answer}))));
        }
        "question.asked" => {
            if error.is_some(){return Ok(Some(("question_reject",json!({"questionId":id}))));}
            let questions=pending.payload["questions"].as_array().ok_or_else(||DriverError::conflict("OpenCode questions are unavailable"))?;
            let mut ids=std::collections::HashSet::new();
            let ordered=if let Some(raw)=body["answers"].as_array(){raw.clone()}else{
                let answers=body["answers"].as_object().ok_or_else(||DriverError::bad_request("OpenCode question requires answers"))?;
                let mut rows=Vec::with_capacity(questions.len());
                for (index,q) in questions.iter().enumerate(){
                    let fallback=format!("q_{}",index+1); let qid=q["id"].as_str().filter(|id|!id.is_empty()).unwrap_or(&fallback);
                    if !ids.insert(qid.to_owned()){return Err(DriverError::conflict("OpenCode question IDs are ambiguous"));}
                    rows.push(answers.get(qid).ok_or_else(||DriverError::bad_request("OpenCode question ID changed"))?.clone());
                }
                if answers.len()!=rows.len(){return Err(DriverError::bad_request("OpenCode question contains unknown answers"));}
                rows
            };
            if questions.len()!=ordered.len()||!ordered.iter().all(|r|r.as_array().is_some_and(|row|row.iter().all(Value::is_string))){return Err(DriverError::bad_request("OpenCode question requires ordered answer arrays"));}
            Ok(Some(("question_reply",json!({"questionId":id,"answers":ordered}))))
        }
        "permission.asked"|"permission.updated"=>Ok(None),
        _=>Err(DriverError::conflict("Unknown OpenCode native pending request type")),
    }
}

#[cfg(test)]
mod unified_response_tests {
    use super::*;
    use crate::session_runtime::types::ApprovalItem;
    fn pending(kind:&str,payload:Value)->ApprovalItem{ ApprovalItem{request_id:"r".into(),kind:kind.into(),title:"Request".into(),preview:None,options:vec![],payload} }
    #[test] fn question_answers_follow_native_order_not_map_order(){
        let p=pending("question.asked",json!({"questions":[{"id":"z"},{"id":"a"}]}));
        let r=json!({"answers":{"a":["2"],"z":["1"]}});
        assert_eq!(native_interaction_reply(&p,Some(&r),None).unwrap(),Some(("question_reply",json!({"questionId":"r","answers":[["1"],["2"]]}))));
        assert!(native_interaction_reply(&p,Some(&json!({"answers":{"wrong":["1"],"a":["2"]}})),None).is_err());
        let p=pending("question.asked",json!({"questions":[{},{}]}));
        assert!(native_interaction_reply(&p,Some(&json!({"answers":{"q_1":["first"],"q_2":["second"]}})),None).is_ok());
    }
    #[test] fn form_uses_native_keys_and_cancel_is_not_permission(){
        let p=pending("form.created",json!({"fields":[{"key":"choice"}]}));
        assert_eq!(native_interaction_reply(&p,Some(&json!({"action":"accept","content":{"choice":true}})),None).unwrap(),Some(("form_reply",json!({"formId":"r","answer":{"choice":true}}))));
        assert!(native_interaction_reply(&p,Some(&json!({"action":"accept","content":{"other":true}})),None).is_err());
        assert_eq!(native_interaction_reply(&p,Some(&json!({"action":"cancel"})),None).unwrap(),Some(("form_cancel",json!({"formId":"r"}))));
    }
}

