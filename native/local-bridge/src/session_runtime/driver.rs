//! ProviderDriver trait unifying all agent providers under SessionRuntime.

use super::types::{ProviderId, SessionAttachment, SessionKey, SessionSnapshot, SessionSummary};
use axum::http::StatusCode;
use serde_json::Value;
use std::{future::Future, pin::Pin};

pub type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

#[derive(Debug, Clone)]
pub struct DriverError {
    pub status: StatusCode,
    pub message: String,
    pub outcome: Option<&'static str>,
}

impl DriverError {
    pub fn bad_request(msg: impl Into<String>) -> Self {
        Self {
            status: StatusCode::BAD_REQUEST,
            message: msg.into(),
            outcome: Some("notDispatched"),
        }
    }

    pub fn unavailable(msg: impl Into<String>) -> Self {
        Self {
            status: StatusCode::SERVICE_UNAVAILABLE,
            message: msg.into(),
            outcome: Some("notDispatched"),
        }
    }

    pub fn conflict(msg: impl Into<String>) -> Self {
        Self {
            status: StatusCode::CONFLICT,
            message: msg.into(),
            outcome: Some("notDispatched"),
        }
    }

    pub fn internal(msg: impl Into<String>) -> Self {
        Self {
            status: StatusCode::INTERNAL_SERVER_ERROR,
            message: msg.into(),
            outcome: None,
        }
    }

    pub fn not_implemented(msg: impl Into<String>) -> Self {
        Self {
            status: StatusCode::NOT_IMPLEMENTED,
            message: msg.into(),
            outcome: Some("notSupported"),
        }
    }

    /// Returns a stable machine-readable error code for clients so UI layers
    /// do not need to substring-match localized or free-form error text.
    pub fn error_code(&self) -> &'static str {
        let lower = self.message.to_ascii_lowercase();
        if self.status == StatusCode::UNAUTHORIZED
            || lower.contains("-32000")
            || lower.contains("authentication required")
            || lower.contains("unauthorized")
            || lower.contains("not signed in")
            || lower.contains("revoked")
        {
            return "AUTH_REQUIRED";
        }
        if lower.contains("client transaction id is already bound") {
            return "TURN_RECEIPT_ID_MISMATCH";
        }
        if lower.contains("native send delivery is unconfirmed") {
            return "TURN_RECEIPT_UNCONFIRMED";
        }
        if lower.contains("claude storage profile changed") {
            return "CLAUDE_PROFILE_CHANGED";
        }
        if lower.contains("claude session runtime owner is not established")
            || lower.contains("claude historical runtime is not established")
        {
            return "CLAUDE_RUNTIME_OWNER_UNESTABLISHED";
        }
        if lower.contains("claude session belongs to another runtime")
            || lower.contains("claude native owner changed")
            || lower.contains("claude host runtime changed")
        {
            return "CLAUDE_RUNTIME_MISMATCH";
        }
        if lower.contains("claude trusted host is unavailable")
            || lower.contains("claude host runtime missing")
            || lower.contains("claude host generation missing")
            || lower.contains("claude auth needs its trusted host")
        {
            return "CLAUDE_HOST_UNAVAILABLE";
        }
        if lower.contains("open the claude session before sending") {
            return "CLAUDE_SESSION_NOT_OPEN";
        }
        if lower.contains("claude generation changed") {
            return "CLAUDE_GENERATION_CHANGED";
        }
        if lower.contains("claude resume requires its working directory") {
            return "CLAUDE_RESUME_CWD_REQUIRED";
        }
        if lower.contains("claude did not confirm authentication") {
            return "CLAUDE_AUTH_UNCONFIRMED";
        }
        if lower.contains("unsupported claude auth action") {
            return "CLAUDE_AUTH_ACTION_UNSUPPORTED";
        }
        if lower.contains("claude login-code requires")
            || lower.contains("claude login continuation requires")
        {
            return "CLAUDE_LOGIN_CODE_REQUIRED";
        }
        if lower.contains("cleanup not confirmed") {
            return "CLEANUP_UNCONFIRMED";
        }
        if lower.contains("timed out") || lower.contains("timeout") {
            return "STARTUP_TIMEOUT";
        }
        if lower.contains("not found") || lower.contains("no such file") || lower.contains("not installed") {
            return "CLI_NOT_FOUND";
        }
        if lower.contains("-32002") || lower.contains("invalid json") || lower.contains("protocol") {
            return "PROTOCOL_ERROR";
        }
        if self.status == StatusCode::SERVICE_UNAVAILABLE
            && (lower.contains("no active runtime binding")
                || lower.contains("session is not active")
                || lower.contains("upstream is not active")
                || lower.contains("owner has not been established")
                || lower.contains("stale"))
        {
            return "RUNTIME_SLEEPING";
        }
        match self.status {
            StatusCode::BAD_REQUEST => "BAD_REQUEST",
            StatusCode::SERVICE_UNAVAILABLE => "UNAVAILABLE",
            StatusCode::CONFLICT => "CONFLICT",
            StatusCode::NOT_IMPLEMENTED => "NOT_IMPLEMENTED",
            _ => "INTERNAL",
        }
    }
}

/// Request-scoped routing metadata extracted from HTTP headers.
#[derive(Debug, Clone, Default)]
pub struct DriverContext {
    pub profile: String,
    pub codex_generation: Option<u64>,
    pub opencode_generation: Option<String>,
    // Native transport identity; ACP uses an execution ID, DSH direct uses a connection ID.
    pub instance_id: Option<String>,
    // Public, logical host runtime selection, not proof of an executing process.
    pub runtime_id: Option<String>,
    pub(crate) host_requests: Option<super::host_requests::HostRequests>,
    // Private Team admission scope. Never inferred from ordinary public requests.
    pub(crate) team_dispatch: bool,
    pub(crate) voice_pinned: bool,
    pub(crate) team_generation: Option<u64>,
}

impl DriverContext {
    pub fn has_host_requests(&self)->bool{self.host_requests.is_some()}
    pub(crate) fn owner_pinned(&self)->bool{self.team_dispatch||self.voice_pinned}
    pub async fn request_host(&self,request:super::host_requests::HostRequest)->Result<Value,DriverError>{
        if request.profile!=self.profile || self.runtime_id.as_deref().is_some_and(|id| request.runtime_id.as_deref()!=Some(id)){return Err(DriverError::conflict("Host capability scope changed"));}
        self.host_requests.as_ref().ok_or_else(||DriverError::unavailable("Platform host capability unavailable"))?.request(request).await
    }
    /// For adapters whose historic instance header selected a logical runtime.
    pub(super) fn runtime_selection(&self) -> Option<&str> {
        self.runtime_id.as_deref().or(self.instance_id.as_deref())
    }
}

pub trait ProviderDriver: Send + Sync {
    /// This adapter has a native shared MCP implementation; legacy host-only adapters keep their contract.
    fn handles_shared_mcp_native(&self)->bool{false}

    /// Private shared MCP operation against this same native driver, not another registry.
    fn shared_mcp_native<'a>(&'a self,_ctx:&'a DriverContext,_intent:super::shared_mcp_native::NativeMcpIntent)->BoxFuture<'a,Result<Value,DriverError>> {
        Box::pin(async{Err(DriverError::not_implemented("Native shared MCP adapter unavailable"))})
    }

    /// A native read-only projection can reuse one actual configuration read.
    fn handles_shared_mcp_batch(&self)->bool{false}
    fn shared_mcp_batch<'a>(&'a self,_ctx:&'a DriverContext,
        _intents:Vec<super::shared_mcp_native::NativeMcpIntent>)->BoxFuture<'a,Result<super::shared_mcp_native::NativeMcpRows,DriverError>> {
        Box::pin(async{Err(DriverError::not_implemented("Native shared MCP batch unavailable"))})
    }

    /// Provider-native package mutation, confirmed by the same native inventory.
    fn install_native_plugin<'a>(&'a self,_ctx:&'a DriverContext,_directory:&'a str,_spec:&'a str)->BoxFuture<'a,Result<Value,DriverError>>{
        Box::pin(async{Err(DriverError::not_implemented("Native provider plugin install unavailable"))})
    }

    fn id(&self) -> ProviderId;

    /// Admit dispatch only to an already-published native session with
    /// the supplied live runtime identity. Never select a fallback owner.
    fn verify_dispatch_owner(&self, _ctx: &DriverContext, _key: &SessionKey) -> Result<(), DriverError> {
        Err(DriverError::not_implemented("This provider has no verified Team dispatch binding"))
    }

    /// Verify and pin the live native owner once, before Team dispatch. Existing ACP keeps its exact execution check.
    fn pin_dispatch_owner<'a>(&'a self, ctx:&'a DriverContext, key:&'a SessionKey) -> BoxFuture<'a,Result<DriverContext,DriverError>> {
        Box::pin(async move { self.verify_dispatch_owner(ctx,key)?; Ok(ctx.clone()) })
    }

    /// A provider may prove that a prior completed Team session can accept a
    /// new explicit turn without creating another conversation or changing its owner.
    fn supports_completed_team_resume(&self) -> bool { false }
    fn pin_completed_team_owner<'a>(&'a self, _ctx:&'a DriverContext, _key:&'a SessionKey)
        -> Option<BoxFuture<'a,Result<DriverContext,DriverError>>> { None }

    /// Prepare a native runtime once for an explicitly selected independent
    /// voice worker. No thread read or model inference is implied.
    fn pin_voice_worker_runtime<'a>(&'a self, _ctx:&'a DriverContext)->BoxFuture<'a,Result<DriverContext,DriverError>> {
        Box::pin(async {Err(DriverError::not_implemented("Independent voice workers are not supported by this native adapter"))})
    }

    /// Pin the original live owner for a voice dispatch; same native admission authority as Team.
    fn pin_voice_owner<'a>(&'a self, ctx:&'a DriverContext,key:&'a SessionKey,_params:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>> {
        self.pin_dispatch_owner(ctx,key)
    }
    fn capabilities(&self) -> super::types::ProviderCapabilities {
        super::types::ProviderCapabilities::minimal(self.id())
    }

    fn session_capabilities(&self, _key: &SessionKey) -> Option<super::types::ProviderCapabilities> {
        None
    }

    /// Dispatch a native provider auth operation. No catalog-only sign-in simulation.
    fn auth_action<'a>(&'a self, _ctx: &'a DriverContext, _action: &'a str, _params: Value) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async { Err(DriverError::not_implemented("Provider has no native auth action")) })
    }

    /// The provider owns native stream admission and runtime identity. A shell observes it only.
    fn native_auth_stream(self:std::sync::Arc<Self>,_ctx:DriverContext,_action:String,_ws:axum::extract::ws::WebSocketUpgrade)->BoxFuture<'static,axum::response::Response>{
        Box::pin(async{ super::err_response(DriverError::not_implemented("Provider has no native interactive auth stream")) })
    }

    /// Actual provider auth observation, never infer login from installation.
    fn probe_auth<'a>(&'a self, _ctx: &'a DriverContext) -> BoxFuture<'a, Result<super::auth_catalog::ProviderAuthStatus, DriverError>> {
        Box::pin(async { Err(DriverError::not_implemented("Provider auth status requires native observation")) })
    }

    /// A read-only native control catalog. No synthetic default choices.
    fn control_catalog<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: Option<&'a SessionKey>,
        _cwd: Option<&'a str>,
    ) -> BoxFuture<'a, Result<super::types::ProviderControlCatalog, DriverError>> {
        Box::pin(async { Err(DriverError::not_implemented("Provider control catalog requires native discovery")) })
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>>;

    /// Existing native, isolated text-generation path. Native automatic naming
    /// providers need no additional request.
    fn supports_automatic_title(&self) -> bool { false }

    fn automatic_title<'a>(&'a self, _ctx:&'a DriverContext, _key:&'a SessionKey, _description:&'a str)
        -> Option<BoxFuture<'a,Result<Option<String>,DriverError>>> { None }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>>;

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>>;

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>>;

    fn submit_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        self.send_turn(ctx, key, input, attachments, params, timeout_ms)
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>>;

    fn respond_approval<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>>;

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>>;

    /// Enriches a cold/offline session snapshot with cached panel metadata
    /// (models, modes, config options, slash commands) without spawning any CLI.
    fn hydrate_offline_snapshot(&self, _snapshot: &mut SessionSnapshot) {}

    fn delete_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        let id = self.id();
        Box::pin(async move {
            Err(DriverError::not_implemented(format!(
                "delete_session not implemented for provider '{id}'"
            )))
        })
    }

    fn rename_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: &'a SessionKey,
        _title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        let id = self.id();
        Box::pin(async move {
            Err(DriverError::not_implemented(format!(
                "rename_session not implemented for provider '{id}'"
            )))
        })
    }

    fn archive_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: &'a SessionKey,
        _archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        let id = self.id();
        Box::pin(async move {
            Err(DriverError::not_implemented(format!(
                "archive_session not implemented for provider '{id}'"
            )))
        })
    }

    fn fork_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        let id = self.id();
        Box::pin(async move {
            Err(DriverError::not_implemented(format!(
                "fork_session not implemented for provider '{id}'"
            )))
        })
    }

    fn compact_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        let id = self.id();
        Box::pin(async move {
            Err(DriverError::not_implemented(format!(
                "compact_session not implemented for provider '{id}'"
            )))
        })
    }

    fn revert_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        let id = self.id();
        Box::pin(async move {
            Err(DriverError::not_implemented(format!(
                "revert_session not implemented for provider '{id}'"
            )))
        })
    }

    fn native_action<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: &'a SessionKey,
        action: &'a str,
        _params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        let id = self.id();
        let action = action.to_owned();
        Box::pin(async move {
            Err(DriverError::not_implemented(format!(
                "native action '{action}' not implemented for provider '{id}'"
            )))
        })
    }
}
