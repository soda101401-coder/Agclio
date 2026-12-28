//! Claude deferred session controls and native acknowledgements.
use super::*;

impl ClaudeDriver {
    pub(super) fn stage_offline_config(&self, key: &SessionKey, requests: &[Value]) -> Value {
        let mut pending = self
            .store
            .snapshot(key)
            .and_then(|s| s.native_ext.get("pendingConfig").cloned())
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let mut cleared_rejections = Map::new();
        for req in requests {
            if let Some(sub) = req["subtype"].as_str().filter(|s| !s.is_empty()) {
                pending.insert(sub.to_owned(), req.clone());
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
        let Some(pending) = self.store.snapshot(key)
            .and_then(|s| s.native_ext.get("pendingConfig").and_then(Value::as_object).cloned())
            .filter(|m| !m.is_empty()) else { return; };
        for (sub, req) in pending {
            let previous_mode = self.store.snapshot(key).and_then(|s|s.config_options.into_iter()
                .find(|o|o.id=="permission_mode")).and_then(|o|o.value.as_str().map(str::to_owned));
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
                    self.project_confirmed_config(key, &req, confirmed, previous_mode.as_deref());
                }
            }
        }
    }

    pub(super) fn project_confirmed_config(&self, key:&SessionKey, request:&Value, confirmed:Value, previous_mode:Option<&str>) -> bool {
        if confirmed["subtype"] == "set_permission_mode" {
            let mode = confirmed["mode"].as_str().filter(|mode|*mode!="plan");
            if let Some(mode) = mode.or(previous_mode.filter(|mode|*mode!="plan")) {
                self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"previousPermissionMode":mode})});
            }
        }
        let deferred = request["subtype"]=="apply_flag_settings" &&
            request["settings"].get("effortLevel").is_some() && confirmed["settings"].get("effortLevel").is_none();
        if request["subtype"]=="apply_flag_settings" && request["settings"].get("effortLevel").is_some() {
            let target=&request["settings"]["effortLevel"];
            let already_observed=!target.is_null() && self.store.snapshot(key).is_some_and(|s|s.config_options.iter().any(|o|o.id=="effort"&&o.value==*target));
            let accepted=if deferred && !already_observed {json!({"settings":{"effortLevel":target}})} else {Value::Null};
            self.store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"acceptedConfig":{"apply_flag_settings":accepted}})});
        }
        apply_config_patch_to_store(&self.store, key, &[confirmed]);
        deferred
    }
}
