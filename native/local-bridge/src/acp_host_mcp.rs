//! Negotiated in-band host MCP endpoints. Registration is scoped to the actual
//! native stdio channel; a pending setup can discover, not execute, tools.
use super::*;
use crate::services::video_studio::VideoStudioState;
use crate::protocols::acp::encode_response_ok;
use std::sync::atomic::AtomicBool;

#[derive(Clone)]
enum Endpoint {
    Video(VideoStudioState),
}
impl Endpoint {
    async fn message(&self, method: &str, params: Value) -> Result<Value,Value> {
        match self { Self::Video(state) => crate::services::video_studio::acp_mcp_message(state, method, params).await }
    }
}

struct Binding {
    endpoint: Endpoint,
    session: Option<String>,
}
#[derive(Default)]
pub(super) struct Servers(
    std::sync::Mutex<HashMap<String, Binding>>,
    std::sync::Mutex<HashMap<RpcId,Arc<AtomicBool>>>,
);
impl Servers {
    pub(super) fn cancel(&self,id:&RpcId) -> bool {
        if let Some(cancelled)=self.1.lock().unwrap_or_else(|e|e.into_inner()).get(id) {
            cancelled.store(true,Ordering::Release);
            true
        } else { false }
    }
}
impl Servers {
    pub(super) fn remove_session(&self, session:&str) {
        self.0.lock().unwrap_or_else(|e|e.into_inner()).retain(|_,b|b.session.as_deref()!=Some(session));
    }
}

pub(crate) struct Prepared {
    channel: Arc<LiveChannel>,
    id: String,
    committed: bool,
}
impl Drop for Prepared {
    fn drop(&mut self) {
        if !self.committed {
            self.channel.host_mcp.0.lock().unwrap_or_else(|e|e.into_inner()).remove(&self.id);
        }
    }
}
impl Host {
    pub(crate) fn attach_video_state(&self, state:VideoStudioState) {
        *self.video_state.write().unwrap_or_else(|e|e.into_inner())=Some(state);
    }

    pub(crate) fn prepare_video_mcp(&self, profile:&str, session:Option<&str>, execution:Option<&str>, server:&mut Value) -> Option<Prepared> {
        // The driver calls this only for its newly generated built-in entry.
        if self.channel_mcp_transports(profile,session,execution)? & 8 == 0 { return None; }
        let channel=self.resolve_channel(profile,session,execution).ok()?;
        let state=self.video_state.read().unwrap_or_else(|e|e.into_inner()).clone()?;
        let id=format!("agclio-{}-{}",channel.execution_id,self.next_rpc_id.fetch_add(1,Ordering::Relaxed));
        channel.host_mcp.0.lock().unwrap_or_else(|e|e.into_inner()).insert(id.clone(),Binding{endpoint:Endpoint::Video(state),session:None});
        *server=json!({"type":"acp","name":crate::services::video_transport::NAME,"serverId":id});
        Some(Prepared{channel,id,committed:false})
    }

    pub(crate) fn finish_host_mcp_setup(&self, key:&SessionKey, execution:&str, prepared:Option<Prepared>) {
        if !self.owns_live_session(&key.profile,&key.conversation_id,execution) { return; }
        let Ok(channel)=self.resolve_channel(&key.profile,Some(&key.conversation_id),Some(execution)) else{return};
        let mut bindings=channel.host_mcp.0.lock().unwrap_or_else(|e|e.into_inner());
        bindings.retain(|_,b|b.session.as_deref()!=Some(&key.conversation_id));
        if let Some(mut prepared)=prepared {
            if Arc::ptr_eq(&channel,&prepared.channel) {
                if let Some(binding)=bindings.get_mut(&prepared.id) {
                    binding.session=Some(key.conversation_id.clone());
                    prepared.committed=true;
                }
            }
            // Drop outside lock: a failed setup must remove its pending entry.
            drop(bindings);
            drop(prepared);
        }
    }

    pub(super) fn project_host_mcp(&self, execution:&str,profile:&str,id:RpcId,raw:&serde_json::Map<String,Value>) -> bool {
        let Ok(channel)=self.resolve_channel(profile,None,Some(execution)) else{return false};
        if channel.native.is_none() { return false; }
        let p=raw.get("params").unwrap_or(&Value::Null);
        let method=p["method"].as_str().unwrap_or("");
        let server_id=p["serverId"].as_str().unwrap_or("").to_owned();
        let binding=channel.host_mcp.0.lock().unwrap_or_else(|e|e.into_inner())
            .get(&server_id).map(|b|(b.endpoint.clone(),b.session.clone()));
        let Some((endpoint,session))=binding else {
            let _=channel.try_send_stdin(encode_response_err(&id,-32602,"Unknown ACP host MCP server").to_string());
            return true;
        };
        let allowed = p["requestId"].as_str().is_some_and(|id|!id.is_empty()) && match method {
            "server/discover"|"tools/list" => session.as_ref().is_none_or(|sid|
                p["sessionId"].is_null()||p["sessionId"].as_str()==Some(sid.as_str())),
            "tools/call" => session.as_ref().is_some_and(|sid| {
                (p["sessionId"].is_null() || p["sessionId"].as_str()==Some(sid.as_str())) && self.active_host_mcp_session(profile,sid,execution)
            }),
            _=>true,
        };
        if !allowed {
            let _=channel.try_send_stdin(encode_response_err(&id,-32602,"ACP host MCP owner or active turn unavailable").to_string());
            return true;
        }
        let cancelled=Arc::new(AtomicBool::new(false));
        {
            let mut pending=channel.host_mcp.1.lock().unwrap_or_else(|e|e.into_inner());
            if pending.contains_key(&id) { return true; } // no duplicate mutation
            pending.insert(id.clone(),cancelled.clone());
        }
        let host=self.clone();
        let method=method.to_owned();
        let params=p["params"].clone();
        let profile=profile.to_owned();
        tokio::spawn(async move {
            let still_bound = || host.resolve_channel(&profile,None,Some(&channel.execution_id)).ok()
                .is_some_and(|live| Arc::ptr_eq(&live,&channel))
                && channel.host_mcp.0.lock().unwrap_or_else(|e|e.into_inner()).contains_key(&server_id);
            // Do not admit a deferred task after its setup has been released or
            // its native turn was cancelled before dispatch.
            let result=if cancelled.load(Ordering::Acquire) || !still_bound() ||
                (method=="tools/call" && !session.as_ref().is_some_and(|sid|
                    host.active_host_mcp_session(&profile,sid,&channel.execution_id))) {
                None
            } else {
                Some(match endpoint.message(&method,params).await {
                    Ok(result)=>json!({"result":result}),
                    Err(error)=>json!({"error":error}),
                })
            };
            // An old operation may have completed; never replay it or send its
            // result to a different native session/channel after retirement.
            if still_bound() {
                let line=match result {
                    _ if cancelled.load(Ordering::Acquire) => encode_response_err(&id,-32800,"ACP request cancelled; dispatched effects may have completed").to_string(),
                    Some(result)=>encode_response_ok(&id,result).to_string(),
                    None=>encode_response_err(&id,-32602,"ACP host MCP owner or active turn changed").to_string(),
                };
                let line=if line.len()>MESSAGE_LIMIT {
                    encode_response_err(&id,-32603,"ACP MCP response exceeds the stdio message limit").to_string()
                } else { line };
                let frame = StdinFrame { line, written:None, phone:None,timing:None };
                let _=timeout(WS_SEND_TIMEOUT,channel.stdin_tx.send(frame)).await;
            }
            channel.host_mcp.1.lock().unwrap_or_else(|e|e.into_inner()).remove(&id);
        });
        true
    }

    fn active_host_mcp_session(&self,profile:&str,session:&str,execution:&str)->bool {
        if self.confirmed_session_execution(profile,session).as_deref()!=Some(execution){return false}
        let Ok(key)=SessionKey::validated(profile,ProviderId::Acp,session) else{return false};
        self.session_store.read().unwrap_or_else(|e|e.into_inner()).as_ref().is_some_and(|store|
            store.inspect_snapshot(&key,|s|s.native_ext["executionId"].as_str()==Some(execution)
                && s.run_state.active_turn_id.is_some()
                && matches!(s.run_state.phase,crate::session_runtime::types::RunPhase::Running | crate::session_runtime::types::RunPhase::WaitingApproval)).unwrap_or(false))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{store::SessionStore,types::{RunPhase,SessionSnapshot}};
    #[tokio::test]
    async fn inband_binding_negotiates_and_retires_with_real_session_setup() {
        let dir=tempfile::tempdir().unwrap();
        let (_, shutdown)=watch::channel(false);
        let host=Host::new("/unused".into(),shutdown);
        let store=SessionStore::new();
        host.attach_session_store(store.clone());
        host.attach_video_state(crate::services::video_studio::mcp_test_state(dir.path()));
        let mut wire=host.attach_ready_native_fixture("exec","work","runtime","provider","/repo");
        let mut decl=json!({"type":"http","name":"agclio-video"});
        assert!(host.prepare_video_mcp("work",None,Some("exec"),&mut decl).is_none());
        host.seed_fixture_mcp_caps("exec","work",json!({"protocolVersion":1,"agentCapabilities":{"mcpCapabilities":{"http":true,"acp":true}}}));
        let prepare=|decl:&mut Value|host.prepare_video_mcp("work",None,Some("exec"),decl).unwrap();
        let prepared=prepare(&mut decl);
        let id=decl["serverId"].as_str().unwrap().to_owned();
        let request=|id:&str,method:&str,session:Option<&str>|json!({"jsonrpc":"2.0","id":3,"method":"mcp/message","params":{
            "serverId":id,"requestId":"fixture","method":method,"sessionId":session,
            "params":{"name":"video_session","arguments":{"action":"list"}}
        }}).to_string();
        let receive=|id:&str,method:&str,session:Option<&str>|{
            assert!(host.inject_stdout_for_test("exec","work",&request(id,method,session)));
        };
        receive(&id,"server/discover",None);
        let discovery:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(discovery["result"]["result"]["supportedVersions"],json!(["2026-07-28"]));
        receive(&id,"tools/call",Some("first"));
        let rejected:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(rejected["error"]["code"],-32602);

        let key=SessionKey::validated("work",ProviderId::Acp,"first").unwrap();
        let mut snap=SessionSnapshot::empty(key.clone());
        snap.native_ext=json!({"executionId":"exec"});
        snap.run_state.phase=RunPhase::Running;
        snap.run_state.active_turn_id=Some("acp-prompt-test".into());
        store.replace_snapshot(snap.clone());
        assert!(host.register_session_route("work","first","exec"));
        host.confirm_session_setup("work","first","exec");
        host.finish_host_mcp_setup(&key,"exec",Some(prepared));
        receive(&id,"tools/call",Some("foreign"));
        let rejected:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(rejected["error"]["code"],-32602);
        receive(&id,"tools/call",Some("first"));
        let response:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(response["result"]["result"]["content"][0]["type"],"text");
        assert_eq!(response["result"]["result"]["isError"],false);

        // Native cancellation before dispatch must not execute the tool.
        receive(&id,"tools/call",Some("first"));
        assert!(host.inject_stdout_for_test("exec","work",&json!({"jsonrpc":"2.0","method":"$/cancel_request","params":{"requestId":3}}).to_string()));
        let cancelled:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(cancelled["error"]["code"],-32800);
        assert!(!host.inject_stdout_for_test("exec","other",&request(&id,"tools/call",Some("first"))));

        // A failed load retains the previous setup; the pending server disappears.
        let mut next=Value::Null;
        let failed=prepare(&mut next);
        let failed_id=next["serverId"].as_str().unwrap().to_owned();
        drop(failed);
        receive(&failed_id,"tools/list",None);
        let rejected:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(rejected["error"]["code"],-32602);
        receive(&id,"tools/list",Some("first"));
        let old:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert!(old["result"]["result"]["tools"].is_array());

        // An acknowledged resume replaces the old server; fork gets a different
        // server and leaves the resumed parent bound.
        let resumed=prepare(&mut next);
        let resumed_id=next["serverId"].as_str().unwrap().to_owned();
        host.finish_host_mcp_setup(&key,"exec",Some(resumed));
        receive(&id,"tools/list",None);
        let rejected:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(rejected["error"]["code"],-32602);
        let fork=prepare(&mut next);
        let fork_id=next["serverId"].as_str().unwrap().to_owned();
        let fork_key=SessionKey::validated("work",ProviderId::Acp,"fork").unwrap();
        assert!(host.register_session_route("work","fork","exec"));
        host.confirm_session_setup("work","fork","exec");
        host.finish_host_mcp_setup(&fork_key,"exec",Some(fork));
        receive(&fork_id,"tools/list",Some("first"));
        let rejected:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(rejected["error"]["code"],-32602);

        snap.run_state.phase=RunPhase::Cancelling;
        store.replace_snapshot(snap);
        receive(&resumed_id,"tools/call",Some("first"));
        let cancelled:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(cancelled["error"]["code"],-32602);
        host.release_session_route("work","first");
        receive(&resumed_id,"tools/list",None);
        let retired:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(retired["error"]["code"],-32602);
        receive(&fork_id,"tools/list",Some("fork"));
        let live:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert!(live["result"]["result"]["tools"].is_array());
    }
}
