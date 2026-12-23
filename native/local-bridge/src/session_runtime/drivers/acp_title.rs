//! ACP session title updates against the bound native owner.

use super::{AcpDriver, DEFAULT_RPC_TIMEOUT};
use crate::{services::acp_history, session_runtime::{driver::{DriverContext, DriverError}, types::{SessionDelta, SessionKey}}};
use serde_json::{Value, json};

impl AcpDriver {
    pub(super) async fn rename_bound_session(&self, ctx: &DriverContext, key: &SessionKey, title: String) -> Result<Value, DriverError> {
        let trimmed = title.trim();
        if trimmed.is_empty() {
            return Err(DriverError::bad_request("Title must not be empty"));
        }
        let mut persisted_title = trimmed.to_owned();
        let mut renamed_remote = false;
        if let Some(host) = self.host.as_ref().filter(|h| h.has_live_channel(&ctx.profile)) {
            let can_remote_rename = host
                .session_capabilities(&ctx.profile, &key.conversation_id)
                .is_some_and(|caps| caps.supports_rename);
            if can_remote_rename {
                let (_, res) = host
                    .rpc_request(
                        &ctx.profile,
                        Some(&key.conversation_id),
                        ctx.instance_id.as_deref(),
                        "session/set_title",
                        json!({ "sessionId": key.conversation_id, "title": trimmed }),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await
                    .map_err(Self::map_io_err)?;
                if let Some(normalized) = res["title"].as_str().map(str::trim).filter(|s| !s.is_empty()) {
                    persisted_title = normalized.to_owned();
                }
                renamed_remote = true;
            }
        }
        if let Some(home) = self.home_dir.as_deref() {
            acp_history::update_session_meta(home, &ctx.profile, &key.conversation_id, Some(&persisted_title), None)
                .map_err(|e| DriverError::internal(e.to_string()))?;
        } else if !renamed_remote {
            return Err(DriverError::unavailable("ACP history storage is not configured"));
        }
        if self.store.snapshot(key).is_some() {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "title": persisted_title }),
                },
            );
        }
        Ok(json!({ "sessionId": key.conversation_id, "title": persisted_title, "remote": renamed_remote }))
    }
}
