//! Read native OpenCode MCP state without borrowing another runtime or waking a CLI.
use super::OpenCodeProxy;
use axum::http::{HeaderMap, StatusCode};
use serde::Deserialize;
use serde_json::Value;
use std::{sync::Arc, time::Duration};

const MAX_STATUS_BYTES: usize = 8 * 1024 * 1024;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct InventoryLocation {
    runtime_id: Option<String>,
    directory: Option<String>,
}

#[derive(Deserialize)]
struct NativeInventory {
    data: Vec<Value>,
}

impl OpenCodeProxy {
    pub(crate) fn local_video(&self) -> Option<&crate::services::video_transport::VideoMcp> {
        self.host_requests.get()?.video()
    }

    pub(crate) async fn mcp_status(
        &self, headers: &HeaderMap, remote: bool, profile: Option<&str>, target: &Value,
    ) -> Result<Vec<Value>, StatusCode> {
        let location: InventoryLocation = serde_json::from_value(target.clone())
            .map_err(|_| StatusCode::BAD_REQUEST)?;
        if location.directory.as_ref().is_some_and(|path| !path.starts_with('/') || path.contains('\0')) {
            return Err(StatusCode::BAD_REQUEST);
        }
        let endpoint = self.request_endpoint(headers)?;
        let same_owner = || {
            if remote {
                return location.runtime_id.is_none() && self.endpoint(None)
                    .is_some_and(|current| Arc::ptr_eq(&current, &endpoint));
            }
            match (location.runtime_id.as_deref(), endpoint.generation.as_deref(), profile) {
                (Some(runtime), Some(generation), Some(profile)) => {
                    endpoint.profile.as_deref() == Some(profile) &&
                        self.generation_for_runtime(runtime).as_deref() == Some(generation) &&
                        self.endpoint(Some(generation)).is_some_and(|current| Arc::ptr_eq(&current, &endpoint))
                }
                _ => false,
            }
        };
        if !same_owner() { return Err(StatusCode::CONFLICT); }
        let _lease = endpoint.admit_read().ok_or(StatusCode::CONFLICT)?;
        let mut request = self.client.get(format!("http://127.0.0.1:{}/api/mcp", endpoint.port))
            .basic_auth(endpoint.auth_username(), Some(&endpoint.password))
            .timeout(Duration::from_secs(75));
        if let Some(directory) = location.directory.as_deref() {
            request = request.query(&[("location[directory]", directory)]);
        }
        let mut response = request.send().await.map_err(|_| StatusCode::BAD_GATEWAY)?;
        if !response.status().is_success() { return Err(response.status()); }
        let mut body = Vec::new();
        while let Some(chunk) = response.chunk().await.map_err(|_| StatusCode::BAD_GATEWAY)? {
            if body.len() + chunk.len() > MAX_STATUS_BYTES { return Err(StatusCode::BAD_GATEWAY); }
            body.extend_from_slice(&chunk);
        }
        if !same_owner() { return Err(StatusCode::CONFLICT); }
        serde_json::from_slice::<NativeInventory>(&body).map(|inventory| inventory.data)
            .map_err(|_| StatusCode::BAD_GATEWAY)
    }
}
