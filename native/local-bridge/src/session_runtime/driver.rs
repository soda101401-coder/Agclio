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
}

impl DriverContext {
    /// For adapters whose historic instance header selected a logical runtime.
    pub(super) fn runtime_selection(&self) -> Option<&str> {
        self.runtime_id.as_deref().or(self.instance_id.as_deref())
    }
}

pub trait ProviderDriver: Send + Sync {
    fn id(&self) -> ProviderId;

    /// Admit dispatch only to an already-published native session with
    /// the supplied live runtime identity. Never select a fallback owner.
    fn verify_dispatch_owner(&self, _ctx: &DriverContext, _key: &SessionKey) -> Result<(), DriverError> {
        Err(DriverError::not_implemented("This provider has no verified Team dispatch binding"))
    }

    fn capabilities(&self) -> super::types::ProviderCapabilities {
        super::types::ProviderCapabilities::minimal(self.id())
    }

    fn session_capabilities(&self, _key: &SessionKey) -> Option<super::types::ProviderCapabilities> {
        None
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
