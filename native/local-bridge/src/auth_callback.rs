//! Forward the login callback to the CLI's existing loopback listener.
use axum::{routing::post, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use std::time::Duration;
use url::Url;

#[derive(Deserialize)]
struct ForwardCallbackRequest {
    url: String,
}

fn validate_loopback_callback(raw: &str) -> Result<Url, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Missing callback URL".to_owned());
    }
    let mut parsed = Url::parse(trimmed).map_err(|_| "Invalid callback URL".to_owned())?;
    if parsed.scheme() != "http" {
        return Err("Callback URL must use http://".to_owned());
    }
    let host = parsed.host_str().unwrap_or("");
    if !matches!(host, "localhost" | "127.0.0.1" | "::1" | "[::1]") {
        return Err("Callback URL must target localhost/127.0.0.1".to_owned());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("Callback URL must not include credentials".to_owned());
    }
    let Some(port) = parsed.port().filter(|&p| p > 0) else {
        return Err("Callback URL must include a valid port".to_owned());
    };
    if std::env::var("PORT")
        .ok()
        .and_then(|v| v.trim().parse::<u16>().ok())
        .is_some_and(|bridge_port| bridge_port == port)
    {
        return Err("Callback URL cannot target the local bridge port".to_owned());
    }
    let _ = parsed.set_host(Some("127.0.0.1"));
    Ok(parsed)
}

async fn handle_forward_callback(Json(body): Json<ForwardCallbackRequest>) -> Json<Value> {
    let target = match validate_loopback_callback(&body.url) {
        Ok(url) => url,
        Err(err) => return Json(json!({ "success": false, "error": err })),
    };
    let client = match crate::loopback_proxy::loopback_client() {
        Ok(c) => c,
        Err(err) => return Json(json!({ "success": false, "error": format!("HTTP client error: {err}") })),
    };
    match client.get(target).timeout(Duration::from_secs(15)).send().await {
        Ok(resp) => {
            let status = resp.status().as_u16();
            if resp.status().is_success() || resp.status().is_redirection() {
                Json(json!({ "success": true, "status": status, "message": "Sign-in forwarded" }))
            } else {
                Json(json!({ "success": false, "status": status, "error": format!("Callback endpoint returned HTTP {status}") }))
            }
        }
        Err(err) => Json(json!({ "success": false, "error": format!("Failed to reach local callback: {err}") })),
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new().route("/api/auth/forward-callback", post(handle_forward_callback))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_only_loopback_callback_urls() {
        let ok = validate_loopback_callback("http://localhost:54321/oauth2callback?code=abc").unwrap();
        assert_eq!(ok.host_str(), Some("127.0.0.1"));
        assert_eq!(ok.port(), Some(54321));
        assert!(validate_loopback_callback("https://example.com:443/cb").is_err());
        assert!(validate_loopback_callback("http://192.168.1.2:8080/cb").is_err());
        assert!(validate_loopback_callback("http://localhost/no-port").is_err());
        assert!(validate_loopback_callback("http://localhost:0/cb").is_err());
        assert!(validate_loopback_callback("http://user:pass@localhost:54321/cb").is_err());
    }
}
