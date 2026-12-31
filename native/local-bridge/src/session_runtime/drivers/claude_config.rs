//! Claude deferred session controls and native acknowledgements.
use super::*;

impl ClaudeDriver {
    pub(super) fn stage_offline_config(&self, key: &SessionKey, requests: &[Value]) -> Value {
        let mut pending = self
            .store
            .inspect_snapshot(key, |s| s.native_ext.get("pendingConfig").and_then(Value::as_object).cloned())
            .flatten()
            .unwrap_or_default();
        let mut cleared_rejections = Map::new();
        for req in requests {
            if let Some(sub) = req["subtype"].as_str().filter(|s| !s.is_empty()) {
                let mut requested = req.clone();
                if sub=="apply_flag_settings" {
                    if let (Some(previous),Some(incoming))=(pending.get(sub).and_then(|r|r["settings"].as_object()),req["settings"].as_object()) {
                        let mut merged=previous.clone();
                        // Native effort changes without Ultracode disable its request;
                        // preserve the semantic order of independent staged controls.
                        if let Some(level)=incoming.get("effortLevel").filter(|_| !incoming.contains_key("ultracode")) {
                            let prior=merged.get("effortLevel").cloned().or_else(|| self.store.inspect_snapshot(key,|s|s.config_options.iter().find(|o|o.id=="effort").map(|o|o.value.clone())).flatten());
                            if prior.as_ref()!=Some(level) { merged.remove("ultracode"); }
                        }
                        merged.extend(incoming.clone());
                        requested["settings"]=Value::Object(merged);
                    }
                }
                pending.insert(sub.to_owned(), requested);
                cleared_rejections.insert(sub.to_owned(), Value::Null);
            }
        }
        let merged = Value::Object(pending);
        self.store.apply_delta(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({"pendingConfig":merged.clone(),"pendingConfigRejected":cleared_rejections}),
            },
        );
        merged
    }

    pub(super) async fn flush_pending_config(&self, key: &SessionKey, generation: Option<u64>) {
        let Some(pending) = self.store.inspect_snapshot(key, |s| s.native_ext.get("pendingConfig").and_then(Value::as_object).cloned())
            .flatten()
            .filter(|m| !m.is_empty()) else { return; };
        for (sub, req) in pending {
            let previous_mode = self.store.inspect_snapshot(key, |s| s.config_options.iter()
                .find(|o|o.id=="permission_mode").and_then(|o|o.value.as_str().map(str::to_owned))).flatten();
            let Ok(receipt) = self.host().session_control_at(
                &key.conversation_id, generation, req.clone(), Duration::from_secs(15)
            ).await else { continue; };
            let (confirmed, rejected) = match acknowledged_claude_control(&req, &receipt) {
                Ok(confirmed) => (Some(confirmed), Value::Null),
                Err(error) if receipt["subtype"] == "error" => (None, json!({"request":req.clone(),"error":error.message})),
                Err(_) => continue,
            };
            // A native refusal is terminal for this staged request. Keep the
            // actual refusal in the session projection, not in the replay queue.
            // An unknown receipt/transport failure remains pending as before.
            if self.host().live_session_identity(&key.conversation_id).await.map(|(_,g)|g) != generation { return; }
            let outcome = self.store.apply_delta_if(
                key, SessionDelta::NativeExtPatched{patch:json!({
                    "pendingConfig":{(&sub):Value::Null},
                    "pendingConfigRejected":{(&sub):rejected},
                })},
                |current|current.is_some_and(|snap|snap.native_ext["pendingConfig"].get(&sub)==Some(&req)),
            );
            if outcome.is_some() {
                if let Some(confirmed) = confirmed {
                    let needs_settings = self.needs_ultracode_observation(key, &req, &confirmed);
                    self.project_confirmed_config(key, &req, confirmed, previous_mode.as_deref());
                    if needs_settings { self.observe_ultracode(key,generation).await; }
                }
            }
        }
    }

    pub(super) fn needs_ultracode_observation(&self,key:&SessionKey,req:&Value,confirmed:&Value)->bool {
        if req["settings"].get("ultracode").is_some() {
            return confirmed["settings"].get("ultracode").is_none();
        }
        (req["subtype"]=="set_model" || req["settings"].get("effortLevel").is_some()) &&
            self.store.inspect_snapshot(key,|s|s.native_ext["claudeUltracode"]["available"].is_boolean()).unwrap_or(false)
    }

    pub(super) async fn observe_ultracode(&self,key:&SessionKey,generation:Option<u64>) {
        // Read native flags once after a relevant acknowledged mutation. The same
        // owner-bound event bridge projects the answer; no retry/poll or synthetic state.
        let _ = self.host().session_control_at(&key.conversation_id,generation,
            json!({"subtype":"get_settings"}),Duration::from_secs(15)).await;
    }

    pub(super) fn project_confirmed_config(&self, key:&SessionKey, request:&Value, confirmed:Value, previous_mode:Option<&str>) -> bool {
        if confirmed["subtype"] == "set_permission_mode" {
            let mode = confirmed["mode"].as_str().filter(|mode|*mode!="plan");
            if let Some(mode) = mode.or(previous_mode.filter(|mode|*mode!="plan")) {
                self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"previousPermissionMode":mode})});
            }
        }
        let mut deferred = false;
        if request["subtype"]=="apply_flag_settings" {
            let mut accepted=Map::new();
            for (field,id) in [("effortLevel","effort"),("ultracode","ultracode")] {
                if let Some(target)=request["settings"].get(field) {
                    let unobserved=confirmed["settings"].get(field).is_none();
                    deferred |= unobserved;
                    let already_observed=!target.is_null() && self.store.inspect_snapshot(key,|s|s.config_options.iter().any(|o|o.id==id&&o.value==*target)).unwrap_or(false);
                    accepted.insert(field.to_owned(),if unobserved && !already_observed {target.clone()} else {Value::Null});
                }
            }
            if !accepted.is_empty() {
                self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"acceptedConfig":{"apply_flag_settings":{"settings":accepted}}})});
            }
        }
        apply_config_patch_to_store(&self.store, key, &[confirmed]);
        deferred
    }
}
