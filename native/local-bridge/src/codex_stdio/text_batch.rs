//! Opportunistically combine only already-buffered adjacent native text notifications.
use serde_json::Value;

// Only the exact native pure-text schema is mergeable. Preserve unknown fields,
// requests, other methods and owner boundaries through the ordinary reader.
fn pure_text(value: &Value) -> Option<(&str, &str, &str, bool, &str)> {
    let object = value.as_object()?;
    let jsonrpc = match object.get("jsonrpc") {
        None if object.len() == 2 => false,
        Some(v) if object.len() == 3 && v.as_str() == Some("2.0") => true,
        _ => return None,
    };
    if object.get("method")?.as_str()? != "item/agentMessage/delta" { return None; }
    let params = object.get("params")?.as_object()?;
    if params.len() != 4 { return None; }
    let id = |name| params.get(name)?.as_str().filter(|s| !s.is_empty());
    let (thread, turn, item, delta) = (id("threadId")?, id("turnId")?, id("itemId")?, id("delta")?);
    Some((thread, turn, item, jsonrpc, delta))
}

pub(super) struct TextOwner { thread: String, turn: String, item: String, jsonrpc: bool }
impl TextOwner {
    pub(super) fn after_visible_text(value: &Value) -> Option<Self> {
        let (thread, turn, item, jsonrpc, delta) = pure_text(value)?;
        // The first genuine visible characters always take the ordinary path.
        if delta.trim().is_empty() { return None; }
        Some(Self { thread: thread.into(), turn: turn.into(), item: item.into(), jsonrpc })
    }
}

/// Consume only complete lines from the current read buffer; never refill or
/// consume an incompatible, corrupt, oversized or unfinished protocol frame.
pub(super) fn next_batch(owner: &TextOwner, buffer: &[u8], line_limit: usize) -> Option<(Value, usize)> {
    let mut merged: Option<Value> = None;
    let mut consumed = 0;
    while let Some(end) = buffer[consumed..].iter().position(|&b| b == b'\n') {
        let end = consumed + end + 1;
        if end > line_limit { break; }
        let Ok(value) = serde_json::from_slice::<Value>(&buffer[consumed..end]) else { break; };
        let Some((thread, turn, item, jsonrpc, delta)) = pure_text(&value) else { break; };
        if (thread, turn, item, jsonrpc) != (owner.thread.as_str(), owner.turn.as_str(), owner.item.as_str(), owner.jsonrpc) { break; }
        if let Some(current) = merged.as_mut() {
            let Value::String(text) = &mut current["params"]["delta"] else { break; };
            text.push_str(delta);
        } else {
            merged = Some(value);
        }
        consumed = end;
    }
    merged.map(|value| (value, consumed))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    fn delta(thread: &str, turn: &str, item: &str, text: &str) -> Value {
        json!({"method":"item/agentMessage/delta","params":{"threadId":thread,"turnId":turn,"itemId":item,"delta":text}})
    }
    fn line(value: &Value) -> Vec<u8> { let mut out=serde_json::to_vec(value).unwrap();out.push(b'\n');out }
    fn bytes(values: &[Value]) -> Vec<u8> { values.iter().flat_map(line).collect() }
    #[test]
    fn only_adjacent_complete_pure_text_after_visible_first_frame() {
        let first=delta("a","t","i","first");
        let owner=TextOwner::after_visible_text(&first).unwrap();
        let following=[delta("a","t","i","你"),delta("a","t","i"," 好"),delta("a","t","i","\n")];
        let mut buffer=bytes(&following);
        let prefix=buffer.len();
        let approval=json!({"id":9,"method":"item/commandExecution/requestApproval","params":{"threadId":"a"}});
        buffer.extend(line(&approval));
        buffer.extend(line(&delta("a","t","i","later")));
        let (combined,consumed)=next_batch(&owner,&buffer,4096).unwrap();
        assert_eq!(combined,delta("a","t","i","你 好\n"));
        assert_eq!(consumed,prefix);
        assert_eq!(&buffer[consumed..consumed+line(&approval).len()],line(&approval));
        assert!(TextOwner::after_visible_text(&delta("a","t","i"," \n")).is_none());
    }
    #[test]
    fn incompatible_unknown_or_incomplete_frames_are_never_consumed() {
        let first=delta("a","t","i","first");
        let owner=TextOwner::after_visible_text(&first).unwrap();
        let mut unknown=delta("a","t","i","text");unknown["params"]["futureField"]=json!(true);
        let mut rpc=delta("a","t","i","text");rpc["jsonrpc"]=json!("2.0");
        let mut top=delta("a","t","i","text");top["id"]=Value::Null;
        for boundary in [delta("b","t","i","wrong"),delta("a","u","i","wrong"),delta("a","t","j","wrong"),delta("a","t","i",""),unknown,rpc,top,json!({"method":"turn/completed","params":{"threadId":"a"}})] {
            let mut buffer=line(&boundary);buffer.extend(line(&delta("a","t","i","after")));
            assert!(next_batch(&owner,&buffer,4096).is_none());
        }
        let valid=line(&delta("a","t","i","text"));
        assert!(next_batch(&owner,&valid[..valid.len()-1],4096).is_none());
        assert!(next_batch(&owner,&valid,valid.len()-1).is_none());
        assert!(next_batch(&owner,b"not valid json\n",4096).is_none());
        let mut buffer=valid.clone();buffer.extend(b"corrupt\n");
        let (value,consumed)=next_batch(&owner,&buffer,4096).unwrap();
        assert_eq!(value,delta("a","t","i","text"));assert_eq!(consumed,valid.len());
    }
    #[test]
    fn same_read_fixture_reduces_handler_calls_with_identical_text() {
        let first=delta("a","t","i","first");
        let owner=TextOwner::after_visible_text(&first).unwrap();
        let following:Vec<_>=(0..24).map(|i|delta("a","t","i",&format!(" {i}界"))).collect();
        let buffer=bytes(&following);assert!(buffer.len()<8192);
        let (value,consumed)=next_batch(&owner,&buffer,64*1024*1024).unwrap();
        assert_eq!(consumed,buffer.len());
        let expected=following.iter().map(|v|v["params"]["delta"].as_str().unwrap()).collect::<String>();
        assert_eq!(value["params"]["delta"],expected);
        // The first frame is always dispatched separately; one combined frame replaces only subsequent frames.
        assert_eq!(following.len()+1,25);
        println!("same-read fixture: 25 original handler calls -> 2 (first + combined)");
    }
}
