//! Fast, read-only login state summary across all 4 supported CLIs (AGY, Claude, Codex, OpenCode).
//! Reads directly from the shared host HOME credential files without spawning any CLI or returning tokens.
use axum::{extract::State, routing::{get, post}, Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    fs::File,
    io::Read,
    path::{Path, PathBuf},
    time::Duration,
};
use url::Url;

const MAX_CRED_BYTES: u64 = 1024 * 1024;

#[derive(Clone)]
struct SummaryState {
    home_dir: PathBuf,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CliAuthEntry {
    pub logged_in: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub account: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub auth_method: Option<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub providers: Vec<String>,
    pub source_present: bool,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct AuthSummaryResponse {
    pub success: bool,
    pub agy: CliAuthEntry,
    pub claude: CliAuthEntry,
    pub codex: CliAuthEntry,
    pub opencode: CliAuthEntry,
}

fn read_json(path: &Path) -> Option<Value> {
    let file = File::open(path).ok()?;
    let meta = file.metadata().ok()?;
    if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_CRED_BYTES {
        return None;
    }
    let mut bytes = Vec::new();
    file.take(MAX_CRED_BYTES + 1).read_to_end(&mut bytes).ok()?;
    if bytes.len() as u64 > MAX_CRED_BYTES {
        return None;
    }
    serde_json::from_slice(&bytes).ok()
}

fn non_empty_str(value: Option<&Value>) -> Option<String> {
    value
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

fn inspect_agy(home: &Path) -> CliAuthEntry {
    let path = home.join(".gemini/jetski-standalone-oauth-token");
    let Some(v) = read_json(&path) else {
        return CliAuthEntry {
            logged_in: false,
            account: None,
            auth_method: None,
            providers: Vec::new(),
            source_present: path.is_file(),
        };
    };
    let token = v.get("token");
    let has_token = non_empty_str(token.and_then(|t| t.get("refresh_token"))).is_some()
        || non_empty_str(token.and_then(|t| t.get("access_token"))).is_some()
        || non_empty_str(v.get("refresh_token")).is_some()
        || non_empty_str(v.get("access_token")).is_some();
    CliAuthEntry {
        logged_in: has_token,
        account: non_empty_str(v.get("id_token_email")),
        auth_method: non_empty_str(v.get("auth_method")),
        providers: Vec::new(),
        source_present: true,
    }
}

fn inspect_claude(home: &Path) -> CliAuthEntry {
    let primary = home.join(".claude/.credentials.json");
    let fallback = home.join(".claude/credentials.json");
    let cred_path = if primary.is_file() { &primary } else { &fallback };
    let cred = read_json(cred_path);
    let claude_json = read_json(&home.join(".claude.json"));

    let oauth = cred.as_ref().and_then(|v| v.get("claudeAiOauth"));
    let has_oauth = non_empty_str(oauth.and_then(|o| o.get("accessToken"))).is_some()
        || non_empty_str(oauth.and_then(|o| o.get("refreshToken"))).is_some()
        || non_empty_str(cred.as_ref().and_then(|v| v.get("accessToken"))).is_some();

    let account = non_empty_str(
        claude_json
            .as_ref()
            .and_then(|v| v.get("oauthAccount"))
            .and_then(|a| a.get("emailAddress")),
    );
    let auth_method = if has_oauth {
        Some("oauth".to_owned())
    } else if std::env::var("ANTHROPIC_API_KEY")
        .ok()
        .is_some_and(|v| !v.trim().is_empty())
    {
        Some("api_key".to_owned())
    } else {
        None
    };

    CliAuthEntry {
        logged_in: has_oauth || auth_method.is_some(),
        account,
        auth_method,
        providers: Vec::new(),
        source_present: cred_path.is_file() || home.join(".claude.json").is_file(),
    }
}

fn inspect_codex(home: &Path) -> CliAuthEntry {
    let path = home.join(".codex/auth.json");
    let Some(v) = read_json(&path) else {
        return CliAuthEntry {
            logged_in: false,
            account: None,
            auth_method: None,
            providers: Vec::new(),
            source_present: path.is_file(),
        };
    };
    let tokens = v.get("tokens");
    let has_tokens = non_empty_str(tokens.and_then(|t| t.get("access_token"))).is_some()
        || non_empty_str(tokens.and_then(|t| t.get("refresh_token"))).is_some()
        || non_empty_str(v.get("access_token")).is_some();
    let has_api_key = non_empty_str(v.get("OPENAI_API_KEY")).is_some();
    let auth_method = non_empty_str(v.get("auth_mode")).or_else(|| {
        if has_tokens {
            Some("oauth".to_owned())
        } else if has_api_key {
            Some("api_key".to_owned())
        } else {
            None
        }
    });
    let account = non_empty_str(tokens.and_then(|t| t.get("account_id")))
        .or_else(|| non_empty_str(v.get("email")));
    CliAuthEntry {
        logged_in: has_tokens || has_api_key,
        account,
        auth_method,
        providers: Vec::new(),
        source_present: true,
    }
}

fn inspect_opencode(home: &Path) -> CliAuthEntry {
    let path = home.join(".local/share/opencode/auth.json");
    let Some(v) = read_json(&path) else {
        return CliAuthEntry {
            logged_in: false,
            account: None,
            auth_method: None,
            providers: Vec::new(),
            source_present: path.is_file(),
        };
    };
    let mut providers: Vec<String> = v
        .as_object()
        .map(|obj| {
            obj.iter()
                .filter(|(_, val)| !val.is_null() && val.as_object().is_none_or(|m| !m.is_empty()))
                .map(|(k, _)| k.clone())
                .collect()
        })
        .unwrap_or_default();
    providers.sort();
    let logged_in = !providers.is_empty();
    CliAuthEntry {
        logged_in,
        account: None,
        auth_method: if logged_in { Some("providers".to_owned()) } else { None },
        providers,
        source_present: true,
    }
}

pub(crate) fn summarize(home_dir: &Path) -> AuthSummaryResponse {
    AuthSummaryResponse {
        success: true,
        agy: inspect_agy(home_dir),
        claude: inspect_claude(home_dir),
        codex: inspect_codex(home_dir),
        opencode: inspect_opencode(home_dir),
    }
}

async fn handle_summary(State(state): State<SummaryState>) -> Json<AuthSummaryResponse> {
    let home = state.home_dir.clone();
    let summary = tokio::task::spawn_blocking(move || summarize(&home))
        .await
        .unwrap_or_else(|_| AuthSummaryResponse {
            success: false,
            agy: CliAuthEntry { logged_in: false, account: None, auth_method: None, providers: Vec::new(), source_present: false },
            claude: CliAuthEntry { logged_in: false, account: None, auth_method: None, providers: Vec::new(), source_present: false },
            codex: CliAuthEntry { logged_in: false, account: None, auth_method: None, providers: Vec::new(), source_present: false },
            opencode: CliAuthEntry { logged_in: false, account: None, auth_method: None, providers: Vec::new(), source_present: false },
        });
    Json(summary)
}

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
    if parsed.port().is_none() {
        return Err("Callback URL must include a port".to_owned());
    }
    let _ = parsed.set_host(Some("127.0.0.1"));
    Ok(parsed)
}

async fn handle_forward_callback(Json(body): Json<ForwardCallbackRequest>) -> Json<Value> {
    let target = match validate_loopback_callback(&body.url) {
        Ok(url) => url,
        Err(err) => return Json(json!({ "success": false, "error": err })),
    };
    let client = match reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(15))
        .build()
    {
        Ok(c) => c,
        Err(err) => return Json(json!({ "success": false, "error": format!("HTTP client error: {err}") })),
    };
    match client.get(target).send().await {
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

pub(crate) fn routes<S>(home_dir: PathBuf) -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    Router::new()
        .route("/api/auth/summary", get(handle_summary))
        .route("/api/auth/forward-callback", post(handle_forward_callback))
        .with_state(SummaryState { home_dir })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn summarizes_all_four_clis_without_leaking_tokens() {
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path();
        fs::create_dir_all(home.join(".gemini")).unwrap();
        fs::write(
            home.join(".gemini/jetski-standalone-oauth-token"),
            r#"{"id_token_email":"u@example.com","auth_method":"oauth","token":{"refresh_token":"secret-agy"}}"#,
        ).unwrap();
        fs::create_dir_all(home.join(".claude")).unwrap();
        fs::write(
            home.join(".claude/.credentials.json"),
            r#"{"claudeAiOauth":{"accessToken":"secret-claude"}}"#,
        ).unwrap();
        fs::write(
            home.join(".claude.json"),
            r#"{"oauthAccount":{"emailAddress":"c@example.com"}}"#,
        ).unwrap();
        fs::create_dir_all(home.join(".codex")).unwrap();
        fs::write(
            home.join(".codex/auth.json"),
            r#"{"auth_mode":"chatgpt","tokens":{"access_token":"secret-codex","account_id":"acct_1"}}"#,
        ).unwrap();
        fs::create_dir_all(home.join(".local/share/opencode")).unwrap();
        fs::write(
            home.join(".local/share/opencode/auth.json"),
            r#"{"anthropic":{"key":"secret-oc"},"openai":{"key":"secret-oc2"}}"#,
        ).unwrap();

        let summary = summarize(home);
        let serialized = serde_json::to_string(&summary).unwrap();
        assert!(summary.agy.logged_in && summary.agy.account.as_deref() == Some("u@example.com"));
        assert!(summary.claude.logged_in && summary.claude.account.as_deref() == Some("c@example.com"));
        assert!(summary.codex.logged_in && summary.codex.auth_method.as_deref() == Some("chatgpt"));
        assert!(summary.opencode.logged_in && summary.opencode.providers == vec!["anthropic", "openai"]);
        assert!(!serialized.contains("secret-"));
    }

    #[test]
    fn validates_only_loopback_callback_urls() {
        let ok = validate_loopback_callback("http://localhost:54321/oauth2callback?code=abc").unwrap();
        assert_eq!(ok.host_str(), Some("127.0.0.1"));
        assert_eq!(ok.port(), Some(54321));
        assert!(validate_loopback_callback("https://example.com:443/cb").is_err());
        assert!(validate_loopback_callback("http://192.168.1.2:8080/cb").is_err());
        assert!(validate_loopback_callback("http://localhost/no-port").is_err());
    }
}
