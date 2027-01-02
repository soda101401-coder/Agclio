//! The native session/new negotiation is an owned, hidden draft until its
//! first user prompt reaches that same native execution. The alias is only a
//! durable lookup receipt, not a second conversation or a second settings store.
use super::*;

const ALIAS: &str = "acpNativeDraftAlias";
const DRAFT: &str = "acpDraftLifecycle";
const OPTIONS: &str = "acpOptionsPreview";
const RELEASE_TIMEOUT: Duration = Duration::from_secs(3);

pub(super) struct AcpDraftRequest {
    pub(super) alias: SessionKey,
    runtime_id: String,
    provider_id: String,
    requested_cwd: String,
    pub(super) preview: bool,
    discard: bool,
}
impl AcpDraftRequest {
    pub(super) fn parse(ctx: &DriverContext, params: &Value, cwd: &str) -> Result<Option<Self>, DriverError> {
        let Some(raw) = params.get("agclioAcpDraft") else { return Ok(None); };
        let id = raw["id"].as_str().filter(|id| {
            id.strip_prefix("acp-new-").is_some_and(|suffix| {
                suffix.len() == 36 && suffix.as_bytes().iter().enumerate().all(|(i, c)| {
                    if [8, 13, 18, 23].contains(&i) { *c == b'-' } else { c.is_ascii_hexdigit() }
                })
            })
        }).ok_or_else(|| DriverError::bad_request("ACP draft requires a valid local draft ID"))?;
        let alias = SessionKey::validated(&ctx.profile, ProviderId::Acp, id).map_err(DriverError::bad_request)?;
        let runtime_id = ctx.runtime_id.as_deref().filter(|id| !id.is_empty())
            .or_else(|| params["runtimeId"].as_str().filter(|id| !id.is_empty()))
            .ok_or_else(|| DriverError::bad_request("ACP draft requires its selected runtime"))?;
        if params["runtimeId"].as_str().is_some_and(|runtime| runtime != runtime_id) {
            return Err(DriverError::conflict("ACP draft runtime changed"));
        }
        let provider_id = params["providerId"].as_str().filter(|id| !id.is_empty())
            .ok_or_else(|| DriverError::bad_request("ACP draft requires its selected provider"))?;
        if !cwd.starts_with('/') || cwd.chars().any(char::is_control) || ctx.instance_id.is_some() || params.get("executionId").is_some() {
            return Err(DriverError::bad_request("ACP draft requires its scoped native provider and working directory"));
        }
        let preview = raw["preview"].as_bool().ok_or_else(|| DriverError::bad_request("Invalid ACP draft operation"))?;
        let discard = raw["discard"] == true;
        if discard && !preview {
            return Err(DriverError::bad_request("ACP draft discard cannot adopt a conversation"));
        }
        if preview && params.get("configOptions").is_some() {
            return Err(DriverError::bad_request("ACP preview cannot write user options"));
        }
        Ok(Some(Self { alias, runtime_id: runtime_id.into(), provider_id: provider_id.into(),
            requested_cwd: cwd.into(), preview, discard }))
    }
}

impl AcpDriver {
    pub(super) async fn preview_native_options(&self,ctx:&DriverContext,draft:&AcpDraftRequest,cwd:&str,execution:&str)->Result<SessionSnapshot,DriverError>{
        let host=self.require_host()?;
        let (actual,response)=host.rpc_request(&ctx.profile,None,Some(execution),"session/options",json!({"cwd":cwd}),Duration::from_secs(12)).await.map_err(Self::map_io_err)?;
        if actual!=execution {return Err(DriverError::conflict("ACP options owner changed"));}
        host.verify_native_owner(&ctx.profile,&draft.runtime_id,&draft.provider_id,cwd,execution).map_err(Self::map_io_err)?;
        validate_session_options_response(&response).map_err(|e|DriverError::internal(e.to_string()))?;
        // A scoped projection keyed by the Android draft, not an ACP session ID.
        let mut snapshot=SessionSnapshot::empty(draft.alias.clone());
        snapshot.native_ext=json!({"cwd":cwd,"runtimeId":draft.runtime_id,"acpProvider":draft.provider_id,"executionId":execution,
            (OPTIONS):{"cwd":draft.requested_cwd},"modes":response["modes"],"models":response["models"]});
        snapshot.config_options=super::config_projection::parse_config_options(response["configOptions"].as_array().map(Vec::as_slice).unwrap_or_default());
        snapshot.config_options=acp_catalog(&snapshot).config_options;
        Ok(self.store.replace_snapshot(snapshot))
    }

    pub(super) fn record_native_draft(&self, scope: &AcpDraftRequest, key: &SessionKey, execution: &str) {
        let mut alias = SessionSnapshot::empty(scope.alias.clone());
        alias.native_ext = json!({ (ALIAS): {
            "nativeId":key.conversation_id, "runtimeId":scope.runtime_id,
            "providerId":scope.provider_id, "cwd":scope.requested_cwd, "executionId":execution
        } });
        self.store.replace_snapshot(alias);
    }

    pub(super) fn hide_acp_draft(&self, key: &SessionKey) -> bool {
        self.store.inspect_snapshot(key, |snapshot| {
            snapshot.native_ext[ALIAS].is_object() || snapshot.native_ext[OPTIONS].is_object()
                || snapshot.native_ext[DRAFT]["state"].as_str().is_some_and(|state| state != "sent")
        }) == Some(true)
    }

    pub(super) fn set_draft_state(&self, key: &SessionKey, state: &str) {
        let Some(id) = self.store.inspect_snapshot(key, |s| {
            s.native_ext[DRAFT]["draftId"].as_str().map(str::to_owned)
        }).flatten() else { return; };
        self.store.apply_delta(key, SessionDelta::NativeExtPatched {
            patch: json!({ (DRAFT): {"draftId":id,"state":state,"updatedAtMs":now_ms()} }),
        });
    }

    pub(super) fn note_adopted_draft_written(&self, key: &SessionKey) {
        if self.store.inspect_snapshot(key, |s| s.native_ext[DRAFT]["state"] == "adopted") == Some(true) {
            self.set_draft_state(key, "sent");
        }
    }

    pub(super) fn require_adopted_draft_before_prompt(&self, ctx: &DriverContext, key: &SessionKey, execution_hint: Option<&str>) -> Result<(), DriverError> {
        // Normal prompts and rejected drafts only inspect their lifecycle. Copy
        // owner fields for the adopted case, then release the store read lock
        // before the existing native host and execution validation.
        let adopted = self.store.inspect_snapshot(key, |snapshot| {
            let native = &snapshot.native_ext;
            if native[ALIAS].is_object() || native[OPTIONS].is_object() {
                return Err(DriverError::conflict("ACP draft alias cannot receive a prompt"));
            }
            match native[DRAFT]["state"].as_str() {
                None | Some("sent") => Ok(None),
                Some("adopted") => {
                    let execution = native["executionId"].as_str()
                        .ok_or_else(|| DriverError::conflict("ACP draft execution is missing"))?;
                    Ok(Some((execution.to_owned(), native["runtimeId"].as_str().unwrap_or("").to_owned(),
                        native["acpProvider"].as_str().unwrap_or("").to_owned(),
                        native["cwd"].as_str().unwrap_or("").to_owned())))
                }
                Some(_) => Err(DriverError::conflict("ACP draft has not been adopted by its scope")),
            }
        }).transpose()?.flatten();
        if let Some((execution, runtime, provider, cwd)) = adopted {
            let host = self.require_host()?;
            if key.profile != ctx.profile
                || ctx.runtime_id.as_deref().is_some_and(|id| id != runtime.as_str())
                || ctx.instance_id.as_deref().or(execution_hint).is_some_and(|id| id != execution.as_str())
                || execution_hint.is_some_and(|id| id != execution.as_str())
                || !host.owns_live_session(&ctx.profile, &key.conversation_id, &execution)
                || host.verify_native_owner(&ctx.profile, &runtime, &provider, &cwd, &execution).is_err() {
                return Err(DriverError::unavailable("ACP draft execution changed before its first prompt"));
            }
        }
        Ok(())
    }

    pub(super) async fn reuse_native_draft(
        &self, ctx: &DriverContext, draft: &AcpDraftRequest, params: &Value,
    ) -> Result<Option<SessionSnapshot>, DriverError> {
        let Some(alias) = self.store.snapshot(&draft.alias) else {
            if draft.discard { return Err(DriverError::conflict("ACP draft is already absent")); }
            return Ok(None);
        };
        if alias.native_ext[OPTIONS].is_object() {
            let ext=&alias.native_ext;
            if ext["runtimeId"]!=draft.runtime_id || ext["acpProvider"]!=draft.provider_id || ext[OPTIONS]["cwd"]!=draft.requested_cwd {
                return Err(DriverError::conflict("ACP options preview belongs to a different provider, runtime or workspace"));
            }
            if draft.discard {return Ok(Some(alias));} // no native session exists to close
            if draft.preview {
                let live=ext["executionId"].as_str().zip(ext["cwd"].as_str()).is_some_and(|(execution,cwd)|
                    self.require_host().is_ok_and(|host|host.verify_native_owner(&ctx.profile,&draft.runtime_id,&draft.provider_id,cwd,execution).is_ok()));
                if live {return Ok(Some(alias));}
            }
            return Ok(None); // actual first send performs native session/new
        }
        let alias = &alias.native_ext[ALIAS];
        if alias["runtimeId"] != draft.runtime_id || alias["providerId"] != draft.provider_id
            || alias["cwd"] != draft.requested_cwd {
            return Err(DriverError::conflict("ACP draft belongs to a different provider, runtime or workspace"));
        }
        let native_id = alias["nativeId"].as_str()
            .ok_or_else(|| DriverError::conflict("ACP draft native ID is missing"))?;
        let execution = alias["executionId"].as_str()
            .ok_or_else(|| DriverError::conflict("ACP draft execution is missing"))?;
        let key = SessionKey::validated(&ctx.profile, ProviderId::Acp, native_id).map_err(DriverError::bad_request)?;
        let snapshot = self.store.snapshot(&key).ok_or_else(|| DriverError::conflict("ACP draft native snapshot is missing"))?;
        if snapshot.native_ext[DRAFT]["draftId"] != draft.alias.conversation_id
            || snapshot.native_ext["acpProvider"] != draft.provider_id
            || snapshot.native_ext["runtimeId"] != draft.runtime_id
            || snapshot.native_ext["executionId"] != execution {
            return Err(DriverError::conflict("ACP draft owner receipt changed"));
        }
        let state = snapshot.native_ext[DRAFT]["state"].as_str().unwrap_or("");
        let host = self.require_host()?;
        let live = host.owns_live_session(&ctx.profile, native_id, execution)
            && host.verify_native_owner(&ctx.profile, &draft.runtime_id, &draft.provider_id,
                 snapshot.native_ext["cwd"].as_str().unwrap_or(""), execution).is_ok();
        if draft.discard {
            if state == "discarded" { return Ok(Some(snapshot)); }
            if state != "prepared" { return Err(DriverError::conflict("A submitted ACP draft cannot be discarded")); }
            if live {
                let _ = host.rpc_request(&ctx.profile, Some(native_id), Some(execution),
                    "session/close", json!({"sessionId":native_id}), RELEASE_TIMEOUT).await;
                // The framework only releases an isolated execution if no other real session uses it.
                host.release_session_route(&ctx.profile, native_id);
            }
            self.set_draft_state(&key, "discarded");
            return Ok(Some(self.store.snapshot_or_empty(&key)));
        }
        if !live || state == "discarded" {
            if !matches!(state, "prepared" | "discarded") {
                return Err(DriverError::conflict("This ACP draft may already contain work on its original execution"));
            }
            // Exiting the idle/reaped preview never loses a user message. Keep its
            // native row hidden and let this explicit action negotiate a fresh execution.
            self.set_draft_state(&key, "discarded");
            return Ok(None);
        }
        if draft.preview {
            if state != "prepared" { return Err(DriverError::conflict("ACP draft was already submitted")); }
            return Ok(Some(snapshot));
        }
        if state == "sent" {
            return Err(DriverError::conflict("ACP draft has already sent a prompt; reopen the native conversation"));
        }
        if !matches!(state, "prepared" | "adopted") {
            return Err(DriverError::conflict("Unknown ACP draft lifecycle state"));
        }
        self.apply_initial_draft_options(ctx, &key, execution, params).await?;
        self.set_draft_state(&key, "adopted");
        Ok(Some(self.store.snapshot_or_empty(&key)))
    }

    pub(super) async fn apply_initial_draft_options(
        &self, ctx: &DriverContext, key: &SessionKey, exec_id: &str, params: &Value,
    ) -> Result<(), DriverError> {
        let Some(expected)=params["agclioAcpInitialControls"].as_object() else{return Ok(());};
        let mut ordered:Vec<_>=self.store.snapshot(key).map(|snapshot|
            acp_catalog(&snapshot).config_options.into_iter().map(|option|option.id).collect()).unwrap_or_default();
        // Respect the native option order. Retain any staged choice for final
        // validation against the re-negotiated option list.
        for id in expected.keys(){if !ordered.contains(id){ordered.push(id.clone());}}
        // Legacy models/modes have no ordering metadata. Select the model first,
        // since its native receipt may change the mode choices.
        if let (Some(model),Some(mode))=(ordered.iter().position(|id|id=="session/set_model"),ordered.iter().position(|id|id=="session/set_mode")){
            if model>mode {let id=ordered.remove(model);ordered.insert(mode,id);}
        }
        for id in ordered {
            let Some(value)=expected.get(&id) else{continue;};
            let selected=|snapshot:&SessionSnapshot|acp_catalog(&snapshot).config_options.into_iter().find(|option|option.id==id);
            let Some(option)=self.store.snapshot(key).as_ref().and_then(|snapshot|selected(snapshot)) else {
                return Err(DriverError::bad_request(format!("ACP did not advertise the requested initial {id}")));
            };
            if option.value==*value {continue;}
            if !super::config_projection::acp_choice_allows(&option,value) {
                return Err(DriverError::bad_request(format!("ACP did not advertise the requested initial {id}")));
            }
            let patch=match id.as_str() {
                "session/set_model"=>json!({"modelId":value,"executionId":exec_id}),
                "session/set_mode"=>json!({"modeId":value,"executionId":exec_id}),
                _=>json!({"configId":id,"value":value,"executionId":exec_id}),
            };
            self.set_config(ctx,key,patch).await?;
            if !self.store.snapshot(key).as_ref().and_then(|snapshot|selected(snapshot)).is_some_and(|option|option.value==*value){
                return Err(DriverError::conflict(format!("ACP did not confirm the initial {id}")));
            }
        }
        let final_options=self.store.snapshot(key).map(|snapshot|acp_catalog(&snapshot).config_options).unwrap_or_default();
        if let Some(id)=expected.iter().find_map(|(id,value)|(!final_options.iter().any(|option|option.id==*id&&option.value==*value)).then_some(id)){
            return Err(DriverError::conflict(format!("ACP changed the initial {id} while configuring the session")));
        }
        Ok(())
    }
}
