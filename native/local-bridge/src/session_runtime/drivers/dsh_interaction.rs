use serde_json::{json, Value};

pub(super) fn prompt_mode(params: &Value) -> &str {
    params["mode"].as_str().unwrap_or_else(|| {
        if params["deliveryMode"].as_str() == Some("steer") { "steer" } else { "queue" }
    })
}

pub(super) fn prompt(session: &str, child: bool, request_id: &str, mode: &str, content: Vec<Value>, zone: Option<&str>) -> (&'static str, Value) {
    let mut request = if child { json!({"requestId":request_id,"childSessionId":session,"delivery":mode,"content":content}) } else { json!({"requestId":request_id,"sessionId":session,"mode":mode,"content":content}) };
    if let Some(zone)=zone { request["clientTimeZone"]=json!(zone); }
    (if child {"subagents/prompt"} else {"session/prompt"},json!({"request":request}))
}
pub(super) fn cancel(session:&str,child:bool)->(&'static str, Value){
    if child { ("subagents/interruptByUser",json!({"childSessionId":session})) } else { ("session/cancel",json!({"request":{"sessionId":session}})) }
}
pub(super) fn resume_queue(session:&str)->(&'static str, Value){
    ("session/resumeQueue",json!({"request":{"sessionId":session}}))
}
pub(super) fn follow_address(session:&str,parent:Option<(&str,&str)>)->Value{
    match parent { Some((parent, mode)) => json!({"kind":"subagent","parentSessionId":parent,"childSessionId":session,"mode":mode}), None => json!({"kind":"session","sessionId":session}) }
}
pub(super) fn prompt_admitted(child:bool,reply:&Value)->bool {
    if child { reply["messageId"].as_str().is_some_and(|id|!id.is_empty()) } else { reply["accepted"].as_bool()==Some(true) }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn composer_steering_uses_native_mode_and_preserves_explicit_team_choice() {
        assert_eq!(prompt_mode(&json!({"deliveryMode":"steer"})), "steer");
        assert_eq!(prompt_mode(&json!({"deliveryMode":"followUp"})), "queue");
        assert_eq!(prompt_mode(&json!({})), "queue");
        assert_eq!(prompt_mode(&json!({"deliveryMode":"steer","mode":"queue"})), "queue");
        assert_eq!(prompt_mode(&json!({"deliveryMode":"followUp","mode":"steer"})), "steer");
        let (_, wire) = prompt("native", false, "r", prompt_mode(&json!({"deliveryMode":"steer"})), vec![], None);
        assert_eq!(wire["request"]["mode"], "steer");
    }
    #[test]
    fn child_follow_and_user_controls_use_native_identity() {
        assert_eq!(follow_address("c",Some(("p","continuable"))),json!({"kind":"subagent","parentSessionId":"p","childSessionId":"c","mode":"continuable"}));
        assert_eq!(follow_address("p",None),json!({"kind":"session","sessionId":"p"}));
        assert_eq!(prompt("c",true,"r","queue",vec![json!({"type":"text","text":"yes"})],Some("Asia/Shanghai")),
            ("subagents/prompt",json!({"request":{"childSessionId":"c","requestId":"r","delivery":"queue","content":[{"type":"text","text":"yes"}],"clientTimeZone":"Asia/Shanghai"}})));
        assert_eq!(cancel("c",true),("subagents/interruptByUser",json!({"childSessionId":"c"})));
        assert_eq!(cancel("p",false),("session/cancel",json!({"request":{"sessionId":"p"}})));
    }
    #[test]
    fn explicit_resume_fifo_uses_its_own_native_operation() {
        assert_eq!(resume_queue("s"),("session/resumeQueue",json!({"request":{"sessionId":"s"}})));
    }
    #[test]
    fn child_receipt_identifies_real_admitted_message_not_completion() {
        assert!(prompt_admitted(true,&json!({"messageId":"native-msg"})));
        assert!(!prompt_admitted(true,&json!({"accepted":true})));
        assert!(!prompt_admitted(true,&json!({"messageId":""})));
        assert!(prompt_admitted(false,&json!({"accepted":true})));
    }
}
