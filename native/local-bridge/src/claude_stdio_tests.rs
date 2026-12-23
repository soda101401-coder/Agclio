    use super::*;
    #[test]
    fn android_launch_disables_only_nested_sandbox() {
        let id="12345678-1234-1234-1234-123456789abc";
        let mut plan:Launch=serde_json::from_value(json!({
            "argv_prefix":["/bin/claude"],"cwd":"/workspace","env":{},"resume":false,
            "permission_mode":"default"
        })).unwrap();
        let argv=|p:&Launch,settings:Option<&str>|->Vec<String>{
            let frame=p.frame(id,settings).unwrap();
            serde_json::from_slice::<Value>(&frame).unwrap()["argv"].as_array().unwrap()
                .iter().map(|v|v.as_str().unwrap().to_owned()).collect()
        };
        assert!(!argv(&plan,None).iter().any(|v|v=="--settings"));
        for host in [false,true] {
            plan.execution_id=(!host).then(||"guest".into());
            plan.host_execution_id=host.then(||"host".into());
            let args=argv(&plan,None);
            assert!(args.windows(2).any(|v|v[0]=="--settings"&&v[1]==r#"{"sandbox":{"enabled":false}}"#));
            assert!(args.windows(2).any(|v|v[0]=="--permission-mode"&&v[1]=="default"));
            assert_eq!(argv(&plan,Some("/provider.json")).iter().filter(|v|v.as_str()=="--settings").count(),1);
        }
    }
    #[test]
    fn approval_cannot_be_answered_twice_or_after_cancel() {
        let mut s = Stream::new();
        let req = json!({"type":"control_request","request_id":"a","request":{"subtype":"can_use_tool"}});
        let answer = json!({"type":"control_response","response":{"request_id":"a","subtype":"success","response":{"behavior":"deny"}}});
        assert!(s.admit(&answer).is_err());
        s.receive(req.clone(),100).unwrap();
        s.admit(&answer).unwrap();
        assert!(s.admit(&answer).is_err());
        assert!(s.receive(req,100).is_err());
        s.receive(json!({"type":"control_request","request_id":"b","request":{"subtype":"can_use_tool"}}),100).unwrap();
        s.receive(json!({"type":"control_cancel_request","request_id":"b"}),100).unwrap();
        let cancelled = json!({"type":"control_response","response":{"request_id":"b","subtype":"success"}});
        assert!(s.admit(&cancelled).is_err());
    }
    #[test]
    fn queued_prompts_finish_by_native_uuid_not_result() {
        let mut s=Stream::new();
        for id in ["one","two"] {
            s.admit(&json!({"type":"user","uuid":id,"message":{"role":"user"}})).unwrap();
        }
        s.receive(json!({"type":"command_lifecycle","state":"started","command_uuid":"one"}),100).unwrap();
        s.receive(json!({"type":"result"}),100).unwrap();
        assert_eq!(s.pending_turns(),2);
        s.receive(json!({"type":"command_lifecycle","state":"completed","command_uuid":"two"}),100).unwrap();
        assert_eq!(s.pending_turns(),1);
        assert!(s.admit(&json!({"type":"user","uuid":"two","message":{"role":"user"}})).is_err());
        s.receive(json!({"type":"command_lifecycle","state":"cancelled","command_uuid":"one"}),100).unwrap();
        assert_eq!(s.pending_turns(),0);
    }
    #[test]
    fn history_follows_native_parent_graph() {
        let bytes=br#"{"uuid":"u","type":"user","message":{"role":"user"}}
{"uuid":"a","parentUuid":"u","type":"assistant"}
{"uuid":"s","parentUuid":"a","type":"user","message":{"content":[{"type":"tool_result"}]}}
{"uuid":"t","parentUuid":"a","type":"user","message":{"content":[{"type":"tool_result"}]}}
{"uuid":"b","parentUuid":"t","type":"assistant"}
{"uuid":"side","parentUuid":"b","type":"assistant","isSidechain":true}
"#;
        let history=transcript_chain(bytes).unwrap();
        assert_eq!(history.iter().map(|v|v["uuid"].as_str().unwrap()).collect::<Vec<_>>(),vec!["u","a","s","t","b"]);
    }
    #[test]
    fn rewind_cut_preserves_native_parent_chain() {
        let bytes=br#"{"uuid":"u","type":"user"}
{"uuid":"a","parentUuid":"u","type":"assistant"}
{"uuid":"b","parentUuid":"a","type":"user"}
"#;
        let cut=transcript_chain_cut(bytes,false,Some("a")).unwrap();
        assert_eq!(cut.len(),2);
        assert!(transcript_chain_cut(bytes,false,Some("")).unwrap().is_empty());
        assert!(transcript_chain_cut(bytes,false,Some("missing")).is_err());
    }
    #[test]
    fn replay_window_does_not_reset_cursor() {
        let mut s=Stream::new();
        for _ in 0..3 { s.receive(json!({"type":"result"}),MAX_FRAME).unwrap(); }
        assert_eq!(s.first(),1);
        assert_eq!(s.next,3);
    }
    #[test]
    fn launch_frame_passes_optional_mcp_config() {
        let id="12345678-1234-1234-1234-123456789abc";
        let argv=|p:&Launch|->Vec<String>{
            let frame=p.frame(id,None).unwrap();
            serde_json::from_slice::<Value>(&frame).unwrap()["argv"].as_array().unwrap()
                .iter().map(|v|v.as_str().unwrap().to_owned()).collect()
        };
        let mut plan:Launch=serde_json::from_value(json!({
            "argv_prefix":["/bin/claude"],"cwd":"/workspace","env":{},"resume":false
        })).unwrap();
        assert!(!argv(&plan).iter().any(|v|v=="--mcp-config"));
        plan.mcp_config=Some(Value::Null);
        assert!(!argv(&plan).iter().any(|v|v=="--mcp-config"));
        let cfg=json!({"mcpServers":{"agclio":{"type":"http","url":"http://127.0.0.1:4321/mcp"}}});
        plan.mcp_config=Some(cfg.clone());
        let args=argv(&plan);
        let expected=serde_json::to_string(&cfg).unwrap();
        assert!(args.windows(2).any(|v|v[0]=="--mcp-config"&&v[1]==expected));
    }
    #[test]
    fn resume_launch_enables_headless_account_switch_guard() {
        let id="12345678-1234-1234-1234-123456789abc";
        let fresh:Launch=serde_json::from_value(json!({
            "argv_prefix":["/bin/claude"],"cwd":"/workspace","env":{},"resume":false
        })).unwrap();
        let fresh_json:Value=serde_json::from_slice(&fresh.frame(id,None).unwrap()).unwrap();
        assert!(!fresh_json["argv"].as_array().unwrap().iter().any(|v|v=="--allow-account-switch"));
        assert!(fresh_json["env"].get("CLAUDE_CODE_DISABLE_ACCOUNT_DIALOG").is_none());

        let resumed:Launch=serde_json::from_value(json!({
            "argv_prefix":["/bin/claude"],"cwd":"/workspace","env":{},"resume":true
        })).unwrap();
        let resumed_json:Value=serde_json::from_slice(&resumed.frame(id,None).unwrap()).unwrap();
        assert!(resumed_json["argv"].as_array().unwrap().iter().any(|v|v=="--allow-account-switch"));
        assert_eq!(resumed_json["env"]["CLAUDE_CODE_DISABLE_ACCOUNT_DIALOG"], "1");
    }
