//! Native Claude host ownership and status receipt conversion.
use super::*;

impl ClaudeDriver {
    pub(super) fn scoped_host_runtime(&self, ctx: &DriverContext, key: Option<&SessionKey>) -> Result<Option<String>, DriverError> {
        if let Some(key) = key {
            if key.profile != ctx.profile { return Err(DriverError::conflict("Claude storage profile changed")); }
            let owner = self.store.inspect_snapshot(key, |s| s.canonical_meta.runtime_id.clone()).flatten()
                .ok_or_else(|| DriverError::unavailable("Claude session runtime owner is not established"))?;
            if ctx.runtime_id.as_ref().is_some_and(|id| id != &owner) { return Err(DriverError::conflict("Claude session belongs to another runtime")); }
            Ok(Some(owner))
        } else { Ok(ctx.runtime_id.clone()) }
    }

    pub(super) async fn request_claude_host(&self, ctx: &DriverContext, key: Option<&SessionKey>, kind: &str, intent: Value) -> Result<Value, DriverError> {
        if !ctx.has_host_requests() { return Err(DriverError::unavailable("Claude trusted host is unavailable")); }
        let runtime_id = self.scoped_host_runtime(ctx, key)?;
        let parse_status = kind == "authStatus" && intent["operation"] == "status";
        let mut reply = ctx.request_host(crate::session_runtime::host_requests::HostRequest {
            provider: ProviderId::Claude, profile: ctx.profile.clone(), runtime_id: runtime_id.clone(),
            conversation_id: key.map(|k| k.conversation_id.clone()), kind: kind.to_owned(), intent,
        }).await?;
        let observed = reply["runtimeId"].as_str().filter(|id| !id.is_empty())
            .ok_or_else(|| DriverError::unavailable("Claude host did not attest runtime identity"))?;
        if runtime_id.as_deref().is_some_and(|id| id != observed) ||
            key.is_some() && self.scoped_host_runtime(ctx, key)?.as_deref() != Some(observed) {
            return Err(DriverError::conflict("Claude host runtime changed"));
        }
        if parse_status {
            reply["status"] = crate::claude_stdio::supervised_status_payload(&reply["status"]).map_err(map_io_err)?;
        }
        Ok(reply)
    }

}
