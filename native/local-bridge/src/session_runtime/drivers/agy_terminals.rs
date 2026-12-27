//! Read-only terminal inventory and exact native identity checks.
use super::*;
use std::collections::HashMap;

fn rows(receipt: &Value) -> Result<&[Value], DriverError> {
    repeated(receipt, "terminals").ok_or_else(|| DriverError::unavailable("Invalid AGY terminal inventory"))
}
fn integer(v: &Value) -> Option<i64> {
    v.as_i64().or_else(|| v.as_str()?.parse().ok())
}
fn timestamp(v: &Value) -> Option<String> {
    if let Some(s) = v.as_str().map(str::trim).filter(|s| !s.is_empty()) {
        return Some(s.to_owned());
    }
    let obj = v.as_object()?;
    // Protobuf Timestamp defaults are valid only for omitted members.
    let seconds = match obj.get("seconds") { Some(value) => integer(value)?, None => 0 };
    let nanos = match obj.get("nanos") { Some(value) => integer(value)?, None => 0 };
    if !(-62135596800..=253402300799).contains(&seconds) || !(0..1_000_000_000).contains(&nanos) {
        return None;
    }
    Some(format!("{seconds}:{nanos}"))
}
fn terminal(row: &Value, conversation_id: &str) -> Option<Value> {
    let id = text(&row["terminalId"]);
    if id.is_empty() || id.chars().count() > 256 || text(&row["conversationId"]) != conversation_id ||
        !text(&row["projectId"]).is_empty() { return None; }
    let pid = integer(&row["pid"]).filter(|n| *n > 0 && *n <= i32::MAX as i64);
    Some(json!({"id":id,"title":clipped(&row["title"],256),"cwd":clipped(&row["cwd"],2048),
        "pid":pid,"workspaceUri":clipped(&row["workspaceUri"],2048),"createdAt":timestamp(&row["createdAt"])}))
}
pub(super) fn project(receipt: &Value, conversation_id: &str) -> Result<Value, DriverError> {
    let raw = rows(receipt)?;
    let mut counts = HashMap::new();
    for row in raw { *counts.entry(text(&row["terminalId"])).or_insert(0usize) += 1; }
    let entries: Vec<_> = raw.iter().filter(|row| counts.get(text(&row["terminalId"])) == Some(&1))
        .filter_map(|row| terminal(row, conversation_id)).take(200).collect();
    Ok(json!({"omitted":raw.len()-entries.len(),"terminals":entries}))
}
pub(super) fn validate_close(receipt: &Value, conversation_id: &str, id: &str,
    expected: &Value) -> Result<(), DriverError> {
    let mut matches = rows(receipt)?.iter().filter(|row| text(&row["terminalId"]) == id);
    let row = matches.next().and_then(|row| terminal(row, conversation_id));
    if matches.next().is_some() || row.as_ref().is_none_or(|row|
        row["pid"].is_null() || row["createdAt"].is_null() || row != expected) {
        return Err(DriverError::conflict("Native terminal identity changed"));
    }
    Ok(())
}
pub(super) fn still_listed(receipt: &Value, id: &str) -> Result<bool, DriverError> {
    Ok(rows(receipt)?.iter().any(|row| text(&row["terminalId"]) == id))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn row(id: &str, owner: &str, pid: i32) -> Value {
        json!({"terminalId":id,"conversationId":owner,"pid":pid,"createdAt":{"seconds":"42","nanos":5},
            "title":"shell","cwd":"/workspace","workspaceUri":"file:///workspace"})
    }
    #[test]
    fn native_terminal_identity_is_unique_and_bound_to_conversation() {
        let receipt=json!({"terminals":[row("a","session",3),row("b","other",4),row("c","session",5),row("c","session",6)]});
        let result=project(&receipt,"session").unwrap();
        assert_eq!(result["omitted"],3);
        let chosen=&result["terminals"][0];
        assert_eq!(chosen["createdAt"],"42:5");
        assert!(validate_close(&receipt,"session","a",chosen).is_ok());
        assert!(validate_close(&receipt,"other","a",chosen).is_err());
        let changed=json!({"terminals":[row("a","session",99)]});
        assert!(validate_close(&changed,"session","a",chosen).is_err());
        assert!(validate_close(&receipt,"session","c",chosen).is_err());
        assert!(still_listed(&receipt,"a").unwrap());
        assert!(!still_listed(&json!({}),"a").unwrap());
    }
    #[test]
    fn invalid_or_missing_identity_cannot_confirm_close() {
        let mut item=row("a","session",0); item["createdAt"]=json!({"seconds":"invalid"});
        let receipt=json!({"terminals":[item]});
        let inventory=project(&receipt,"session").unwrap();
        assert!(inventory["terminals"][0]["createdAt"].is_null());
        assert!(validate_close(&receipt,"session","a",&inventory["terminals"][0]).is_err());
        assert!(project(&json!({"terminals":"bad"}),"session").is_err());
    }
}
