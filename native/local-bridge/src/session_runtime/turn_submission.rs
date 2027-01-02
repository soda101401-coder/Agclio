//! Typed session creation and admission beneath transport and product entry points.
use super::{
    CommandQuery, SessionRuntime, begin_command, control_catalog_scope, draft_controls, drivers, err_response,
    github_ci, memory_jobs, prepare_interactive_composer, resources, transport_context,
    turn_receipts, voice_turns,
    driver::{DriverContext, DriverError},
    types::{DeliveryMode, ProviderId, SessionAttachment, SessionCommand, SessionKey, SessionSnapshot},
};
use axum::{
    Json,
    extract::{Query, State},
    http::HeaderMap,
    response::{IntoResponse, Response},
};
use serde_json::{Value, json};

pub(super) struct CreatedSession {
    pub(super) snapshot: SessionSnapshot,
    resources_pending: bool,
}

impl IntoResponse for CreatedSession {
    fn into_response(self) -> Response {
        Json(json!({
            "success": true,
            "snapshot": self.snapshot,
            "resourcesPending": self.resources_pending,
        })).into_response()
    }
}

pub(super) struct SendIntent {
    pub(super) provider: ProviderId,
    pub(super) conversation_id: String,
    pub(super) input: Value,
    pub(super) attachments: Vec<SessionAttachment>,
    pub(super) params: Value,
    pub(super) timeout_ms: Option<u64>,
    pub(super) client_txn_id: Option<String>,
    pub(super) delivery_mode: Option<DeliveryMode>,
}

#[derive(Debug)]
pub(crate) enum SubmittedTurn {
    Fresh { ack: Value, resources_pending: bool, receipt_durable: bool },
    Recovered(Value),
}

impl SubmittedTurn {
    pub(crate) fn is_durably_accepted(&self) -> bool {
        match self {
            Self::Fresh { receipt_durable, .. } => *receipt_durable,
            Self::Recovered(_) => true,
        }
    }

    pub(crate) fn native_turn_id(&self) -> Option<&str> {
        let ack = match self {
            Self::Fresh { ack, .. } | Self::Recovered(ack) => ack,
        };
        ack["turnId"].as_str()
            .or_else(|| ack["result"]["turnId"].as_str())
            .or_else(|| ack["result"]["turn"]["id"].as_str())
            .or_else(|| ack["turn"]["id"].as_str())
            .filter(|id| !id.is_empty())
    }
}

fn is_canonical_uuid(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() == 36
        && b[8] == b'-'
        && b[13] == b'-'
        && b[18] == b'-'
        && b[23] == b'-'
        && b.iter().enumerate().all(|(i, &c)| {
            matches!(i, 8 | 13 | 18 | 23) || c.is_ascii_hexdigit()
        })
}

/// Deterministic transaction-to-native editor echo identity shared across all
/// native providers. Returns `(wire_field, native_id)` only when `txn` carries
/// a valid structure for the target provider's native ID contract.
pub(crate) fn native_editor_echo_id(provider: ProviderId, txn: &str) -> Option<(&'static str, String)> {
    match provider {
        ProviderId::Agy => Some(("clientMessageId", txn.to_owned())),
        ProviderId::Codex => Some(("clientUserMessageId", txn.to_owned())),
        ProviderId::Dsh => Some(("requestId", txn.to_owned())),
        ProviderId::Claude => {
            let (_, suffix) = txn.split_once('-')?;
            is_canonical_uuid(suffix).then(|| ("uuid", suffix.to_owned()))
        }
        ProviderId::Opencode => {
            let (prefix, suffix) = txn.split_once('-')?;
            let time: u64 = prefix.parse().ok()?;
            let tail: String = suffix.chars().filter(|&c| c != '-').take(14).collect();
            if tail.len() != 14 || !tail.bytes().all(|b| b.is_ascii_alphanumeric()) {
                return None;
            }
            let hex = format!("{:012x}", time.wrapping_mul(0x1000) & 0xffffffffffff);
            Some(("id", format!("msg_{hex}{tail}")))
        }
        _ => None,
    }
}

// Exact native admission and persistence are independent facts. Managed clients
// delegate their provider-native editor echo field to Rust for all five native
// providers. Old/direct callers may still supply their own explicit native ID;
// never replace it. Do this only after the original intent fingerprint so old
// send receipts stay valid.
fn native_editor_echo_defaults(provider: ProviderId, params: &mut serde_json::Map<String, Value>, txn: &str) {
    let Some((field, id)) = native_editor_echo_id(provider, txn) else {
        return;
    };
    params.entry(field.to_owned()).or_insert_with(|| json!(id));
}

// Codex drivers validate these receipts before returning Ok. Expose that
// evidence, rather than making the direct UI infer it from the journal.
fn has_native_admission_receipt(ack: &Value) -> bool {
    let identified = |value: &Value| value.as_str().is_some_and(|id| !id.trim().is_empty());
    if ack["accepted"] == false || ack["written"] == false { return false; }
    (ack["success"] == true &&
        (identified(&ack["result"]["turnId"]) || identified(&ack["result"]["turn"]["id"]))) ||
        (ack["accepted"] == true && ack["queued"] == true && identified(&ack["queuedSubmissionId"]))
}

impl IntoResponse for SubmittedTurn {
    fn into_response(self) -> Response {
        Json(match self {
            Self::Fresh { ack, resources_pending, receipt_durable } => json!({
                "success": true, "result": ack, "resourcesPending": resources_pending,
                "nativeAdmissionConfirmed": has_native_admission_receipt(&ack),
                "receiptDurable": receipt_durable,
            }),
            Self::Recovered(ack) => json!({
                "success": true, "result": ack, "deduplicated": true,
                "receiptRecovered": true, "resourcesPending": true,
            }),
        }).into_response()
    }
}

// Scope is selected by the entry point: CI has already proven an exact owner;
// ordinary sends may use the owner recorded in the existing session.
pub(super) struct SendEvidence<'a> {
    pub(super) input: &'a Value,
    pub(super) attachments: &'a [SessionAttachment],
    pub(super) params: &'a Value,
    pub(super) delivery: Option<&'a DeliveryMode>,
}

pub(super) fn lookup_intent(
    runtime: &SessionRuntime, key: &SessionKey, ctx: &DriverContext,
    logical_runtime: Option<&str>, id: &str, evidence: SendEvidence<'_>,
) -> Result<(String, turn_receipts::Lookup), DriverError> {
    let fingerprint = turn_receipts::fingerprint(key, logical_runtime, ctx,
        evidence.input, evidence.attachments, evidence.params, evidence.delivery)
        .map_err(|_| DriverError::bad_request("Cannot fingerprint send intent"))?;
    let receipt = runtime.turn_receipts.lookup(key, id, &fingerprint)
        .map_err(|_| turn_receipts::unconfirmed())?;
    Ok((fingerprint, receipt))
}

pub(super) async fn request_create(
    runtime: &SessionRuntime, headers: &HeaderMap, query: CommandQuery,
    provider: ProviderId, params: Value,
) -> Result<CreatedSession, DriverError> {
    let (_active, ctx) = begin_command(runtime, headers, query, false, None)?;
    create(runtime, headers, ctx, provider, params).await
}

pub(super) async fn request_submit(
    runtime: &SessionRuntime, headers: &HeaderMap, query: CommandQuery, intent: SendIntent,
) -> Result<SubmittedTurn, DriverError> {
    let (_active, ctx) = begin_command(runtime, headers, query, false,
        Some((intent.provider, &intent.conversation_id)))?;
    submit(runtime, headers, ctx, intent).await
}

pub(super) async fn create(
    runtime: &SessionRuntime, headers: &HeaderMap, ctx: DriverContext,
    provider: ProviderId, mut params: Value,
) -> Result<CreatedSession, DriverError> {
    let _workspace_admission = runtime.workspace_read_guard().await;
    let android_projects = crate::bootstrap::android().map(|android| android.projects_dir());
    crate::services::workspace_policy::default_create_cwd(android_projects.as_deref(), ctx.runtime_id.as_deref(), &mut params);
    if provider==ProviderId::Acp {
        if params["agclioAcpDraft"]["preview"]!=true {
            let stored=params["agclioAcpDraft"]["id"].as_str().and_then(|id|SessionKey::validated(&ctx.profile,provider,id).ok())
                .and_then(|key|drivers::acp::acp_catalog_snapshot(&runtime.store,&key,ctx.runtime_id.as_deref(),params["providerId"].as_str(),params["cwd"].as_str()));
            if let Some(scope)=stored.as_ref().and_then(|snapshot|drivers::acp::acp_defaults_scope(&runtime.store,snapshot)){
                runtime.provider_defaults.merge_into_draft_controls_scoped(&ctx.profile,provider,ctx.runtime_id.as_deref(),&mut params,Some(&scope));
            }
        }
    } else {
        let scope=control_catalog_scope(runtime,&ctx,provider,params["cwd"].as_str());
        let known=runtime.at_rest_controls.get_scoped(&ctx.profile,provider,ctx.runtime_id.as_deref(),scope.as_deref());
        runtime.provider_defaults.merge_into_draft_controls_observed(&ctx.profile, provider, ctx.runtime_id.as_deref(), &mut params,None,known.as_ref().map(|entry|&entry.catalog));
    }
    if let Err(error) = draft_controls::create(provider, &mut params) { return Err(error); }
    // Remove the product-only extraction configuration before native RPC.
    let _=memory_jobs::take_config(&mut params);
    let voice_txn=match voice_turns::take_tracked(&mut params,runtime.host_requests.as_ref().is_some_and(|h|h.authorized(headers))){Ok(v)=>v,Err(e)=>return Err(e)};
    if voice_txn.as_deref().is_some_and(|id|runtime.voice.turns.is_scheduled(&ctx.profile,id))&&!runtime.host_requests.as_ref().is_some_and(|h|h.authorized(headers)){return Err(DriverError::bad_request("Scheduled transaction requires host control"));}
    if voice_txn.is_some(){return Err(DriverError::bad_request("Voice turns require an existing native session"));}
    if let Some(id)=voice_txn.as_deref(){params["clientMessageId"]=json!(id);}
    let driver = match runtime.driver(provider) {
        Ok(d) => d,
        Err(e) => return Err(e),
    };
    let home=runtime.store.sync().map(|s|s.home_dir());
    let key=SessionKey{profile:ctx.profile.clone(),provider,conversation_id:"pending-create".into()};
    let resource=match resources::stage_native(home,&key,None,&[],&mut params,true).await{Ok(v)=>v,Err(e)=>return Err(DriverError::bad_request(e.to_string()))};
    if let Err(e)=runtime.voice.turns.admit_create(&ctx,voice_txn.as_deref()){resources::abort_native(home,resource,true).await;return Err(e);}
    if !runtime.voice.turns.allow_dispatch(&ctx.profile,voice_txn.as_deref()){resources::abort_native(home,resource,true).await;return Err(DriverError::conflict("Voice transaction ended before create"));}
    match driver.create_session(&ctx, params).await {
        Ok(snapshot) => {
            let snapshot=super::title_generation::arm_creation(runtime,&*driver,snapshot);
            let committed=resources::finish_native(home,resource,&snapshot.key,Some(&snapshot)).await;
            Ok(CreatedSession { snapshot, resources_pending: !committed })
        }
        Err(e) => {runtime.voice.turns.fail(&ctx.profile,voice_txn.as_deref(),e.message.clone());resources::abort_native(home,resource,matches!(e.outcome,Some("notDispatched"|"notSupported"))).await;Err(e)},
    }
}

// Attachment ownership/staging is the only reason to retain a full resource
// snapshot. Plain-text sends still use the same admission/receipt path and
// validate malformed resource keys through stage_native_input.
fn has_resource_input(attachments: &[SessionAttachment], params: &Value) -> bool {
    !attachments.is_empty() || params.get("hostResourceKeys")
        .is_some_and(|keys| !keys.as_array().is_some_and(|items| items.is_empty()))
}

fn snapshot_when<T>(needed: bool, read: impl FnOnce() -> Option<T>) -> Option<T> {
    if needed { read() } else { None }
}

pub(super) async fn submit(
    runtime: &SessionRuntime, headers: &HeaderMap, ctx: DriverContext, intent: SendIntent,
) -> Result<SubmittedTurn, DriverError> {
    submit_linked(runtime,headers,ctx,intent,None).await
}

/// The only linked operation caller is the host-authorized independent worker.
/// Its UI association is recorded inside the original native admission lock.
pub(super) async fn submit_linked(
    runtime: &SessionRuntime, headers: &HeaderMap, ctx: DriverContext, intent: SendIntent,
    link:Option<super::voice_worker_link::OperationLink>,
) -> Result<SubmittedTurn, DriverError> {
    let SendIntent {
        provider, conversation_id, input, attachments, params, timeout_ms, client_txn_id, delivery_mode,
    } = intent;
    let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
        Ok(k) => k,
        Err(e) => return Err(DriverError::bad_request(e)),
    };
    let driver = match runtime.driver(provider) {
        Ok(d) => d,
        Err(e) => return Err(e),
    };
    // Background extraction preferences cannot change native send idempotency.
    let mut params = params;
    let extraction=memory_jobs::take_config(&mut params);
    let txn_id = match client_txn_id {
        Some(id) if !id.trim().is_empty() && id.len()<=128 && id.trim()==id && !id.chars().any(char::is_control) => Some(id),
        Some(_) => return Err(DriverError::bad_request("Invalid client transaction ID")),
        None=>None,
    };
    // Fingerprint before memory expansion, host-resource staging and
    // native bind mutation: only the caller's transport/intent matters.
    if let Some(id)=txn_id.as_deref() {
        if params.get("clientTxnId").is_some_and(|v|v.as_str()!=Some(id)) {
            return Err(DriverError::bad_request("Conflicting client transaction ID"));
        }
    }
    let _session_guard = runtime.lock_session(&key).await;
    // CI repair uses the ordinary Send path, but its user-reviewed
    // target workspace must still be this exact non-archived session.
    // Remove the product-only fence before native params/fingerprint.
    if let Some(expected)=params.as_object_mut().and_then(|p|p.remove("agclioCiTargetCwd")){
        if !expected.as_str().is_some_and(|cwd|github_ci::target_matches(runtime,&key,ctx.runtime_id.as_deref(),cwd)){
            let mut error=DriverError::conflict("CI repair target workspace or owner changed");
            error.outcome=None;
            return Err(error);
        }
    }
    let fingerprint=if let Some(id)=txn_id.as_deref(){
        let owner=runtime.store.inspect_snapshot(&key,|s|s.canonical_meta.runtime_id.clone()).flatten();
        let (f, receipt) = lookup_intent(
            runtime, &key, &ctx, ctx.runtime_id.as_deref().or(owner.as_deref()), id,
            SendEvidence { input: &input, attachments: &attachments, params: &params, delivery: delivery_mode.as_ref() },
        )?;
        match receipt {
            turn_receipts::Lookup::Missing => {},
            turn_receipts::Lookup::Accepted(ack) => {
                if let Some(link)=link.as_ref(){link.accepted(&runtime.store,&key,&ack);}
                return Ok(SubmittedTurn::Recovered(ack));
            },
            turn_receipts::Lookup::Unconfirmed => return Err(turn_receipts::unconfirmed()),
            turn_receipts::Lookup::Mismatch => return Err(turn_receipts::mismatched()),
        }
        Some(f)
    }else{None};
    let title_description=if link.is_none() && delivery_mode != Some(DeliveryMode::Steer) && driver.supports_automatic_title() {
        super::title_generation::description_for_new_session(&runtime.store,&key,&input)
    } else { None };
    // Fingerprint above covers the original frozen intent, not its provider-specific projection.
    if provider != ProviderId::Acp && params["agclioComposer"]["firstTurn"] == true {
        let (cwd, snapshot_model) = runtime
            .store
            .inspect_snapshot(&key, |s| {
                let model = s
                    .config_options
                    .iter()
                    .find(|o| o.id == "model" || o.category == "model")
                    .and_then(|o| o.value.as_str())
                    .filter(|m| !m.is_empty())
                    .map(str::to_owned);
                (s.canonical_meta.cwd.clone(), model)
            })
            .unwrap_or((None, None));
        let scope = control_catalog_scope(runtime, &ctx, provider, cwd.as_deref());
        let known = runtime.at_rest_controls.get_scoped(&ctx.profile, provider, ctx.runtime_id.as_deref(), scope.as_deref());
        runtime.provider_defaults.merge_into_draft_controls_observed(&ctx.profile, provider, ctx.runtime_id.as_deref(), &mut params, None, known.as_ref().map(|entry| &entry.catalog));
        if provider == ProviderId::Codex
            && params["agclioDraftControls"].get("collaborationMode").is_some()
            && params["model"].as_str().is_none_or(|s| s.is_empty())
            && params["agclioDraftControls"]["model"].as_str().is_none_or(|s| s.is_empty())
        {
            if let Some(model) = snapshot_model {
                params["model"] = json!(model);
            }
        }
    }
    if let Err(error) = draft_controls::turn(provider, &mut params) { return Err(error); }
    // Application voice receipt binds to the exact existing native send.
    let voice_txn=match voice_turns::take_tracked(&mut params,runtime.host_requests.as_ref().is_some_and(|h|h.authorized(headers))){Ok(v)=>v,Err(e)=>return Err(e)};
    if voice_txn.as_deref().is_some_and(|id|runtime.voice.turns.is_scheduled(&ctx.profile,id))&&!runtime.host_requests.as_ref().is_some_and(|h|h.authorized(headers)){return Err(DriverError::bad_request("Scheduled transaction requires host control"));}
    if voice_txn.as_deref().is_some_and(|id|txn_id.as_deref()!=Some(id)){return Err(DriverError::bad_request("Voice transaction must match send idempotency ID"));}
    let (input, recall) = if params.get("agclioComposer").is_some() {
        let Some(text) = input.as_str() else { return Err(DriverError::bad_request("Composer input must be text")); };
        let allow_recall = voice_txn.is_none() && delivery_mode != Some(DeliveryMode::Steer);
        match prepare_interactive_composer(runtime, &key, &mut params, text, true, allow_recall).await {
            Ok((Some(prepared), receipt)) => (json!(prepared), receipt),
            Ok((None, _)) => (input, None),
            Err(e) => return Err(e),
        }
    } else { (input, None) };
    // Optional Rust-owned lexical memory recall when requested or enabled on params.
    if txn_id.is_some() || delivery_mode.is_some() {
        if params.is_null() {
            params = json!({});
        }
        if let Some(obj) = params.as_object_mut() {
            if let Some(ref id) = txn_id {
                obj.entry("clientTxnId".to_owned()).or_insert_with(|| json!(id));
                native_editor_echo_defaults(provider,obj,id);
            }
            if let Some(mode) = delivery_mode {
                obj.entry("deliveryMode".to_owned()).or_insert_with(|| json!(mode));
            }
        }
    }
    if params
        .get("injectMemory")
        .and_then(|v| v.as_bool())
        .unwrap_or(false)
    {
        if let (Some(sync), Some(text)) = (
            runtime.store.sync(),
            input
                .as_str()
                .or_else(|| input.get("text").and_then(|v| v.as_str())),
        ) {
            let project = params
                .get("cwd")
                .or_else(|| params.get("project"))
                .and_then(|v| v.as_str());
            if let Some(recalled) = sync.recall_memory(project, text) {
                if let Some(obj) = params.as_object_mut() {
                    obj.insert("recalledMemory".to_owned(), json!(recalled));
                }
            }
        }
    }
    let ctx=if voice_txn.is_some(){match driver.pin_voice_owner(&ctx,&key,&params).await{Ok(v)=>v,Err(e)=>return Err(e)}}else{ctx};
    let home=runtime.store.sync().map(|s|s.home_dir());
    let resource_snapshot=snapshot_when(has_resource_input(&attachments,&params), || runtime.store.snapshot(&key));
    let workspace=runtime.host_requests.as_ref().filter(|h|h.has_android_binding()).and(runtime.workspace_root.as_deref());
    let (media_input,resource)=match resources::stage_native_input(home,workspace,&key,resource_snapshot.as_ref(),&attachments,&mut params,&input).await{
        Ok(staged)=>staged,Err(e)=>return Err(DriverError::bad_request(e.to_string())),
    };
    // If staging found no resource, neither admission nor success needs to
    // retain the original transcript across the native call.
    let resource_snapshot=if resource.is_some(){resource_snapshot}else{None};
    if let Err(e)=runtime.voice.turns.admit_send(&runtime.store,&key,voice_txn.as_deref(),&ctx){resources::abort_native(home,resource,true).await;return Err(e);}
    if !runtime.voice.turns.allow_dispatch(&ctx.profile,voice_txn.as_deref()){resources::abort_native(home,resource,true).await;return Err(DriverError::conflict("Voice transaction ended before send"));}
    // The durable admission must precede the first possible native write.
    // Dropping this HTTP future cannot erase uncertainty or permit a replay.
    if let (Some(id),Some(f))=(txn_id.as_deref(),fingerprint.as_deref()) {
        if let Err(_)=runtime.turn_receipts.reserve(&key,id,f) {
            let error=turn_receipts::unconfirmed();
            runtime.voice.turns.fail(&ctx.profile,voice_txn.as_deref(),error.message.clone());
            resources::abort_native(home,resource,true).await;
            return Err(error);
        }
    }
    if let Some(link)=link.as_ref(){link.admit(&runtime.store,&key);}
    let memory_job=if voice_txn.is_none(){if let (Some(config),Some(txn))=(extraction,txn_id.as_deref()){
        runtime.memory_jobs.reserve(runtime,&key,txn,config,&input).await
    }else{None}}else{None};
    match driver
        .submit_turn(&ctx, &key, media_input.unwrap_or(input), attachments, params, timeout_ms)
        .await
    {
        Ok(result) => {
            // Save native admission before any cancellable post-send work.
            // A receipt records delivery, not a fabricated finished turn.
            let durable=match (txn_id.as_deref(),fingerprint.as_deref()){
                (Some(id),Some(f))=>runtime.turn_receipts.accept(&key,id,f,&result).is_ok(),
                _=>true,
            };
            if let Some(link)=link.as_ref(){link.accepted(&runtime.store,&key,&result);}
            if result["accepted"]==false || result["written"]==false {runtime.memory_jobs.rejected(memory_job,true);}
            else if durable {
                runtime.memory_jobs.accept(memory_job,&result);
                if let Some(receipt) = recall { runtime.memory_recall.accept(&runtime.store,receipt); }
                if let Some(description)=title_description {
                    super::title_generation::after_accepted(runtime,&ctx,&key,driver.clone(),description);
                }
            } else { runtime.memory_jobs.rejected(memory_job,false); }
            let after=snapshot_when(resource.is_some(), || runtime.store.snapshot(&key));
            let committed=resources::finish_native(home,resource,&key,after.as_ref().or(resource_snapshot.as_ref())).await;
            if runtime.voice.turns.accept(&runtime.store,voice_txn.as_deref(),&key,&result){if let Some(id)=voice_txn.as_deref(){runtime.voice.turns.cancel_exact(runtime,&key,id).await;}}
            Ok(SubmittedTurn::Fresh { ack: result, resources_pending: !committed, receipt_durable: durable })
        }
        Err(e)=>{
            let not_dispatched=matches!(e.outcome,Some("notDispatched"|"notSupported"));
            if let Some(link)=link.as_ref(){link.rejected(&runtime.store,&key,not_dispatched,&e.message);}
            runtime.memory_jobs.rejected(memory_job,not_dispatched);
            if not_dispatched {
                if let (Some(id),Some(f))=(txn_id.as_deref(),fingerprint.as_deref()) {
                    // Only a native-confirmed rejection permits identical retry.
                    // If removal is not confirmed, preserve unknown instead.
                    if runtime.turn_receipts.release_rejected(&key,id,f).is_err(){
                        runtime.voice.turns.fail(&ctx.profile,voice_txn.as_deref(),"Native send receipt is unconfirmed");
                        resources::abort_native(home,resource,true).await;
                        return Err(turn_receipts::unconfirmed());
                    }
                }
            }
            runtime.voice.turns.fail(&ctx.profile,voice_txn.as_deref(),e.message.clone());
            resources::abort_native(home,resource,not_dispatched).await;
            Err(e)
        },
    }
}

// Read-only recovery of the exact native admission fingerprint. A missing or
// reserved row never invokes a driver and does not authorize automatic replay.
pub(super) async fn read_send_receipt(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<CommandQuery>,
    Json(command): Json<SessionCommand>,
) -> Response {
    let ctx = match transport_context(&headers, query.profile, query.runtime_id) {
        Ok(c) => c, Err(e) => return err_response(e),
    };
    let SessionCommand::Send {provider, conversation_id, input, attachments, mut params,
        client_txn_id: Some(id), delivery_mode, ..} = command else {
        return err_response(DriverError::bad_request("A send intent ID is required"));
    };
    if id.is_empty() || id.len()>128 || id.trim()!=id || id.chars().any(char::is_control) ||
        params.get("clientTxnId").is_some_and(|v|v.as_str()!=Some(id.as_str())) {
        return err_response(DriverError::bad_request("Invalid send intent ID"));
    }
    let key = match SessionKey::validated(&ctx.profile,provider,conversation_id) {
        Ok(k)=>k,Err(e)=>return err_response(DriverError::bad_request(e)),
    };
    let _guard = runtime.lock_session(&key).await;
    let owner = runtime.store.inspect_snapshot(&key,|s|s.canonical_meta.runtime_id.clone()).flatten();
    if let (Some(expected),Some(actual))=(ctx.runtime_id.as_deref(),owner.as_deref()){
        if expected!=actual{return err_response(DriverError::conflict("Session belongs to another runtime"));}
    }
    // Same product-only metadata removal as dispatch_command/send.
    let _ = memory_jobs::take_config(&mut params);
    let (_, receipt) = match lookup_intent(&runtime, &key, &ctx,
        ctx.runtime_id.as_deref().or(owner.as_deref()), &id,
        SendEvidence { input: &input, attachments: &attachments, params: &params, delivery: delivery_mode.as_ref() },
    ) {
        Ok(found) => found,
        Err(e) => return err_response(e),
    };
    match receipt {
        turn_receipts::Lookup::Accepted(ack) => Json(json!({"success":true,"receiptStatus":"accepted","result":ack})).into_response(),
        turn_receipts::Lookup::Missing => Json(json!({"success":true,"receiptStatus":"missing"})).into_response(),
        turn_receipts::Lookup::Unconfirmed => Json(json!({"success":true,"receiptStatus":"unconfirmed"})).into_response(),
        turn_receipts::Lookup::Mismatch => err_response(turn_receipts::mismatched()),
    }
}

impl SessionRuntime {
    /// Team already pins and locks the native session before calling this.
    pub(crate) async fn stage_team_attachment_input(&self,key:&SessionKey,input:&Value,attachments:&[SessionAttachment],params:&mut Value)
        ->Result<(Option<Value>,Option<resources::NativeTxn>,Option<SessionSnapshot>),DriverError>{
        let home=self.store.sync().map(|s|s.home_dir());
        let snapshot=snapshot_when(has_resource_input(attachments,params), || self.store.snapshot(key));
        let workspace=self.host_requests.as_ref().filter(|h|h.has_android_binding()).and(self.workspace_root.as_deref());
        let (native_input,txn)=resources::stage_native_input(home,workspace,key,snapshot.as_ref(),attachments,params,input).await
            .map_err(|err|DriverError::bad_request(err.to_string()))?;
        let snapshot=if txn.is_some(){snapshot}else{None};
        Ok((native_input,txn,snapshot))
    }
    pub(crate) async fn settle_team_attachment_input(&self,key:&SessionKey,txn:Option<resources::NativeTxn>,snapshot:Option<SessionSnapshot>,result:&Result<Value,DriverError>){
        let home=self.store.sync().map(|s|s.home_dir());
        match result{
            Ok(_)=>{let after=snapshot_when(txn.is_some(), || self.store.snapshot(key));let _=resources::finish_native(home,txn,key,after.as_ref().or(snapshot.as_ref())).await;}
            Err(e)=>resources::abort_native(home,txn,matches!(e.outcome,Some("notDispatched"|"notSupported"))).await,
        }
    }
}

#[cfg(test)]
#[test]
fn native_admission_is_independent_of_receipt_storage() {
    for ack in [
        json!({"success":true,"result":{"turn":{"id":"started"}}}),
        json!({"success":true,"result":{"turnId":"steered"}}),
        json!({"accepted":true,"queued":true,"queuedSubmissionId":"queued"}),
    ] {
        assert!(has_native_admission_receipt(&ack));
        let sent = SubmittedTurn::Fresh { ack, resources_pending: false, receipt_durable: false };
        assert!(!sent.is_durably_accepted()); // outbox must retain its no-replay state
    }
    for ack in [json!({}), json!({"success":true,"result":{}}),
        json!({"accepted":true,"queued":true}), json!({"success":false,"result":{"turnId":"wrong"}})] {
        assert!(!has_native_admission_receipt(&ack));
    }
}

#[cfg(test)]
#[test]
fn attachment_snapshot_capture_runs_only_for_actual_resource_admission() {
    use super::store::SessionStore;
    use std::cell::Cell;
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Codex,"large-thread").unwrap();
    let mut snapshot=SessionSnapshot::empty(key.clone());
    snapshot.messages=serde_json::from_value(json!([
        {"id":"m","role":"user","text":"large ".repeat(180_000),"updatedAtMs":1}
    ])).unwrap();
    store.replace_snapshot(snapshot);
    let captures=Cell::new(0);
    let read=||{captures.set(captures.get()+1);store.snapshot(&key)};

    // Real full snapshot getter isn't even invoked by a plain text send.
    for params in [json!({}),json!({"hostResourceKeys":[]})] {
        assert!(snapshot_when(has_resource_input(&[],&params),||read()).is_none());
        assert!(snapshot_when(false,||read()).is_none()); // no staged native transaction
    }
    assert_eq!(captures.get(),0);

    // Input that may need true attachment ownership stays byte-for-byte intact.
    let attachment=SessionAttachment {path:"/real/path".into(),..Default::default()};
    let before=snapshot_when(has_resource_input(&[attachment],&json!({})),||read()).unwrap();
    let after=snapshot_when(true,||read()).unwrap();
    assert_eq!(before.messages,after.messages);
    assert_eq!(captures.get(),2);
    // Malformed present keys still flow through the real validator, not a silent
    // bypass via the empty-resource optimization.
    assert!(has_resource_input(&[],&json!({"hostResourceKeys":"invalid"})));
    assert!(has_resource_input(&[],&json!({"hostResourceKeys":["app-blob:real"]})));
    println!("plain text: 0 full attachment snapshots; actual resource: {} exact snapshots",captures.get());
}

#[cfg(test)]
#[tokio::test]
async fn team_resource_admission_keeps_exact_direct_owner_and_rollback() {
    let home=tempfile::tempdir().unwrap();
    let runtime=SessionRuntime::builder_with_home(home.path().to_owned()).build();
    let key=SessionKey::validated("default",ProviderId::Dsh,"direct-resource").unwrap();
    let mut snapshot=SessionSnapshot::empty(key.clone());
    snapshot.native_ext=json!({"dshOwner":{"kind":"direct","baseUrl":"http://127.0.0.1:45678",
        "authority":"127.0.0.1:45678","generation":"fixture"}});
    let snapshot=runtime.store.replace_snapshot(snapshot);
    let home_dir=home.path().to_owned();
    let input=json!("synthetic message");

    let mut params=json!({"hostResourceKeys":[]});
    let (native_input,txn,before)=runtime.stage_team_attachment_input(&key,&input,&[],&mut params).await.unwrap();
    assert!(native_input.is_none()&&txn.is_none()&&before.is_none());
    assert!(params.get("hostResourceKeys").is_none());
    runtime.settle_team_attachment_input(&key,txn,before,&Ok(json!({"accepted":true}))).await;
    assert!(!resources::index_exists(home.path()).unwrap(),"plain sends must not create attachment transaction storage");

    let path=home.path().join("fixture.txt");
    std::fs::write(&path,b"synthetic attachment").unwrap();
    let attachment=SessionAttachment{id:"fixture-asset".into(),path:path.to_string_lossy().into_owned(),..Default::default()};
    let (native_input,txn,before)=runtime.stage_team_attachment_input(&key,&input,&[attachment],&mut json!({})).await.unwrap();
    assert!(native_input.is_none()&&txn.is_some());
    assert_eq!(before.as_ref().unwrap().native_ext["dshOwner"],snapshot.native_ext["dshOwner"]);
    runtime.settle_team_attachment_input(&key,txn,before,&Ok(json!({"accepted":true}))).await;
    let receipt=resources::list_native(Some(&home_dir),&key,Some(&snapshot)).await.unwrap();
    assert!(receipt["references"].as_array().unwrap().contains(&json!("native-id:fixture-asset")));

    let attachment=SessionAttachment{id:"fixture-rejected".into(),..Default::default()};
    let (_,txn,before)=runtime.stage_team_attachment_input(&key,&input,&[attachment],&mut json!({})).await.unwrap();
    let mut rejected=DriverError::bad_request("fixture");
    rejected.outcome=Some("notDispatched");
    runtime.settle_team_attachment_input(&key,txn,before,&Err(rejected)).await;
    assert_eq!(resources::list_native(Some(&home_dir),&key,Some(&snapshot)).await.unwrap(),receipt);
    assert!(runtime.stage_team_attachment_input(&key,&input,&[],&mut json!({"hostResourceKeys":"invalid"})).await.is_err());
}

#[cfg(test)]
#[test]
fn replay_native_shaped_admission_receipts_without_claiming_terminal() {
    for line in include_str!("../../fixtures/session_runtime_v2/native_transcripts/admission_receipts.ndjson").lines() {
        let row: Value = serde_json::from_str(line).unwrap();
        let ack = row["ack"].clone();
        assert_eq!(has_native_admission_receipt(&ack), row["nativeAdmission"].as_bool().unwrap(),
            "{}", row["label"]);
        let fresh = SubmittedTurn::Fresh { ack, resources_pending: false, receipt_durable: false };
        assert!(!fresh.is_durably_accepted(), "an admission receipt is not a durable journal commit");
    }
}

#[cfg(test)]
#[test]
fn managed_editor_echo_is_bound_to_the_transaction_without_replacing_legacy_identity() {
    let structured_txn = "1798272000000-d390fb74-d69f-4de0-932c-8912cc3105d4";
    for (provider, field) in [
        (ProviderId::Agy, "clientMessageId"),
        (ProviderId::Codex, "clientUserMessageId"),
        (ProviderId::Dsh, "requestId"),
    ] {
        let mut params = serde_json::Map::new();
        native_editor_echo_defaults(provider, &mut params, "editor-txn");
        assert_eq!(params[field], "editor-txn");
        params.insert(field.into(), json!("explicit-native-id"));
        native_editor_echo_defaults(provider, &mut params, "other-txn");
        assert_eq!(params[field], "explicit-native-id");
        // Recovered/replayed native requests keep the same first identity.
        let previous = params.clone();
        native_editor_echo_defaults(provider, &mut params, "editor-txn");
        assert_eq!(params, previous);
    }
    // Claude derives its canonical UUID from the transaction suffix.
    {
        let mut params = serde_json::Map::new();
        native_editor_echo_defaults(ProviderId::Claude, &mut params, structured_txn);
        assert_eq!(params["uuid"], "d390fb74-d69f-4de0-932c-8912cc3105d4");
        params.insert("uuid".into(), json!("explicit-claude-uuid"));
        native_editor_echo_defaults(ProviderId::Claude, &mut params, structured_txn);
        assert_eq!(params["uuid"], "explicit-claude-uuid");
    }
    // OpenCode derives its ordered `msg_<12-hex><14-alnum>` ID deterministically.
    {
        let mut params = serde_json::Map::new();
        native_editor_echo_defaults(ProviderId::Opencode, &mut params, structured_txn);
        let expected_hex = format!("{:012x}", (1798272000000u64.wrapping_mul(0x1000)) & 0xffffffffffff);
        assert_eq!(params["id"], format!("msg_{expected_hex}d390fb74d69f4d"));
        params.insert("id".into(), json!("msg_explicit"));
        native_editor_echo_defaults(ProviderId::Opencode, &mut params, structured_txn);
        assert_eq!(params["id"], "msg_explicit");
    }
    // Unstructured transactions never fabricate invalid Claude/OpenCode IDs, and ACP uses clientTxnId.
    for provider in [ProviderId::Claude, ProviderId::Opencode, ProviderId::Acp] {
        let mut params = serde_json::Map::new();
        native_editor_echo_defaults(provider, &mut params, "txn");
        assert!(params.is_empty());
    }
}
