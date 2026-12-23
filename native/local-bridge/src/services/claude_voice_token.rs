//! Scoped read of the existing Claude Code sign-in used by native voice.

use super::{
    fs_stream::open_regular,
    storage::{reply_err, resolve_profile},
};
use axum::{extract::State, http::HeaderMap, response::{IntoResponse, Response}, routing::get, Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{fmt, io::{self, Read}, path::{Path, PathBuf}};

const EXPIRY_REFRESH_BUFFER_MS: i64 = 120_000;

#[derive(Clone)]
struct VoiceStore {
    home: PathBuf,
    managed_profiles: bool,
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(home: PathBuf, managed_profiles: bool) -> Router<S> {
    Router::new()
        .route("/api/v2/claude/voice-token", get(get_claude_voice_token))
        .with_state(VoiceStore { home, managed_profiles })
}

#[derive(Deserialize)]
struct ClaudeCredentialsFile {
    #[serde(default, rename = "claudeAiOauth")]
    claude_ai_oauth: Option<ClaudeOAuthBlock>,
}

#[derive(Deserialize)]
struct ClaudeOAuthBlock {
    #[serde(default, rename = "accessToken")]
    access_token: Option<String>,
    #[serde(default, rename = "expiresAt")]
    expires_at: Option<i64>,
    #[serde(default, rename = "subscriptionType")]
    subscription_type: Option<String>,
}

#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct ClaudeVoiceTokenStatusDto {
    pub available: bool,
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub access_token: Option<String>,
    #[serde(default)]
    pub expires_at_ms: Option<i64>,
    #[serde(default)]
    pub needs_refresh: bool,
    #[serde(default)]
    pub subscription_type: Option<String>,
}

impl fmt::Debug for ClaudeVoiceTokenStatusDto {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ClaudeVoiceTokenStatusDto")
            .field("available", &self.available)
            .field("status", &self.status)
            .field(
                "access_token",
                &self.access_token.as_ref().map(|_| "<redacted>"),
            )
            .field("expires_at_ms", &self.expires_at_ms)
            .field("needs_refresh", &self.needs_refresh)
            .field("subscription_type", &self.subscription_type)
            .finish()
    }
}

fn read_claude_voice_token_at(home: &Path, path: &Path, current_ms: i64) -> ClaudeVoiceTokenStatusDto {
    let raw = match open_regular(home, path).and_then(|mut file| {
        let mut bytes = Vec::new();
        file.read_to_end(&mut bytes)?;
        Ok(bytes)
    }) {
        Ok(b) => b,
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            return ClaudeVoiceTokenStatusDto {
                available: false,
                status: "missing_credentials".to_owned(),
                access_token: None,
                expires_at_ms: None,
                needs_refresh: false,
                subscription_type: None,
            };
        }
        Err(_) => {
            return ClaudeVoiceTokenStatusDto {
                available: false,
                status: "read_error".to_owned(),
                access_token: None,
                expires_at_ms: None,
                needs_refresh: false,
                subscription_type: None,
            };
        }
    };

    let parsed: ClaudeCredentialsFile = match serde_json::from_slice(&raw) {
        Ok(p) => p,
        Err(_) => {
            return ClaudeVoiceTokenStatusDto {
                available: false,
                status: "corrupt_credentials".to_owned(),
                access_token: None,
                expires_at_ms: None,
                needs_refresh: false,
                subscription_type: None,
            };
        }
    };

    let Some(oauth) = parsed.claude_ai_oauth else {
        return ClaudeVoiceTokenStatusDto {
            available: false,
            status: "missing_oauth".to_owned(),
            access_token: None,
            expires_at_ms: None,
            needs_refresh: false,
            subscription_type: None,
        };
    };

    let token = oauth
        .access_token
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let Some(access_token) = token else {
        return ClaudeVoiceTokenStatusDto {
            available: false,
            status: "missing_token".to_owned(),
            access_token: None,
            expires_at_ms: oauth.expires_at,
            needs_refresh: false,
            subscription_type: oauth.subscription_type,
        };
    };

    let expires_at = oauth.expires_at;
    let is_expired = expires_at.is_some_and(|exp| current_ms >= exp);
    let needs_refresh =
        expires_at.is_some_and(|exp| current_ms + EXPIRY_REFRESH_BUFFER_MS >= exp);

    if is_expired {
        return ClaudeVoiceTokenStatusDto {
            available: false,
            status: "expired".to_owned(),
            access_token: None,
            expires_at_ms: expires_at,
            needs_refresh: true,
            subscription_type: oauth.subscription_type,
        };
    }

    ClaudeVoiceTokenStatusDto {
        available: true,
        status: if needs_refresh {
            "expiring_soon".to_owned()
        } else {
            "valid".to_owned()
        },
        access_token: Some(access_token),
        expires_at_ms: expires_at,
        needs_refresh,
        subscription_type: oauth.subscription_type,
    }
}

async fn get_claude_voice_token(State(state): State<VoiceStore>, headers: HeaderMap) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(profile) => profile,
        Err(error) => return reply_err(error),
    };
    let config = if state.managed_profiles {
        state.home.join("agent-data/profiles").join(profile).join("claude")
    } else if profile == "default" {
        state.home.join(".claude")
    } else {
        return reply_err(io::Error::new(io::ErrorKind::InvalidInput,
            "This Claude deployment only supports its default login"));
    };
    let path = config.join(".credentials.json");
    match tokio::task::spawn_blocking(move || {
        read_claude_voice_token_at(&state.home, &path, chrono::Utc::now().timestamp_millis())
    }).await {
        Ok(token) => Json(json!({ "success": true, "token": token })).into_response(),
        Err(_) => reply_err(io::Error::other("Claude voice credentials read did not complete")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use tempfile::tempdir;

    #[test]
    fn parses_credentials_json_and_checks_expiry_and_redacts_debug() {
        let dir = tempdir().unwrap();
        let cred = dir.path().join(".credentials.json");
        fs::write(
            &cred,
            r#"{"claudeAiOauth":{"accessToken":"secret-tok-123","expiresAt":2000000,"subscriptionType":"max"}}"#,
        )
        .unwrap();

        let valid = read_claude_voice_token_at(dir.path(), &cred, 1_000_000);
        assert!(valid.available);
        assert_eq!(valid.status, "valid");
        assert!(!valid.needs_refresh);
        assert_eq!(valid.access_token.as_deref(), Some("secret-tok-123"));
        let dbg = format!("{valid:?}");
        assert!(!dbg.contains("secret-tok-123"));
        assert!(dbg.contains("<redacted>"));

        let expiring = read_claude_voice_token_at(dir.path(), &cred, 1_900_000);
        assert!(expiring.available);
        assert_eq!(expiring.status, "expiring_soon");
        assert!(expiring.needs_refresh);

        let expired = read_claude_voice_token_at(dir.path(), &cred, 2_000_001);
        assert!(!expired.available);
        assert_eq!(expired.status, "expired");
        assert!(expired.access_token.is_none());
    }
}
