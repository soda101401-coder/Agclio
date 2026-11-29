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

fn nonblank(value: &Value) -> bool {
    value.as_str().is_some_and(|text| !text.trim().is_empty())
}

fn valid_sign_in(method: &SignInMethod, result: &Value) -> bool {
    let (kind, url_key) = match method {
        SignInMethod::Chatgpt => ("chatgpt", "authUrl"),
        SignInMethod::ChatgptDeviceCode => ("chatgptDeviceCode", "verificationUrl"),
    };
    result["type"].as_str() == Some(kind)
        && nonblank(&result["loginId"])
        && (!matches!(method, SignInMethod::ChatgptDeviceCode) || nonblank(&result["userCode"]))
        && result[url_key]
            .as_str()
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
            if let AccountOperation::Start { r#type } = &operation {
                if !valid_sign_in(r#type, &envelope["result"]) {
                    return error(
                        StatusCode::BAD_GATEWAY,
                        "Codex did not return complete sign-in information",
                    );
                }
            }
        }
        None => return error(StatusCode::BAD_GATEWAY, "Invalid Codex account response"),
    }
    Json(envelope).into_response()
}
