//! ProviderDriver trait unifying all agent providers under SessionRuntime.

use super::types::{ProviderId, SessionKey, SessionSnapshot, SessionSummary};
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
}

/// Request-scoped routing metadata extracted from HTTP headers.
#[derive(Debug, Clone, Default)]
pub struct DriverContext {
    pub profile: String,
    pub codex_generation: Option<u64>,
    pub opencode_generation: Option<String>,
    pub instance_id: Option<String>,
}

pub trait ProviderDriver: Send + Sync {
    fn id(&self) -> ProviderId;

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
        params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>>;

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
}
