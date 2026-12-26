//! Paseo agent operations on the owned daemon's native WebSocket.
#[path = "paseo_connection.rs"]
pub(crate) mod connection;
#[path = "paseo_workspace.rs"]
mod workspace;
#[path = "paseo_timeline.rs"]
mod timeline;
#[path="paseo_queue.rs"]
mod queue;

pub(crate) use timeline::project_paseo_event;

use crate::{
    protocols::paseo::{self, PaseoAgentSettings, PaseoRequestSpec},
    services::paseo_connection::PaseoConnectionManager,
    session_runtime::{
        driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
        store::SessionStore,
        types::{
            ApprovalItem, ProviderId, RunPhase, RunState, SessionAttachment, SessionDelta, SessionKey,
            SessionSnapshot, SessionSummary,
        },
    },
};
use connection::{Connection, PaseoOwner, REQUEST_TIMEOUT};
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    sync::Arc,
    time::Duration,
};
use tokio::sync::Mutex;
use workspace::workspace_target;

type Connections = HashMap<(String, String, Option<SessionKey>), Arc<Connection>>;

fn saved_owner(store: &SessionStore, key: &SessionKey) -> Option<PaseoOwner> {
    store.inspect_snapshot(key, |snap| serde_json::from_value(snap.native_ext["paseoOwner"].clone()).ok()).flatten()
}

pub struct PaseoDriver {
    manager: PaseoConnectionManager,
    store: SessionStore,
    connections: Arc<Mutex<Connections>>,
    owner_commit: std::sync::Mutex<()>,
}

impl PaseoDriver {
    pub(crate) fn with_manager(manager: PaseoConnectionManager, store: SessionStore) -> Self {
        let connections: Arc<Mutex<Connections>> = Arc::default();
        let evict_target = connections.clone();
        manager.register_evict_hook(Arc::new(move || {
            if let Ok(mut guard) = evict_target.try_lock() {
                guard.drain().for_each(|(_, conn)| conn.timeline.close());
            } else {
                let target = evict_target.clone();
                tokio::spawn(async move {
                    target.lock().await.drain().for_each(|(_, conn)| conn.timeline.close());
                });
            }
        }));
        Self {
            manager,
            store,
            connections,
            owner_commit: std::sync::Mutex::new(()),
        }
    }

    fn record_owner(&self, key: &SessionKey, owner: &PaseoOwner) -> Result<(), DriverError> {
        let _guard = self.owner_commit.lock().unwrap();
        if let Some(previous) = saved_owner(&self.store, key) {
            if !previous.same_origin(owner) { return Err(DriverError::conflict("Paseo session belongs to another daemon")); }
            if &previous == owner { return Ok(()); }
        }
        self.store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({"paseoOwner": owner}) });
        Ok(())
    }

    async fn connection(
        &self,
        ctx: &DriverContext,
        key: Option<&SessionKey>,
    ) -> Result<Arc<Connection>, DriverError> {
        let owner = key.map(|key| {
            if key.profile != ctx.profile || key.provider != ProviderId::Paseo {
                return Err(DriverError::conflict("Paseo session belongs to another profile"));
            }
            saved_owner(&self.store, key).ok_or_else(|| DriverError::unavailable("Refresh the Paseo agent directory before opening this session"))
        }).transpose()?;
        let runtime_id = owner.as_ref().map(|o| o.runtime_id.as_str());
        if runtime_id.zip(ctx.runtime_selection()).is_some_and(|(owner, requested)| owner != requested) {
            return Err(DriverError::conflict("Paseo session belongs to another runtime"));
        }
        // A new Android conversation may carry its selected execution environment. Only
        // AUTO mode uses that intent; a manual remote daemon owns its own identity.
        let cfg = self.manager.config_view().await;
        let runtime_id = runtime_id.or_else(|| (cfg.mode==crate::services::paseo_connection::PaseoConnectionMode::Auto).then(||ctx.runtime_selection()).flatten());
        let connection_generation=self.manager.operation_generation().await;
        let endpoint=match self.manager.resolve_endpoint(runtime_id).await {
            Ok(endpoint)=>endpoint,
            Err(err)=>{
                let cfg=self.manager.config_view().await;
                if !ctx.has_host_requests() || !cfg.enabled || cfg.mode!=crate::services::paseo_connection::PaseoConnectionMode::Auto || runtime_id.is_none(){return Err(DriverError::unavailable(err.to_string()));}
                let runtime=runtime_id.unwrap();
                ctx.request_host(crate::session_runtime::host_requests::HostRequest{provider:ProviderId::Paseo,profile:ctx.profile.clone(),runtime_id:Some(runtime.to_owned()),conversation_id:key.map(|k|k.conversation_id.clone()),kind:"prepare".into(),intent:json!({})}).await?;
                self.manager.resolve_endpoint(Some(runtime)).await.map_err(|e|DriverError::unavailable(e.to_string()))?
            }
        };
        if runtime_id.is_some_and(|id| id != endpoint.runtime_id) {
            return Err(DriverError::conflict("Paseo runtime changed"));
        }
        let slot = (
            ctx.profile.clone(),
            endpoint.runtime_id.clone(),
            key.cloned(),
        );
        let mut connections = self.connections.lock().await;
        connections.retain(|_, conn| conn.live());
        if let Some(conn) = connections
            .get(&slot)
            .filter(|conn| conn.execution_id == endpoint.execution_id && owner.as_ref().is_none_or(|owner| owner.same_origin(&conn.owner)))
        {
            let _guard=self.manager.generation_guard(connection_generation).await.map_err(DriverError::conflict)?;
            return Ok(conn.clone());
        }
        let conn = Arc::new(Connection::open(endpoint,Some(self.store.clone()),key.cloned()).await?);
        let _guard=self.manager.generation_guard(connection_generation).await.map_err(DriverError::conflict)?;
        if let Some(key) = key {
            timeline::watch(&conn, self.store.clone(), key.clone());
            queue::watch(&conn,self.store.clone(),key.clone());
        }
        if let Some(previous) = connections.insert(slot, conn.clone()) {
            previous.timeline.close();
        }
        Ok(conn)
    }

    async fn subscribe(&self, conn: &Connection, key: &SessionKey) -> Result<(), DriverError> {
        conn.call(
            request(
                "agent.timeline.set_subscription.request",
                "agent.timeline.set_subscription.response",
                json!({"agentIds":[key.conversation_id]}),
            ),
            REQUEST_TIMEOUT,
        )
        .await?;
        Ok(())
    }

    async fn agent_call(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        kind: &str,
        expected: &str,
        mut fields: Value,
    ) -> Result<Value, DriverError> {
        fields["agentId"] = json!(key.conversation_id);
        self.connection(ctx, Some(key))
            .await?
            .call(request(kind, expected, fields), REQUEST_TIMEOUT)
            .await
    }

    async fn uploads(
        &self,
        conn: &Connection,
        attachments: &[SessionAttachment],
    ) -> Result<Vec<Value>, DriverError> {
        let mut files = Vec::new();
        for attachment in attachments {
            files.push(conn.upload(attachment).await?);
        }
        Ok(files)
    }
}

fn request(kind: &str, expected: &str, fields: Value) -> PaseoRequestSpec {
    PaseoRequestSpec::new(
        kind,
        expected,
        fields.as_object().cloned().unwrap_or_default(),
    )
}

fn required<'a>(data: &'a Value, field: &str) -> Result<&'a str, DriverError> {
    data[field]
        .as_str()
        .filter(|value| !value.trim().is_empty())
        .ok_or_else(|| DriverError::bad_request(format!("Paseo requires {field}")))
}

fn settings(data: &Value, provider: &str) -> PaseoAgentSettings {
    PaseoAgentSettings {
        provider: provider.to_owned(),
        model: data["modelId"]
            .as_str()
            .or_else(|| data["model"].as_str())
            .map(str::to_owned),
        mode_id: data["modeId"].as_str().map(str::to_owned),
        thinking_option_id: data["thinkingOptionId"].as_str().map(str::to_owned),
        features: data["options"].as_object().cloned().unwrap_or_default(),
    }
}

impl ProviderDriver for PaseoDriver {
    fn pin_voice_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,params:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
        let mut pinned=ctx.clone();let conn=self.connection(&pinned,Some(key)).await?;
        let proof=serde_json::to_value(&conn.owner).map_err(|e|DriverError::internal(e.to_string()))?;
        let execution=proof["executionId"].as_str().filter(|id|!id.is_empty()).ok_or_else(||DriverError::conflict("Paseo voice owner unavailable"))?;
        if pinned.runtime_id.as_deref().is_some_and(|id|id!=conn.owner.runtime_id)||pinned.instance_id.as_deref().is_some_and(|id|id!=execution&&id!=conn.owner.runtime_id){return Err(DriverError::conflict("Paseo voice execution changed"));}
        pinned.runtime_id=Some(conn.owner.runtime_id.clone());pinned.instance_id=Some(execution.to_owned());pinned.host_requests=None;pinned.team_dispatch=false;pinned.voice_pinned=true;Ok(pinned)
    })}

    fn id(&self) -> ProviderId {
        ProviderId::Paseo
    }

    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        crate::session_runtime::types::ProviderCapabilities {
            provider: ProviderId::Paseo,
            protocol: "paseo-ws".to_owned(),
            permission_model: "paseo_permissions".to_owned(),
            supports_delete: true,
            supports_rename: true,
            supports_archive: true,
            supports_fork: false,
            supports_compact: false,
            supports_revert: false,
            supports_steer: true,
            supports_queue: true,
            supports_slash_commands: false,
            supports_mcp: false,
            native_actions_complete: true,
            settings: crate::session_runtime::types::ProviderSettingsCapabilities::default(),
            native_actions: vec![
                "listHosts".to_owned(),
                "listWorkspaces".to_owned(),
                "renameWorkspace".to_owned(),
                "promoteQueueItem".to_owned(),
                "withdrawQueueItem".to_owned(),
            ],
        }
    }

    fn auth_action<'a>(&'a self,ctx:&'a DriverContext,action:&'a str,_params:Value)->BoxFuture<'a,Result<Value,DriverError>>{Box::pin(async move{
        if !matches!(action,"connect"|"probe"){return Err(DriverError::not_implemented("Paseo authentication is the daemon connection; configure credentials or disconnect through the native Paseo connection service"));}
        let status=self.probe_auth(ctx).await?;serde_json::to_value(status).map_err(|e|DriverError::internal(e.to_string()))
    })}
    fn probe_auth<'a>(&'a self,ctx:&'a DriverContext)->BoxFuture<'a,Result<crate::session_runtime::auth_catalog::ProviderAuthStatus,DriverError>>{Box::pin(async move {
       use crate::session_runtime::auth_catalog::{AuthPhase,ProviderAuthStatus};let cfg=self.manager.config_view().await;let mut out=ProviderAuthStatus::unknown(&ctx.profile,ProviderId::Paseo);out.runtime_id=ctx.runtime_id.clone();out.auth_mode=serde_json::to_value(cfg.auth_mode).ok().and_then(|v|v.as_str().map(str::to_owned)); if !cfg.enabled{out.native_ext=json!({"enabled":false});return Ok(out)} let conn=self.connection(ctx,None).await?;out.phase=AuthPhase::SignedIn;out.native_ext=json!({"daemonAuthenticated":true,"serverId":conn.server_info.server_id,"enabled":true});Ok(out)
    })}
    fn control_catalog<'a>(&'a self,ctx:&'a DriverContext,key:Option<&'a SessionKey>, _cwd: Option<&'a str>)->BoxFuture<'a,Result<crate::session_runtime::types::ProviderControlCatalog,DriverError>> {Box::pin(async move {
use crate::session_runtime::types::{ProviderControlCatalog,ConfigOption}; let conn=self.connection(ctx,key).await?;let snap=key.and_then(|k|self.store.snapshot(k));let ext=snap.as_ref().map(|s|&s.native_ext).unwrap_or(&Value::Null);let providers=crate::services::paseo_connection::fetch_providers(&conn,if key.is_none(){_cwd}else{ext["cwd"].as_str()},false).await.map_err(DriverError::unavailable)?;
let provider=ext["provider"].as_str().or_else(||ext["paseoProvider"].as_str());let model=ext["modelId"].as_str().or_else(||ext["model"].as_str());let option=|id:&str,category:&str,label:&str,value:Value,choices:Vec<Value>|ConfigOption{id:id.into(),category:category.into(),label:label.into(),description:None,control_type:Some("select".into()),value,choices};
let mut provider_choices=Vec::new();let mut model_choices=Vec::new();let mut mode_choices=Vec::new();let mut thoughts=Vec::new();
let choices=|v:&Value|->Vec<Value>{v.as_array().into_iter().flatten().filter_map(|row|{let id=row["id"].as_str()?;Some(json!({"id":id,"value":id,"label":row["label"].as_str().unwrap_or(id),"description":row["description"]}))}).collect()};
for p in &providers {let Some(pid)=p["provider"].as_str().or_else(||p["id"].as_str())else{continue};let ready=p["enabled"]!=false&&(p["status"]=="ready"||p["available"]==true);let pmodes=choices(&p["modes"]);let mut pmodels=Vec::new();if ready{for m in p["models"].as_array().into_iter().flatten(){let Some(id)=m["id"].as_str()else{continue};if m["isSelectable"]==false{continue}let thinking=choices(&m["thinkingOptions"]);if provider==Some(pid)&&model==Some(id){thoughts=thinking.clone()}pmodels.push(json!({"id":id,"value":id,"label":m["label"].as_str().unwrap_or(id),"description":m["description"],"thinkingOptions":thinking,"defaultThinkingOptionId":m["defaultThinkingOptionId"]}));}}
provider_choices.push(json!({"id":pid,"value":pid,"label":pid,"available":ready,"status":p["status"],"models":pmodels,"modes":pmodes,"defaultModeId":p["defaultModeId"]}));if provider==Some(pid){model_choices=pmodels;mode_choices=pmodes;} }
let mut opts=Vec::new(); if key.is_none(){opts.push(option("provider","provider","Provider",Value::Null,provider_choices.clone()));} else {opts.push(option("model","model","Model",json!(model),model_choices)); if !mode_choices.is_empty(){opts.push(option("modeId","mode","Mode",ext["modeId"].clone(),mode_choices));} if !thoughts.is_empty(){opts.push(option("thinkingOptionId","thought_level","Thinking",ext["thinkingOptionId"].clone(),thoughts));}}
Ok(ProviderControlCatalog{provider:ProviderId::Paseo,config_options:opts,native_ext:json!({"providers":provider_choices,"selectedProvider":provider})}) })}

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let conn = self.connection(ctx, None).await?;
            let mut sessions = Vec::new();
            let mut cursor = Value::Null;
            for _ in 0..100 {
                let mut page = json!({"limit":200});
                if !cursor.is_null() {
                    page["cursor"] = cursor.clone();
                }
                let payload = conn.call(request("fetch_agents_request", "fetch_agents_response",
                    json!({"includeBackground":true,"filter":{"includeArchived":true},"page":page})), REQUEST_TIMEOUT).await?;
                let entries = payload["entries"].as_array().ok_or_else(|| {
                    DriverError::internal("Paseo returned no agent directory entries")
                })?;
                for entry in entries {
                    let agent = entry.get("agent").unwrap_or(entry);
                    if agent["internal"] == true {
                        continue;
                    }
                    let Some(id) = agent["id"].as_str() else {
                        continue;
                    };
                    let Ok(key) =
                        SessionKey::validated(&ctx.profile, ProviderId::Paseo, id.to_owned())
                    else {
                        continue;
                    };
                    if self.record_owner(&key, &conn.owner).is_err() { continue; }
                    if self.store.inspect_snapshot(&key,|snap|snap.native_ext["provider"].is_null() && snap.native_ext["paseoProvider"].is_null()).unwrap_or(true) {
                        self.store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:agent.clone()});
                        self.store.apply_delta(&key,SessionDelta::ConfigUpdated{config_options:paseo_selected_values(agent,Vec::new())});
                    }
                    let mut native_ext = agent.clone();
                    native_ext["paseoOwner"] = json!(&conn.owner);
                    sessions.push(SessionSummary {
                        key,
                        title: agent["title"]
                            .as_str()
                            .or_else(|| agent["name"].as_str())
                            .unwrap_or(id)
                            .into(),
                        cwd: agent["cwd"].as_str().map(str::to_owned),
                        updated_at_ms: agent["updatedAt"]
                            .as_str()
                            .and_then(|raw| chrono::DateTime::parse_from_rfc3339(raw).ok())
                            .map_or(0, |at| at.timestamp_millis()),
                        phase: native_phase(agent["status"].as_str()),
                        native_ext,
                        pending_approval_count: 0,
                        canonical_meta: Default::default(),
                    });
                }
                let next = &payload["pageInfo"]["nextCursor"];
                if payload["pageInfo"]["hasMore"] != true {
                    return Ok(sessions);
                }
                if next.is_null() || next == &cursor {
                    break;
                }
                cursor = next.clone();
            }
            Err(DriverError::internal(
                "Paseo agent directory pagination did not complete",
            ))
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let provider = required(&params, "provider")?;
            let requested_cwd = params["cwd"].as_str().filter(|value| !value.trim().is_empty());
            let requested_workspace = params["workspaceId"].as_str().filter(|value| !value.trim().is_empty());
            let prompt = params["initialPrompt"].as_str().unwrap_or("");
            let attachments: Vec<SessionAttachment> = params
                .get("attachments")
                .cloned()
                .map(serde_json::from_value)
                .transpose()
                .map_err(|_| DriverError::bad_request("Invalid Paseo attachments"))?
                .unwrap_or_default();
            if prompt.trim().is_empty() && attachments.is_empty() {
                return Err(DriverError::bad_request(
                    "Paseo requires initialPrompt or attachments",
                ));
            }
            let parent=params["callerAgentId"].as_str().filter(|id|!id.is_empty()).map(|id|SessionKey::validated(&ctx.profile,ProviderId::Paseo,id).map_err(DriverError::bad_request)).transpose()?;
            let conn = self.connection(ctx, parent.as_ref()).await?;
            if let Some(expected) = params["expectedServerId"].as_str() {
                if conn.server_info.server_id.as_deref() != Some(expected) {
                    return Err(DriverError::conflict("Paseo daemon changed; refresh its workspace directory"));
                }
            }
            let native_directory;
            let (cwd, workspace) = if let Some(cwd) = requested_cwd {
                (cwd, requested_workspace)
            } else {
                native_directory = conn.call(paseo::workspace_list(false), REQUEST_TIMEOUT).await?;
                let (cwd, id) = workspace_target(&native_directory, requested_workspace)?;
                (cwd, Some(id))
            };
            let files = self.uploads(&conn, &attachments).await?;
            let labels = params
                .get("labels")
                .cloned()
                .map(serde_json::from_value)
                .transpose()
                .map_err(|_| DriverError::bad_request("Invalid Paseo agent labels"))?
                .unwrap_or_else(BTreeMap::new);
            let mut spec = paseo::agent_create(
                provider,
                cwd,
                params["title"].as_str().unwrap_or(""),
                workspace,
                prompt,
                &settings(&params, provider),
                labels,
                files,
                params["subscribe"].as_bool().unwrap_or(false),
            );
            for field in [
                "clientMessageId",
                "callerAgentId",
                "idempotencyKey",
                "background",
                "detached",
            ] {
                if let Some(value) = params.get(field) {
                    spec.fields.insert(field.into(), value.clone());
                }
            }
            let reply = conn.call(spec, REQUEST_TIMEOUT).await?;
            let agent = reply
                .get("agent")
                .or_else(|| reply.get("snapshot"))
                .unwrap_or(&reply);
            let id = agent["id"]
                .as_str()
                .or_else(|| reply["agentId"].as_str())
                .ok_or_else(|| DriverError::internal("Paseo did not return a created agent ID"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Paseo, id.to_owned())
                .map_err(DriverError::bad_request)?;
            self.record_owner(&key, &conn.owner)?;
            let mut snapshot = SessionSnapshot::empty(key.clone());
            snapshot.config_options=paseo_selected_values(agent,Vec::new());
            snapshot.native_ext = agent.clone();
            snapshot.native_ext["paseoOwner"] = json!(&conn.owner);
            snapshot.run_state.phase = native_phase(agent["status"].as_str());
            let snapshot = self.store.replace_snapshot(snapshot);
            // This native create may already have submitted the initial prompt,
            // so a missing option acknowledgment is unknown, never safe to replay.
            let restored = self.resume_session(ctx, &key, Value::Null).await.unwrap_or(snapshot);
            if let Some(expected) = params["agclioPaseoInitialControls"].as_object() {
                for (id, value) in expected {
                    let actual = if id == "provider" {
                        restored.native_ext.get("provider").or_else(|| agent.get("provider"))
                    } else {
                        restored.config_options.iter().find(|option| option.id == *id).map(|option| &option.value)
                    };
                    if actual != Some(value) {
                        return Err(DriverError::internal(format!("Paseo did not confirm the initial {id}; the prompt may already have been accepted")));
                    }
                }
            }
            Ok(restored)
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let conn = self.connection(ctx, Some(key)).await?;
            self.subscribe(&conn, key).await?;
            timeline::refresh(&conn, &self.store, key).await?;
            Ok(self.store.snapshot_or_empty(key))
        })
    }

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let text = input
                .as_str()
                .or_else(|| input["text"].as_str())
                .unwrap_or("");
            if text.trim().is_empty() && attachments.is_empty() {
                return Err(DriverError::bad_request(
                    "Paseo requires text or attachments",
                ));
            }
            let conn = self.connection(ctx, Some(key)).await?;
            self.subscribe(&conn, key).await?;
            let files = self.uploads(&conn, &attachments).await?;
            let reply = conn
                .call(
                    paseo::send_prompt(
                        &key.conversation_id,
                        text,
                        params["messageId"].as_str(),
                        params["activeTurnBehavior"].as_str(),
                        files,
                    ),
                    timeout_ms
                        .map(|ms| Duration::from_millis(ms.clamp(1, 600_000)))
                        .unwrap_or(REQUEST_TIMEOUT),
                )
                .await?;
            if let Some(disposition) = reply["disposition"].as_str().filter(|s| !s.is_empty()) {
                self.store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "lastSendDisposition": disposition }),
                    },
                );
                if disposition == "turn_started" {
                    self.store.apply_delta(
                        key,
                        SessionDelta::RunStateChanged {
                            run_state: RunState {
                                phase: RunPhase::Running,
                                active_turn_id: reply["turnId"].as_str().map(str::to_owned),
                                status_text: None,
                                error: None,
                            },
                        },
                    );
                }
            }
            Ok(reply)
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(self.agent_call(
            ctx,
            key,
            "cancel_agent_request",
            "cancel_agent_response",
            json!({}),
        ))
    }

    fn respond_approval<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let pending=self.store.snapshot(key).and_then(|snap|snap.pending_approvals.into_iter().find(|item|item.request_id==request_id)).ok_or_else(||DriverError::conflict("Paseo request is no longer pending for this agent"))?;
            let response=paseo_interaction_reply(&pending,result.as_ref(),error.as_ref())?;
            let conn = self.connection(ctx, Some(key)).await?;
            self.subscribe(&conn, key).await?;
            conn.permission(&key.conversation_id, request_id, response).await
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let patch=if let Some(id)=patch["configId"].as_str(){if !matches!(id,"model"|"modeId"|"thinkingOptionId"){return Err(DriverError::bad_request("Unknown Paseo config option"))}let snap=self.store.snapshot(key).ok_or_else(||DriverError::unavailable("Paseo session is not loaded"))?;let provider=snap.native_ext["provider"].as_str().or_else(||snap.native_ext["paseoProvider"].as_str()).ok_or_else(||DriverError::conflict("Paseo provider is not confirmed"))?;if patch["expectedProvider"].as_str().is_some_and(|p|p!=provider){return Err(DriverError::conflict("Paseo provider changed"))} let mut p=serde_json::Map::new();p.insert("expectedProvider".into(),json!(provider));p.insert(id.into(),patch.get("value").ok_or_else(||DriverError::bad_request("Missing Paseo config option value"))?.clone());Value::Object(p)}else{patch};
            let provider = patch["expectedProvider"]
                .as_str()
                .or_else(|| patch["provider"].as_str())
                .filter(|provider| !provider.is_empty())
                .ok_or_else(|| DriverError::bad_request("Paseo requires the native provider ID"))?;
            self.connection(ctx, Some(key))
                .await?
                .call(
                    paseo::agent_config_apply(&key.conversation_id, &settings(&patch, provider)),
                    REQUEST_TIMEOUT,
                )
                .await
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(self.agent_call(ctx, key, "delete_agent_request", "agent_deleted", json!({})))
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(self.agent_call(
            ctx,
            key,
            "update_agent_request",
            "update_agent_response",
            json!({"name":title}),
        ))
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if !archived {
                return self
                    .agent_call(
                        ctx,
                        key,
                        "agent.unarchive.request",
                        "agent.unarchive.response",
                        json!({}),
                    )
                    .await;
            }
            self.agent_call(
                ctx,
                key,
                "archive_agent_request",
                "agent_archived",
                json!({}),
            )
            .await
        })
    }

    fn native_action<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        action: &'a str,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let spec = match action {
                "listHosts" => paseo::host_list(false),
                "listWorkspaces" => paseo::workspace_list(params["includeBackground"] == true),
                "renameWorkspace" => paseo::workspace_rename(
                    required(&params, "workspaceId")?,
                    params["title"].as_str(),
                ),
                "promoteQueueItem" => {
                    paseo::promote_queue_item(&key.conversation_id, required(&params, "messageId")?)
                }
                "withdrawQueueItem" => paseo::withdraw_queue_item(
                    &key.conversation_id,
                    required(&params, "messageId")?,
                ),
                _ => {
                    return Err(DriverError::not_implemented(
                        "Unsupported Paseo native action",
                    ));
                }
            };
            self.connection(ctx, Some(key))
                .await?
                .call(spec, REQUEST_TIMEOUT)
                .await
        })
    }
}

/// Preserve exact native selection observations; omitted fields leave prior values untouched.
fn paseo_selected_values(agent:&Value, mut prior:Vec<crate::session_runtime::types::ConfigOption>)->Vec<crate::session_runtime::types::ConfigOption>{
 use crate::session_runtime::types::ConfigOption;
 for (id,key,category,label) in [("model","modelId","model","Model"),("modeId","modeId","mode","Mode"),("thinkingOptionId","thinkingOptionId","thought_level","Thinking")] {
 let value=agent.get(key).or_else(||if id=="model"{agent.get("model")}else{None});if let Some(value)=value {if let Some(option)=prior.iter_mut().find(|o|o.id==id){option.value=value.clone()}else{prior.push(ConfigOption{id:id.into(),category:category.into(),label:label.into(),description:None,control_type:Some("select".into()),value:value.clone(),choices:vec![]})}}
 } prior
}

fn native_phase(status: Option<&str>) -> RunPhase {
    match status {
        Some("initializing") => RunPhase::Starting,
        Some("running") => RunPhase::Running,
        Some("error" | "failed") => RunPhase::Error,
        _ => RunPhase::Idle,
    }
}

fn project_daemon_message(store: &SessionStore, key: &SessionKey, msg: &Value) {
    let payload = &msg["payload"];
    if msg["type"] == "agent_status" && payload["info"]["id"] == key.conversation_id {
        let info = &payload["info"];
        project_paseo_event(
            store,
            key,
            &json!({"type":"agent_status", "status":if info["running"] == true {
                Value::String("running".into())
            } else {
                info["status"].clone()
            }}),
        );
        let mut status_patch = serde_json::Map::new();
        if let Some(settled) = info["lastSettledTurnId"].as_str().filter(|s| !s.is_empty()) {
            status_patch.insert("lastSettledTurnId".into(), json!(settled));
        }
        if !info["waitingOn"].is_null() {
            status_patch.insert("waitingOn".into(), info["waitingOn"].clone());
        }
        if !info["backgroundWork"].is_null() {
            status_patch.insert("backgroundWork".into(), info["backgroundWork"].clone());
        }
        if !status_patch.is_empty() {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: Value::Object(status_patch),
                },
            );
        }
        project_usage(store, key, &info["lastUsage"]);
        return;
    }
    if msg["type"] == "stored_agent_updated"
        && (payload["agent"]["id"] == key.conversation_id
            || payload["agentId"] == key.conversation_id)
    {
        let patch = payload
            .get("agent")
            .filter(|v| v.is_object())
            .cloned()
            .unwrap_or_else(|| payload.clone());
        let prior=store.inspect_snapshot(key,|snap|snap.config_options.clone()).unwrap_or_default();
        let options=paseo_selected_values(&patch,prior.clone());
        store.apply_delta(key, SessionDelta::NativeExtPatched { patch });
        if serde_json::to_value(&options).ok()!=serde_json::to_value(&prior).ok(){store.apply_delta(key,SessionDelta::ConfigUpdated{config_options:options});}
        return;
    }
    if payload["agentId"] != key.conversation_id {
        return;
    }
    if msg["type"] == "agent_permission_resolved" {
        resolve_pending_approval(store, key, payload);
        return;
    }
    if msg["type"] != "agent_stream" {
        return;
    }
    let event = &payload["event"];
    match event["type"].as_str() {
        Some("permission_requested") => {
            let mut request = event["request"].clone();
            if let Some(fields) = request.as_object_mut() {
                fields.insert("type".into(), json!("permission_request"));
                project_paseo_event(store, key, &request);
            }
        }
        Some("permission_resolved") => resolve_pending_approval(store, key, event),
        Some("turn_started" | "turn_completed" | "turn_failed" | "turn_canceled") => {
            let phase = match event["type"].as_str() {
                Some("turn_started") => RunPhase::Running,
                Some("turn_failed") => RunPhase::Error,
                _ => RunPhase::Idle,
            };
            store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase,
                        active_turn_id: event["turnId"].as_str().map(str::to_owned),
                        status_text: None,
                        error: event["error"].as_str().map(str::to_owned),
                    },
                },
            );
            if let Some(settled) = event["lastSettledTurnId"]
                .as_str()
                .or_else(|| (event["type"] == "turn_completed").then(|| event["turnId"].as_str()).flatten())
                .filter(|s| !s.is_empty())
            {
                store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "lastSettledTurnId": settled,"paseoTerminal":{"turnId":settled,"status":event["type"]} }),
                    },
                );
            }
            if event["type"] == "turn_completed" {
                project_usage(store, key, &event["usage"]);
            }
        }
        _ => {}
    }
}

fn resolve_pending_approval(store: &SessionStore, key: &SessionKey, event: &Value) {
    let Some(id) = event["requestId"].as_str() else { return; };
    if store.snapshot(key).is_some_and(|snapshot| {
        snapshot.pending_approvals.iter().any(|item| item.request_id == id)
    }) {
        store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: id.to_owned() });
    }
}

fn paseo_permission_choices(request:&Value)->Vec<crate::session_runtime::types::ApprovalOption>{
    use crate::session_runtime::types::ApprovalOption;
    if let Some(actions)=request["actions"].as_array(){return actions.iter().filter_map(|a|{
        let id=a["id"].as_str().filter(|s|!s.is_empty())?;let behavior=a["behavior"].as_str()?;
        let kind=match behavior{"allow"=>"allow_once","deny"=>"reject_once",_=>return None};
        Some(ApprovalOption{id:id.into(),label:a["label"].as_str().filter(|s|!s.is_empty()).unwrap_or(id).into(),kind:Some(kind.into())})
    }).collect()}
    vec![ApprovalOption{id:"deny".into(),label:"Deny".into(),kind:Some("reject_once".into())},ApprovalOption{id:"allow".into(),label:"Allow".into(),kind:Some("allow_once".into())}]
}
fn paseo_question_presentation(request:&Value)->Option<Value>{
    let questions=request["input"]["questions"].as_array().filter(|q|!q.is_empty())?;
    let mut ids=HashSet::new();let mut rows=Vec::new();let mut dismiss=None;
    for q in questions {
        let id=q["header"].as_str().filter(|s|!s.trim().is_empty())?;
        if !ids.insert(id){return None}let prompt=q["question"].as_str()?;
        let mut option_ids=HashSet::new();let mut options=Vec::new();
        for o in q["options"].as_array()?{let label=o["label"].as_str()?;if !option_ids.insert(label){return None}options.push(json!({"id":label,"label":label,"description":o["description"]}));}
        let custom=options.is_empty()||q["allowOther"]==true||q["isOther"]==true;
        if dismiss.is_none(){dismiss=q["dismissLabel"].as_str();}
        rows.push(json!({"id":id,"question":prompt,"header":id,"options":options,"multiSelect":q["multiSelect"]==true,"allowCustomAnswer":custom,"allowEmpty":custom&&q["allowEmpty"]==true}));
    }
    Some(json!({"kind":"question","questions":rows,"title":request["title"],"description":request["description"],"dismissLabel":dismiss,"allowCustomNote":false,"isBlocking":true}))
}
fn paseo_interaction_reply(pending:&ApprovalItem,result:Option<&Value>,error:Option<&Value>)->Result<Value,DriverError>{
    let body=result.unwrap_or(&Value::Null);
    if error.is_none()&&matches!(body["behavior"].as_str(),Some("allow"|"deny")){return Ok(body.clone())} // existing native caller contract
    if pending.payload["kind"]=="question" {
        let view=paseo_question_presentation(&pending.payload);
        let rows=view.as_ref().and_then(|v|v["questions"].as_array());
        if error.is_some(){
            if let Some(rows)=rows.filter(|rows|rows.iter().all(|q|q["allowEmpty"]==true&&q["options"].as_array().is_some_and(Vec::is_empty))){
                let mut answers=serde_json::Map::new();for row in rows{if let Some(id)=row["id"].as_str(){answers.insert(id.into(),json!(""));}}
                let mut input=pending.payload["input"].clone();input["answers"]=Value::Object(answers);return Ok(json!({"behavior":"allow","updatedInput":input}));
            }
            return Ok(json!({"behavior":"deny","message":"Dismissed by user"}));
        }
        let rows=rows.ok_or_else(||DriverError::bad_request("Unsupported Paseo native question"))?;
        let answers=body["answers"].as_object().ok_or_else(||DriverError::bad_request("Paseo question requires answers keyed by native header"))?;
        if answers.len()!=rows.len(){return Err(DriverError::bad_request("Paseo question count changed"));}
        let mut native=serde_json::Map::new();for q in rows{
            let id=q["id"].as_str().unwrap_or_default();let values=answers.get(id).and_then(Value::as_array).ok_or_else(||DriverError::bad_request("Paseo question ID changed"))?;
            let opts=q["options"].as_array().unwrap();
            if (values.is_empty()&&q["allowEmpty"]!=true)||(values.len()>1&&q["multiSelect"]!=true)||!values.iter().all(|v|v.as_str().is_some_and(|s|!s.trim().is_empty()&&(q["allowCustomAnswer"]==true||opts.iter().any(|o|o["id"]==s)))){return Err(DriverError::bad_request("Invalid Paseo answer"));}
            if !values.is_empty()||opts.is_empty(){native.insert(id.into(),json!(values.iter().filter_map(Value::as_str).collect::<Vec<_>>().join(", ")));}
        }
        let mut input=pending.payload["input"].clone();input["answers"]=Value::Object(native);return Ok(json!({"behavior":"allow","updatedInput":input}));
    }
    if error.is_some(){return Ok(json!({"behavior":"deny"}));}
    let id=body["choiceId"].as_str().or_else(||body["decision"].as_str()).ok_or_else(||DriverError::bad_request("Paseo permission requires a selected action"))?;
    if let Some(actions)=pending.payload["actions"].as_array(){let row=actions.iter().find(|a|a["id"]==id&&matches!(a["behavior"].as_str(),Some("allow"|"deny"))).ok_or_else(||DriverError::bad_request("Unknown Paseo permission action"))?;return Ok(json!({"behavior":row["behavior"],"selectedActionId":id}));}
    if matches!(id,"allow"|"deny"){Ok(json!({"behavior":id}))}else{Err(DriverError::bad_request("Unknown Paseo permission action"))}
}
#[cfg(test)]
mod unified_paseo_request_tests{
 use super::*;
 #[test]fn question_preserves_native_input_and_header(){let p=paseo_approval(&json!({"id":"r","kind":"question","input":{"token":"retained","questions":[{"header":"a","question":"Choose","options":[{"label":"A"}]}]}})).unwrap();assert_eq!(p.payload["presentation"]["kind"],"question");assert_eq!(paseo_interaction_reply(&p,Some(&json!({"answers":{"a":["A"]}})),None).unwrap()["updatedInput"]["answers"],json!({"a":"A"}));assert!(paseo_interaction_reply(&p,Some(&json!({"answers":{"a":["Wrong"]}})),None).is_err());}
 #[test]fn permission_choice_is_exact_native_action(){let p=paseo_approval(&json!({"id":"r","actions":[{"id":"once","behavior":"allow","label":"Allow once"}]})).unwrap();assert_eq!(paseo_interaction_reply(&p,Some(&json!({"choiceId":"once"})),None).unwrap(),json!({"behavior":"allow","selectedActionId":"once"}));assert!(paseo_interaction_reply(&p,Some(&json!({"choiceId":"unknown"})),None).is_err());}
}

fn paseo_approval(request: &Value) -> Option<ApprovalItem> {
    let request_id = request["id"].as_str().or_else(|| request["requestId"].as_str())?;
    if request_id.is_empty() { return None; }
    let mut payload = request.as_object()?.clone();
    payload.insert("type".into(), json!("permission_request"));
    let question=request["kind"]=="question";
    if question { payload.insert("presentation".into(),paseo_question_presentation(request).unwrap_or_else(||json!({"kind":"unsupported","mode":"question"}))); }
    Some(ApprovalItem {
        request_id: request_id.to_owned(),
        kind: "paseo_permission".into(),
        title: request["title"].as_str().unwrap_or("Paseo Permission").to_owned(),
        preview: request["description"].as_str().or_else(|| request["command"].as_str()).map(str::to_owned),
        options: if question {vec![]} else {paseo_permission_choices(request)},
        payload: Value::Object(payload),
    })
}

fn reconcile_paseo_approvals(
    store: &SessionStore,
    key: &SessionKey,
    agent: &Value,
    touched: &HashSet<String>,
) {
    if agent["id"] != key.conversation_id { return; }
    let Some(requests) = agent["pendingPermissions"].as_array() else { return; };
    let Some(native) = requests.iter().map(paseo_approval).collect::<Option<Vec<_>>>() else { return; };
    let previous = store.snapshot_or_empty(key).pending_approvals;
    for old in &previous {
        if old.kind == "paseo_permission" && !touched.contains(&old.request_id)
            && !native.iter().any(|new| new.request_id == old.request_id)
        {
            store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: old.request_id.clone() });
        }
    }
    for approval in native {
        if !touched.contains(&approval.request_id) && !previous.contains(&approval) {
            store.apply_delta(key, SessionDelta::ApprovalAdded { approval });
        }
    }
}

fn project_usage(store: &SessionStore, key: &SessionKey, usage: &Value) {
    let tokens = |field: &str| usage[field].as_u64();
    if !usage.is_object() {
        return;
    }
    let snapshot = store.snapshot_or_empty(key);
    if ["inputTokens", "outputTokens", "cachedInputTokens"]
        .iter()
        .any(|field| tokens(field).is_some())
    {
        let mut next = snapshot.usage;
        next.input_tokens = tokens("inputTokens").unwrap_or(next.input_tokens);
        next.output_tokens = tokens("outputTokens").unwrap_or(next.output_tokens);
        next.cached_input_tokens = tokens("cachedInputTokens").unwrap_or(next.cached_input_tokens);
        next.total_tokens = next.input_tokens.saturating_add(next.output_tokens);
        store.apply_delta(key, SessionDelta::UsageUpdated { usage: next });
    }
    if let Some(used) = tokens("contextWindowUsedTokens") {
        let mut next = snapshot.context_state;
        next.used_tokens = used;
        if let Some(max) = tokens("contextWindowMaxTokens").filter(|max| *max > 0) {
            next.max_tokens = max;
        }
        next.percent = (next.max_tokens > 0).then(|| used as f32 / next.max_tokens as f32 * 100.0);
        store.apply_delta(
            key,
            SessionDelta::ContextUpdated {
                context_state: next,
            },
        );
    }
}
