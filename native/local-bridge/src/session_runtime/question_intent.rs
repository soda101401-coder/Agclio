//! Match a UI response to the questions of the already-published request.
use super::driver::DriverError;
use serde_json::Value;
use std::collections::HashSet;

pub(crate) fn question_presentation(input: &Value) -> Value {
    if input["questions"].as_array().is_none_or(|rows| rows.is_empty()) {
        return serde_json::json!({"kind":"unsupported"});
    }
    let mut presentation = input.clone();
    presentation["kind"] = serde_json::json!("question");
    presentation
}

pub(crate) fn is_structured_response(result: &Value) -> bool {
    result["responses"].as_array().is_some_and(|rows| rows.iter().any(|row| row.get("questionId").is_some()))
}

pub(crate) fn ordered_responses<'a>(
    questions: &'a [Value], responses: &'a [Value],
) -> Result<Vec<(&'a Value, &'a Value)>, DriverError> {
    if questions.len() != responses.len() { return Err(DriverError::bad_request("Question count changed")); }
    let mut observed = HashSet::new();
    questions.iter().enumerate().map(|(index, question)| {
        let fallback = format!("q_{}", index + 1);
        let id = question["id"].as_str().map(str::trim).filter(|s| !s.is_empty()).unwrap_or(&fallback);
        if !observed.insert(id.to_owned()) { return Err(DriverError::conflict("Native question IDs are ambiguous")); }
        let mut matching = responses.iter().filter(|response| response["questionId"].as_str() == Some(id));
        let response = matching.next().ok_or_else(|| DriverError::bad_request("Question ID changed"))?;
        if matching.next().is_some() { return Err(DriverError::bad_request("Duplicate question response")); }
        if !response["selectedOptionIds"].as_array().is_some_and(|ids| ids.iter().all(Value::is_string)) {
            return Err(DriverError::bad_request("Expected selected option IDs"));
        }
        if response.get("customText").is_some_and(|value| !value.is_null() && !value.is_string()) {
            return Err(DriverError::bad_request("Expected custom answer text"));
        }
        Ok((question, response))
    }).collect()
}
