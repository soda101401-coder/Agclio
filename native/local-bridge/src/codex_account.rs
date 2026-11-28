use crate::{legacy_go::LegacyGo, loopback_proxy};
use axum::{
    body::to_bytes,
    extract::{Request, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};
use reqwest::Url;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::time::Duration;

const REQUEST_LIMIT: usize = 16 * 1024;
const REPLY_LIMIT: usize = 64 * 1024;
const LOGIN_TIMEOUT: Duration = Duration::from_secs(125);

#[derive(Deserialize, Serialize)]
#[serde(tag = "method", content = "params")]
enum AccountOperation {
    #[serde(rename = "account/login/start")]
    Start { r#type: SignInMethod },
    #[serde(rename = "account/login/cancel")]
    Cancel {
        #[serde(rename = "loginId")]
        login_id: String,
    },
    #[serde(rename = "account/logout")]
    Logout {},
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
enum SignInMethod {
    Chatgpt,
    ChatgptDeviceCode,
}

fn error(status: StatusCode, message: &str) -> Response {
    (status, Json(json!({"success": false, "error": message}))).into_response()
}

fn sign_in_url(value: &Value) -> bool {
    ["verificationUrl", "authUrl"]
        .iter()
        .filter_map(|key| value[key].as_str())
        .find(|value| !value.trim().is_empty())
        .and_then(|value| Url::parse(value).ok())
        .is_some_and(|url| url.scheme() == "https" && url.host().is_some())
}

pub(crate) async fn rpc(State(go): State<LegacyGo>, request: Request) -> Response {
    let Ok(bytes) = to_bytes(request.into_body(), REQUEST_LIMIT).await else {
        return error(StatusCode::BAD_REQUEST, "Invalid Codex account request");
    };
    let Ok(operation) = serde_json::from_slice::<AccountOperation>(&bytes) else {
        return error(
            StatusCode::BAD_REQUEST,
            "Unsupported Codex account operation",
        );
    };
    if let AccountOperation::Cancel { login_id } = &operation {
        if login_id.trim().is_empty() || login_id.len() > 512 {
            return error(StatusCode::BAD_REQUEST, "Invalid Codex login identifier");
        }
    }
    let Ok(_guard) = go.login.try_lock() else {
        return error(
            StatusCode::CONFLICT,
            "A Codex account operation is in progress",
        );
    };
    let Ok(body) = serde_json::to_vec(&operation) else {
        return error(StatusCode::BAD_REQUEST, "Invalid Codex account request");
    };

    let sent = go
        .authorize(go.client.post(go.url("/api/codex/rpc")))
        .header("Content-Type", "application/json")
        .timeout(LOGIN_TIMEOUT)
        .body(body)
        .send()
        .await;
    let Ok(mut reply) = sent else {
        return (StatusCode::BAD_GATEWAY, Json(json!({
            "success": false, "error": "Codex account transport did not answer", "codex_unavailable": true
        }))).into_response();
    };
    if !reply.status().is_success() {
        return loopback_proxy::stream_response(reply);
    }

    let mut data = Vec::new();
    loop {
        match reply.chunk().await {
            Ok(Some(chunk)) if chunk.len() <= REPLY_LIMIT - data.len() => {
                data.extend_from_slice(&chunk)
            }
            Ok(None) => break,
            _ => return error(StatusCode::BAD_GATEWAY, "Invalid Codex account response"),
        }
    }
    let Ok(envelope) = serde_json::from_slice::<Value>(&data) else {
        return error(StatusCode::BAD_GATEWAY, "Invalid Codex account response");
    };
    match envelope["success"].as_bool() {
        Some(false) => {}
        Some(true) => {
            if matches!(operation, AccountOperation::Start { .. }) {
                let result = &envelope["result"];
                if !result["loginId"]
                    .as_str()
                    .is_some_and(|id| !id.trim().is_empty())
                    || !sign_in_url(result)
                {
                    return error(
                        StatusCode::BAD_GATEWAY,
                        "Codex did not return a complete sign-in link",
                    );
                }
            }
        }
        None => return error(StatusCode::BAD_GATEWAY, "Invalid Codex account response"),
    }
    Json(envelope).into_response()
}
