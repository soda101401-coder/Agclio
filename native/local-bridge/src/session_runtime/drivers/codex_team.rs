use super::*;
use crate::services::mcp_team::NativeTeamRootLease;

pub(super) struct TeamLaunch {
    pub(super) params: Value,
    lease: Option<NativeTeamRootLease>,
}

pub(super) use crate::permissions::codex::restricts_device_tools as turn_denies_team;

impl CodexDriver {
    pub(super) async fn team_launch_rpc(
        &self, ctx: &DriverContext, method: &str, params: Value,
    ) -> Result<(Value, Option<(Codex, TeamLaunch)>), DriverError> {
        #[cfg(test)]
        if let CodexSource::Mock(handler, _) = &self.source {
            return Ok((handler(method, params), None));
        }
        let codex = self.resolve_codex(ctx)?;
        let mut launch = self.prepare_team_root(&codex, ctx, params);
        let phone = launch.params.as_object_mut().and_then(|p| p.remove("agclioPhone"));
        let worker = launch.params.as_object_mut().and_then(|p| p.remove("agclioPhoneWorker"));
        let mut phone_discovery = (false, false);
        if method == "thread/start" && worker == Some(Value::Bool(true)) {
            if turn_denies_team(&launch.params) || !codex.register_worker_phone_tools(&mut launch.params).await {
                return Err(DriverError::unavailable("Native phone tools are not available to the selected operator session"));
            }
        } else if method == "thread/start" && phone == Some(Value::Bool(true)) && !turn_denies_team(&launch.params) {
            phone_discovery = codex.register_phone_tools(&mut launch.params);
        }
        let browser_tools = if method == "thread/start" && worker != Some(Value::Bool(true))
            && !turn_denies_team(&launch.params) {
            codex.register_browser_tools(&mut launch.params)
        } else { Default::default() };
        let extension_tool = method=="thread/start" && worker!=Some(Value::Bool(true)) && !turn_denies_team(&launch.params) &&
            codex.register_extension_tool(&mut launch.params);
        let reply = codex.dispatch(method.to_owned(), std::mem::take(&mut launch.params), Duration::from_secs(60)).await;
        if let Ok(result) = extract_rpc_result(&reply) {
            if let Some(thread) = result["thread"]["id"].as_str().or_else(|| result["threadId"].as_str()) {
                codex.remember_phone_discovery(thread, phone_discovery);
                codex.remember_browser_tools(thread, browser_tools);
                codex.remember_extension_tool(thread,extension_tool);
            }
        }
        Ok((reply, Some((codex, launch))))
    }

    pub(super) async fn attach_team_projection(
        &self, codex: &Codex, snapshot: &mut SessionSnapshot, receipt: &Value, launch: TeamLaunch,
    ) -> Option<String> {
        let (marker, newly_admitted) = self.admit_team_root(codex, &snapshot.key, receipt, launch).await;
        if marker.is_null() { return None; }
        let new_actor = newly_admitted.then(|| marker["actor"].as_str().map(str::to_owned)).flatten();
        let (denied, settings) = self.store.inspect_snapshot(&snapshot.key, |old| {
            if old.native_ext["codexTeamRoot"]["actor"] != marker["actor"] {
                return (Value::Bool(true), Value::Null);
            }
            (old.native_ext["codexTeamTurnDenied"].clone(), old.native_ext["thread/settings/updated"].clone())
        }).unwrap_or((Value::Bool(true), Value::Null));
        if !snapshot.native_ext.is_object() { snapshot.native_ext = json!({}); }
        snapshot.native_ext["codexTeamRoot"] = marker;
        snapshot.native_ext["codexTeamTurnDenied"] = denied;
        if !settings.is_null() { snapshot.native_ext["thread/settings/updated"] = settings; }
        new_actor
    }

    pub(super) async fn release_unpublished_team_root(&self, codex: &Codex, key: &SessionKey, actor: Option<String>) {
        let Some(actor) = actor else { return; };
        let published = self.store.inspect_snapshot(key, |snap| {
            snap.native_ext["codexTeamRoot"]["actor"].as_str() == Some(actor.as_str())
                && snap.native_ext["codexTeamRoot"]["generation"].as_u64() == Some(codex.generation())
        }).unwrap_or(false);
        if !published { let _ = codex.release_team_root(key, &actor).await; }
    }

    pub(super) fn note_team_turn_policy(&self, ctx: &DriverContext, key: &SessionKey, params: &Value) {
        let Some(generation)=ctx.codex_generation else{return};
        let denied=turn_denies_team(params);
        let changed=|snapshot:&SessionSnapshot|
            snapshot.native_ext["codexTeamRoot"]["generation"].as_u64()==Some(generation)
                && snapshot.native_ext["codexTeamTurnDenied"].as_bool()!=Some(denied);
        // Equal native policy is not another event. Keep the cheap read for
        // non-Team/unchanged sessions, and recheck under the mutation lock in
        // case the native owner or policy changed before publication.
        if !self.store.inspect_snapshot(key, |snapshot| changed(snapshot)).unwrap_or(false) {return;}
        self.store.apply_delta_if(key, SessionDelta::NativeExtPatched {
            patch: json!({ "codexTeamTurnDenied": denied }),
        }, |snapshot| snapshot.is_some_and(changed));
    }

    pub(super) fn prepare_team_root(&self, codex: &Codex, ctx: &DriverContext, mut params: Value) -> TeamLaunch {
        let actor = params.as_object_mut().and_then(|v| v.remove("agclioTeamActor"));
        let mut pending = TeamLaunch { params, lease: None };
        let (Some((team, addr)), Some(actor), Some(live)) =
            (&self.native_team, actor.as_ref().and_then(Value::as_str), codex.native_team_liveness())
        else { return pending; };
        if turn_denies_team(&pending.params) { return pending; }
        let store = self.store.clone();
        let actor_id = actor.to_owned();
        let generation = codex.generation();
        let lease = team.claim_native_root(actor, &ctx.profile, ProviderId::Codex, generation,
            Arc::new(move |key, write| {
                if !live() { return false; }
                if !write { return true; }
                store.inspect_snapshot(key, |s| {
                    let root = &s.native_ext["codexTeamRoot"];
                    let settings = &s.native_ext["thread/settings/updated"]["threadSettings"];
                    let sandbox = settings["sandboxPolicy"]["type"].as_str().or_else(|| root["sandbox"].as_str());
                    root["actor"].as_str() == Some(actor_id.as_str())
                        && root["generation"].as_u64() == Some(generation)
                        && matches!(sandbox, Some("workspaceWrite" | "dangerFullAccess"))
                        && settings["collaborationMode"]["mode"].as_str() != Some("plan")
                        && s.native_ext["codexTeamTurnDenied"] == false
                }).unwrap_or(false)
            }));
        let Some(lease) = lease else { return pending; };
        if let Some(configured) = lease.codex_thread_config(&pending.params, *addr) {
            pending.lease = Some(lease);
            pending.params = configured;
        }
        pending
    }

    pub(super) async fn admit_team_root(
        &self, codex: &Codex, key: &SessionKey, receipt: &Value, launch: TeamLaunch,
    ) -> (Value, bool) {
        let sandbox = receipt["sandbox"]["type"].as_str();
        if let Some(actor) = codex.team_actor(key).await {
            return (json!({ "actor": actor, "generation": codex.generation(), "sandbox": sandbox }), false);
        }
        let Some(lease) = launch.lease else { return (Value::Null, false); };
        let id = &key.conversation_id;
        if !lease.received_native_handshake() {
            let _ = codex.dispatch("mcpServerStatus/list".to_owned(), json!({
                "threadId": id, "serverName": "agclio_team", "detail": "toolsAndAuthOnly",
            }), Duration::from_secs(5)).await;
        }
        if !lease.received_native_handshake() || !lease.bind(key, codex.generation()) {
            return (Value::Null, false);
        }
        let queue = codex.dispatch("thread/queue/list".to_owned(), json!({ "threadId": id }), Duration::from_secs(5)).await;
        if extract_rpc_result(&queue).is_err() { return (Value::Null, false); }
        let actor = lease.actor().to_owned();
        if !codex.attach_team_root(key, lease).await { return (Value::Null, false); }
        (json!({ "actor": actor, "generation": codex.generation(), "sandbox": sandbox }), true)
    }

    pub(super) async fn team_action(
        &self, ctx: &DriverContext, key: &SessionKey, action: &str, params: &Value,
    ) -> Result<Value, DriverError> {
        let codex = self.resolve_codex(ctx)?;
        let actor = params["actor"].as_str().filter(|a| !a.is_empty())
            .ok_or_else(|| DriverError::bad_request("Missing native Team actor"))?;
        if ctx.codex_generation != Some(codex.generation()) ||
            codex.team_actor(key).await.as_deref() != Some(actor)
        {
            return Err(DriverError::conflict("The native Codex Team owner has changed"));
        }
        if action == "team_release" {
            let released = codex.release_team_root(key, actor).await;
            return Ok(json!({ "released": released }));
        }
        let text = params["text"].as_str().filter(|s| !s.trim().is_empty())
            .ok_or_else(|| DriverError::bad_request("Missing Team result text"))?;
        let id = params["receiptId"].as_str().filter(|id| !id.is_empty())
            .ok_or_else(|| DriverError::bad_request("Missing Team result receipt"))?;
        let added = codex.dispatch("thread/queue/add".to_owned(), json!({
            "threadId": key.conversation_id, "clientUserMessageId": id,
            "input": [{ "type":"text", "text":text, "textElements":[] }],
        }), Duration::from_secs(30)).await;
        extract_rpc_result(&added)?;
        let wake = if codex.team_queue_can_wake(key, actor).await {
            let result = codex.dispatch("thread/queue/start".to_owned(), json!({ "threadId": key.conversation_id }),
                Duration::from_secs(30)).await;
            Some(extract_rpc_result(&result).is_ok())
        } else { None };
        // Acceptance and wake are distinct. Never send again via another API.
        Ok(json!({ "accepted": true, "wakeConfirmed": wake }))
    }
}

#[cfg(test)]
#[test]
fn repeated_team_policy_is_not_a_new_persisted_session_revision() {
    let home=tempfile::tempdir().unwrap();
    let store=SessionStore::with_home_dir(home.path().to_owned());
    let key=SessionKey::validated("default",ProviderId::Codex,"team-policy").unwrap();
    let mut snapshot=SessionSnapshot::empty(key.clone());
    snapshot.native_ext=json!({"codexTeamRoot":{"generation":42,"actor":"real"}});
    snapshot.messages=serde_json::from_value(json!([{
        "id":"m","role":"user","text":"long thread ".repeat(64*1024),"updatedAtMs":1
    }])).unwrap();
    let initial=store.replace_snapshot(snapshot);
    let conn=crate::services::app_db::open_write(&home.path().join("agent-data/profiles/default")).unwrap();
    conn.execute_batch("CREATE TABLE test_policy_writes(n INTEGER); INSERT INTO test_policy_writes VALUES(0); CREATE TRIGGER policy_write AFTER UPDATE ON runtime_snapshot WHEN NEW.conversation='team-policy' BEGIN UPDATE test_policy_writes SET n=n+1; END;").unwrap();
    let writes=||conn.query_row("SELECT n FROM test_policy_writes",[],|r|r.get::<_,i64>(0)).unwrap();
    let driver=CodexDriver::new(CodexSource::Mock(Arc::new(|_,_|json!({})),None),store.clone());
    let owner=DriverContext{profile:"default".into(),codex_generation:Some(42),..Default::default()};
    let old_owner=DriverContext{codex_generation:Some(41),..owner.clone()};
    let before=writes();
    driver.note_team_turn_policy(&old_owner,&key,&json!({}));
    assert_eq!(writes(),before);
    assert_eq!(store.snapshot(&key).unwrap().revision,initial.revision);

    // Null is not 'false': first confirmed policy must publish.
    driver.note_team_turn_policy(&owner,&key,&json!({}));
    let first=store.snapshot(&key).unwrap();
    let first_writes=writes();
    assert_eq!(first_writes,before+1);
    assert_eq!(first.revision,initial.revision+1);
    assert_eq!(first.native_ext["codexTeamTurnDenied"],false);
    for _ in 0..8 {driver.note_team_turn_policy(&owner,&key,&json!({}));}
    assert_eq!(writes(),first_writes,"unchanged policy should not update the durable SQL row");
    assert_eq!(store.snapshot(&key).unwrap().revision,first.revision);

    driver.note_team_turn_policy(&owner,&key,&json!({"collaborationMode":{"mode":"plan"}}));
    let denied=store.snapshot(&key).unwrap();
    let denied_writes=writes();
    assert_eq!(denied_writes,first_writes+1);
    assert_eq!(denied.revision,first.revision+1);
    assert_eq!(denied.native_ext["codexTeamTurnDenied"],true);
    assert_eq!(denied.messages,first.messages);
    // A stale owner cannot silently turn a restricted tool back on.
    driver.note_team_turn_policy(&old_owner,&key,&json!({}));
    driver.note_team_turn_policy(&owner,&key,&json!({"collaborationMode":{"mode":"plan"}}));
    assert_eq!(writes(),denied_writes);
    assert_eq!(store.snapshot(&key).unwrap().revision,denied.revision);
    let restored=SessionStore::with_home_dir(home.path().to_owned()).snapshot(&key).unwrap();
    assert_eq!(restored.native_ext["codexTeamTurnDenied"],true);
    println!("13 policy attempts: 2 genuine durable updates; equal/stale policy publishes none");
}
