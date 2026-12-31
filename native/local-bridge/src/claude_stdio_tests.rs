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
        plan.permission_mode=Some("bypassPermissions".into());
        assert!(argv(&plan,None).windows(2).any(|v|v[0]=="--permission-mode"&&v[1]=="bypassPermissions"));
        plan.permission_mode=Some("manual".into());
        assert!(argv(&plan,None).windows(2).any(|v|v[0]=="--permission-mode"&&v[1]=="default"));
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
    fn team_terminal_receipt_requires_native_prompt_correlation() {
        let mut s=Stream::new();
        for id in ["one","two"]{s.admit(&json!({"type":"user","uuid":id,"message":{"role":"user"}})).unwrap();}
        s.receive(json!({"type":"command_lifecycle","state":"started","command_uuid":"one"}),100).unwrap();
        s.receive(json!({"type":"result","is_error":false,"result":"answer"}),100).unwrap();
        assert_eq!(s.replay.back().unwrap().2["_agclioTeamReceipt"]["turnId"],"one");
        assert_eq!(s.replay.back().unwrap().2["_agclioTeamReceipt"]["status"],"COMPLETED");
        s.receive(json!({"type":"result","is_error":false,"_agclioTeamReceipt":{"turnId":"two","status":"COMPLETED"}}),100).unwrap();
        assert!(s.replay.back().unwrap().2.get("_agclioTeamReceipt").is_none());
        s.receive(json!({"type":"command_lifecycle","state":"cancelled","command_uuid":"two"}),100).unwrap();
        assert_eq!(s.replay.back().unwrap().2["_agclioTeamReceipt"]["status"],"CANCELLED");
    }
    #[test]
    fn explicit_result_correlation_preserves_new_prompt_after_retired_or_foreign_result() {
        let mut s=Stream::new();
        for id in ["one","two"] {
            s.admit(&json!({"type":"user","uuid":id,"message":{"role":"user"}})).unwrap();
        }
        s.receive(json!({"type":"command_lifecycle","state":"started","command_uuid":"one"}),100).unwrap();
        s.receive(json!({"type":"command_lifecycle","state":"cancelled","command_uuid":"one"}),100).unwrap();
        s.receive(json!({"type":"command_lifecycle","state":"started","command_uuid":"two"}),100).unwrap();
        for frame in [
            json!({"type":"result","is_error":false,"user_message_uuid":"one"}),
            json!({"type":"result","is_error":false,"user_message_uuids":["foreign"]}),
        ] {
            s.receive(frame,100).unwrap();
            assert!(s.replay.back().unwrap().2.get("_agclioTeamReceipt").is_none());
            assert_eq!(s.result_prompt.as_deref(),Some("two"));
        }
        s.receive(json!({"type":"result","is_error":false,"user_message_uuids":["one","two"]}),100).unwrap();
        assert_eq!(s.replay.back().unwrap().2["_agclioTeamReceipt"]["turnId"],"two");
        s.receive(json!({"type":"result","is_error":false,"user_message_uuid":"two"}),100).unwrap();
        assert!(s.replay.back().unwrap().2.get("_agclioTeamReceipt").is_none());
    }
    #[test]
    fn legacy_queue_only_advances_for_matching_explicit_results() {
        let mut s=Stream::new();
        for id in ["one","two"] {
            s.admit(&json!({"type":"user","uuid":id,"message":{"role":"user"}})).unwrap();
        }
        s.receive(json!({"type":"result","is_error":false,"user_message_uuid":"foreign"}),100).unwrap();
        assert_eq!(s.pending_turns(),2);
        assert!(s.replay.back().unwrap().2.get("_agclioTeamReceipt").is_none());
        s.receive(json!({"type":"result","is_error":false,"user_message_uuid":"one"}),100).unwrap();
        assert_eq!(s.replay.back().unwrap().2["_agclioTeamReceipt"]["turnId"],"one");
        assert_eq!(s.pending_turns(),1);
        s.receive(json!({"type":"result","is_error":false}),100).unwrap();
        assert_eq!(s.replay.back().unwrap().2["_agclioTeamReceipt"]["turnId"],"two");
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

    #[tokio::test]
    async fn claude_projector_keeps_initial_and_live_events_in_order_under_pressure() {
        use crate::session_runtime::native_projection::NativeProjectionEvent;
        let (_stop, shutdown)=watch::channel(false);
        let host=Host::new_for_test(shutdown);
        let (_written, inject)=host.insert_test_session("queue-fixture").await.unwrap();
        inject.send(json!({"type":"system","subtype":"fixture","i":0})).await.unwrap();
        tokio::time::timeout(Duration::from_secs(2), async {
            while host.snapshot_events("queue-fixture").await.unwrap().is_empty() {tokio::task::yield_now().await;}
        }).await.unwrap();
        let (_,_,initial,gap,mut events)=host.watch_events("queue-fixture").await.unwrap();
        assert!(!gap);
        assert_eq!(initial.len(),1);
        assert_eq!(initial[0]["i"],0);
        assert!(host.watch_events("queue-fixture").await.is_err());
        let sender=tokio::spawn(async move {
            for i in 1..=512 {inject.send(json!({"type":"system","subtype":"fixture","i":i})).await.unwrap();}
        });
        tokio::time::timeout(Duration::from_secs(5),async {
            for i in 1..=512 {
                let NativeProjectionEvent::Frame(frame)=events.recv().await.unwrap() else {panic!("unexpected native terminal");};
                assert_eq!(frame["i"],i);
            }
        }).await.unwrap();
        sender.await.unwrap();
    }
