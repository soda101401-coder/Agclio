//! Native OpenCode config operations shared by immediate writes and deferred replay.
use super::*;

fn requested_model_ref(
    model: &Value, patch: &serde_json::Map<String, Value>, cfg: &OpenCodeSessionConfig,
) -> Result<(Value, String), DriverError> {
    let (_, next) = build_model_ref(model, None)?;
    let variant = match patch.get("variant") {
        Some(value) => value.as_str(),
        None if cfg.model.as_deref() == Some(next.as_str()) => cfg.variant.as_deref(),
        None => None,
    };
    build_model_ref(model, variant)
}

// The durable nativeExt uses JSON merge-patch. A literal null would
// delete the pending variant field rather than remember the user's reset.
// The local empty-string marker is already consumed as no variant by
// requested_model_ref/build_model_ref; it never reaches a native model request.
fn pending_variant(value: Value) -> Value {
    if value.is_null() { json!("") } else { value }
}

// One native writer; replay continues after a failed field, while a direct
// control write returns that native error and keeps its original response map.
struct ConfigWrites<'a> {
    client: &'a Client,
    auth: &'a OpenCodeAuth,
    replay: bool,
    all_ok: bool,
    results: serde_json::Map<String, Value>,
}

impl ConfigWrites<'_> {
    fn checked<T>(&mut self, result: Result<T, DriverError>) -> Result<Option<T>, DriverError> {
        match result {
            Ok(value) => Ok(Some(value)),
            Err(_) if self.replay => { self.all_ok = false; Ok(None) }
            Err(error) => Err(error),
        }
    }

    async fn write(&mut self, method: Method, url: String, body: Value, field: &str, label: &str)
        -> Result<bool, DriverError> {
        let duration = Duration::from_secs(if self.replay { 15 } else { 20 });
        let result = OpenCodeDriver::request_json(self.client, method, url, self.auth, Some(&body), duration)
            .await.and_then(|(status, body)| { ensure_ok(status, &body, label)?; Ok(body) });
        let Some(body) = self.checked(result)? else { return Ok(false); };
        if !self.replay { self.results.insert(field.to_owned(), body); }
        Ok(true)
    }
}

impl OpenCodeDriver {
    pub(super) async fn read_observed_config(&self,key:&SessionKey,base:&str,auth:&OpenCodeAuth,client:&Client)->Result<OpenCodeSessionConfig,DriverError>{
        let directory=self.store.inspect_snapshot(key,|snap|session_directory(snap).map(str::to_owned)).flatten();
        let url=append_directory_query(&format!("{base}/session/{}",encode_seg(&key.conversation_id)),directory.as_deref());
        let (status,body)=Self::request_json(client,Method::GET,url,auth,None,Duration::from_secs(15)).await?;
        ensure_ok(status,&body,"read native session controls")?;
        let info=unwrap_data(&body);
        if info["id"].as_str()!=Some(key.conversation_id.as_str()){return Err(DriverError::conflict("OpenCode control read returned another session"))}
        let agent=info["agent"].as_str().map(str::to_owned);
        let mut model=info["model"]["providerID"].as_str().zip(info["model"]["id"].as_str()).map(|(p,m)|format!("{p}/{m}"));
        if info["model"].get("variant").is_some_and(|v|!v.is_null()&&!v.is_string()){return Err(DriverError::internal("OpenCode returned invalid native model variant"));}
        let mut variant=info["model"]["variant"].as_str().map(str::to_owned);
        if model.is_none()&&!info["model"].is_null(){return Err(DriverError::internal("OpenCode returned invalid native model"));}
        if model.is_none()&&info["model"].is_null(){
            let default_url=append_directory_query(&format!("{base}/model/default"),directory.as_deref());
            if let Ok((status,body))=Self::request_json(client,Method::GET,default_url,auth,None,Duration::from_secs(15)).await{if status.is_success(){let native=unwrap_data(&body);model=native["providerID"].as_str().zip(native["id"].as_str()).map(|(p,m)|format!("{p}/{m}"));if model.is_some(){if native.get("variant").is_some_and(|v|!v.is_null()&&!v.is_string()){return Err(DriverError::internal("OpenCode returned invalid native default variant"));}variant=native["variant"].as_str().map(str::to_owned);}}}
        }
        let rules=info.get("permissions").filter(|v|!v.is_null()).cloned().unwrap_or_else(||json!([]));
        let permission_mode=opencode_perms::MODES.iter().find(|mode|json!(opencode_perms::session_rules(mode,agent.as_deref().unwrap_or("")).unwrap_or_default())==rules).map(|mode|(*mode).to_owned());
        Ok(OpenCodeSessionConfig{model,variant,agent,permission_mode})
    }
    pub(super) fn stage_offline_config(
        &self,
        key: &SessionKey,
        obj: &serde_json::Map<String, Value>,
        patch: &Value,
    ) -> Result<Value, DriverError> {
        let mut cfg = self.stored_config(key).unwrap_or_default();
        let mut pending = self
            .store
            .snapshot(key)
            .and_then(|s| s.native_ext.get("pendingConfig").cloned())
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let mut handled_session_field = false;

        if let Some(model_val) = obj.get("model") {
            handled_session_field = true;
            let (model_ref, model_id_str) = requested_model_ref(model_val, obj, &cfg)?;
            cfg.model = Some(model_id_str.clone());
            cfg.variant = model_ref["variant"].as_str().map(str::to_owned);
            pending.insert("model".to_owned(), Value::String(model_id_str));
            pending.insert("variant".into(), pending_variant(json!(cfg.variant)));
        } else if let Some(variant_val) = obj.get("variant") {
            handled_session_field = true;
            cfg.variant = variant_val
                .as_str()
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            pending.insert("variant".to_owned(), pending_variant(variant_val.clone()));
        }

        if let Some(agent) = obj.get("agent").and_then(Value::as_str) {
            handled_session_field = true;
            cfg.agent = Some(agent.to_owned());
            pending.insert("agent".to_owned(), Value::String(agent.to_owned()));
        }

        if let Some(mode) = obj.get("permissionMode").and_then(Value::as_str) {
            handled_session_field = true;
            if !opencode_perms::is_valid_mode(mode) {
                return Err(DriverError::bad_request(format!(
                    "Unknown OpenCode permission mode: {mode}"
                )));
            }
            cfg.permission_mode = Some(mode.to_owned());
            pending.insert("permissionMode".to_owned(), Value::String(mode.to_owned()));
        } else if let Some(perms) = obj.get("permissions") {
            handled_session_field = true;
            pending.insert("permissions".to_owned(), perms.clone());
        }

        let runtime_patch = if let Some(rt) = obj.get("runtimeConfig").filter(|v| v.is_object()) {
            Some(rt.clone())
        } else if !handled_session_field {
            Some(patch.clone())
        } else {
            None
        };
        if let Some(rt_patch) = runtime_patch {
            pending.insert("runtimeConfig".to_owned(), rt_patch);
            if obj.get("reload").and_then(Value::as_bool) == Some(true) {
                pending.insert("reload".to_owned(), Value::Bool(true));
            }
        }

        let merged = Value::Object(pending);
        self.store.apply_delta(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({ "pendingConfig": merged.clone() }),
            },
        );
        Ok(merged)
    }

    pub(super) async fn apply_native_config(
        &self, key: &SessionKey, base: &str, auth: &OpenCodeAuth, client: &Client,
        obj: &serde_json::Map<String, Value>, cfg: &mut OpenCodeSessionConfig, replay: bool,
    ) -> Result<(serde_json::Map<String, Value>, bool), DriverError> {
        let sid = encode_seg(&key.conversation_id);
        let session = format!("{base}/session/{sid}");
        let mut writes = ConfigWrites { client, auth, replay, all_ok:true, results:Default::default() };
        let mut handled_session_field = false;

        if let Some(model) = obj.get("model") {
            handled_session_field = true;
            if let Some((model_ref, id)) = writes.checked(requested_model_ref(model, obj, cfg))? {
                cfg.model = Some(id);
                cfg.variant = model_ref["variant"].as_str().map(str::to_owned);
                writes.write(Method::POST, format!("{session}/model"), json!({"model":model_ref}), "model", "set model").await?;
            }
        } else if let Some(variant) = obj.get("variant") {
            handled_session_field = true;
            cfg.variant = variant.as_str().filter(|s| !s.is_empty()).map(str::to_owned);
            if let Some(model) = cfg.model.as_ref() {
                if let Some((model_ref, _)) = writes.checked(build_model_ref(&json!(model), cfg.variant.as_deref()))? {
                    writes.write(Method::POST, format!("{session}/model"), json!({"model":model_ref}), "variant", "set variant").await?;
                }
            } else if replay { writes.all_ok = false; }
        }

        if let Some(agent) = obj.get("agent").and_then(Value::as_str) {
            handled_session_field = true;
            cfg.agent = Some(agent.to_owned());
            writes.write(Method::POST, format!("{session}/agent"), json!({"agent":agent}), "agent", "set agent").await?;
        }

        if let Some(mode) = obj.get("permissionMode").and_then(Value::as_str) {
            handled_session_field = true;
            if writes.checked(if opencode_perms::is_valid_mode(mode) { Ok(()) }
                else { Err(DriverError::bad_request(format!("Unknown OpenCode permission mode: {mode}"))) })?.is_some() {
                cfg.permission_mode = Some(mode.to_owned());
                let rules = opencode_perms::session_rules(mode, cfg.agent.as_deref().unwrap_or("")).unwrap_or_default();
                writes.write(Method::PATCH, session.clone(), json!({"permissions":rules}), "permissions", "set permissions").await?;
            }
        } else if let Some(perms) = obj.get("permissions") {
            handled_session_field = true;
            writes.write(Method::PATCH, session, json!({"permissions":perms}), "permissions", "set permissions").await?;
        }

        let runtime_patch = obj.get("runtimeConfig").filter(|v| v.is_object()).cloned()
            .or_else(|| (!replay && !handled_session_field).then(|| Value::Object(obj.clone())));
        if let Some(runtime_patch) = runtime_patch {
            if writes.write(Method::PATCH, format!("{base}/config"), runtime_patch, "config", "config patch").await?
                && obj.get("reload").and_then(Value::as_bool) == Some(true) {
                // Native reload is intentionally best effort for both paths;
                // the config's own write result is not replaced by reload's.
                let _ = Self::request_json(client, Method::POST, format!("{base}/location/reload"),
                    auth, Some(&json!({})), Duration::from_secs(15)).await;
            }
        }
        Ok((writes.results, writes.all_ok))
    }

    pub(super) async fn flush_pending_config(
        &self, key: &SessionKey, base: &str, auth: &OpenCodeAuth, client: &Client,
        override_pending: Option<Value>,
    ) {
        let pending = override_pending.or_else(|| self.store.snapshot(key)
            .and_then(|s| s.native_ext.get("pendingConfig").cloned()));
        let Some(obj) = pending.and_then(|v|v.as_object().cloned()).filter(|m|!m.is_empty()) else { return; };
        let Ok(mut cfg) = self.read_observed_config(key,base,auth,client).await else { return; };
        let Ok((_, mut all_ok)) = self.apply_native_config(key,base,auth,client,&obj,&mut cfg,true).await else { return; };
        if let Ok(actual) = self.read_observed_config(key,base,auth,client).await {
            if (obj.contains_key("model")&&actual.model!=cfg.model)||(obj.contains_key("variant")&&actual.variant!=cfg.variant)
                ||(obj.contains_key("agent")&&actual.agent!=cfg.agent)||(obj.contains_key("permissionMode")&&actual.permission_mode!=cfg.permission_mode) {
                all_ok = false;
            }
            self.configs.lock().unwrap().insert(key.clone(),actual.clone());
            self.emit_config_options(key,&actual);
        } else { all_ok=false; }
        if all_ok {
            self.store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch:json!({"pendingConfig":Value::Null}) },
                |snapshot| snapshot.and_then(|s|s.native_ext.get("pendingConfig"))
                    .and_then(Value::as_object)==Some(&obj));
        }
    }
}


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_model_switch_does_not_carry_another_models_reasoning_variant() {
        let cfg=OpenCodeSessionConfig{model:Some("openai/old".into()),variant:Some("high".into()),..Default::default()};
        let patch=serde_json::Map::new();
        let (same,_)=requested_model_ref(&json!("openai/old"),&patch,&cfg).unwrap();
        assert_eq!(same["variant"],"high");
        let (different,_)=requested_model_ref(&json!("openai/new"),&patch,&cfg).unwrap();
        assert!(different.get("variant").is_none());
        let explicit=json!({"variant":null});
        let (reset,_)=requested_model_ref(&json!("openai/old"),explicit.as_object().unwrap(),&cfg).unwrap();
        assert!(reset.get("variant").is_none());
    }

    #[test]
    fn deferred_default_variant_is_not_a_merge_patch_tombstone() {
        let cfg=OpenCodeSessionConfig{model:Some("openai/old".into()),variant:Some("high".into()),..Default::default()};
        let deferred = json!({"variant":pending_variant(Value::Null)});
        // The durable store merge keeps a non-null value.
        assert_eq!(deferred["variant"],"");
        let (native,_)=requested_model_ref(&json!("openai/old"),deferred.as_object().unwrap(),&cfg).unwrap();
        assert!(native.get("variant").is_none());
        assert_eq!(pending_variant(json!("high")),"high");
    }
}
