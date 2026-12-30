//! Android App-private transport for the native statistics ledger. The general
//! bridge credential alone is not authority to read or mutate device statistics.
use super::{
    period_projection,
    period_store::{self, PreviousConsent, PrivacyChange},
};
use crate::{session_runtime::host_requests::HostRequests, session_runtime::types::now_ms};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::post,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{io, path::PathBuf};

#[derive(Clone)]
struct UsageStatsState {
    root: PathBuf,
    host: Option<HostRequests>,
    pricing: Option<crate::services::pricing_catalog::PricingService>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct UsageRequest {
    profile: String,
    command: Command,
}

#[derive(Deserialize)]
#[serde(
    tag = "operation",
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
enum Command {
    Status,
    Seed {
        collection_started_at_ms: Option<i64>,
    },
    Enable {
        expected_generation: u64,
    },
    Disable {
        expected_generation: u64,
    },
    Clear {
        expected_generation: u64,
    },
    RetryClearCleanup,
    Period {
        boundaries_ms: Vec<i64>,
        selection: Option<period_projection::Selection>,
    },
    LegacyHistory {
        first_day: String,
        last_day: String,
        offset: usize,
    },
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    no_backup: PathBuf,
    host: HostRequests,
) -> Router<S> {
    routes_with_host(no_backup, Some(host), None)
}

pub(crate) fn routes_with_pricing<S: Clone + Send + Sync + 'static>(
    no_backup: PathBuf,
    host: HostRequests,
    pricing: crate::services::pricing_catalog::PricingService,
) -> Router<S> {
    routes_with_host(no_backup, Some(host), Some(pricing))
}

pub(crate) fn routes_local<S: Clone + Send + Sync + 'static>(root: PathBuf) -> Router<S> {
    routes_with_host(root, None, None)
}

pub(crate) fn routes_local_with_pricing<S: Clone + Send + Sync + 'static>(
    root: PathBuf,
    pricing: crate::services::pricing_catalog::PricingService,
) -> Router<S> {
    routes_with_host(root, None, Some(pricing))
}

fn routes_with_host<S: Clone + Send + Sync + 'static>(
    root: PathBuf,
    host: Option<HostRequests>,
    pricing: Option<crate::services::pricing_catalog::PricingService>,
) -> Router<S> {
    Router::new()
        .route("/api/local/usage/statistics", post(handle))
        .layer(DefaultBodyLimit::max(16 * 1024))
        .with_state(UsageStatsState {
            root,
            host,
            pricing,
        })
}

fn error(status: StatusCode, key: &str) -> Response {
    (status, Json(json!({"success": false, "error": key}))).into_response()
}

async fn handle(
    State(state): State<UsageStatsState>,
    headers: HeaderMap,
    Json(req): Json<UsageRequest>,
) -> Response {
    if let Some(host) = &state.host {
        if !host.has_android_binding() || !host.authorized(&headers) {
            return error(
                StatusCode::FORBIDDEN,
                "Android host permission required for usage statistics",
            );
        }
    }
    let Ok(profile) = crate::services::storage::resolve_profile(&headers) else {
        return error(StatusCode::BAD_REQUEST, "Invalid usage profile");
    };
    if req.profile != profile
        || state
            .host
            .as_ref()
            .and_then(|host| host.current_binding())
            .is_some_and(|b| b.profile != profile)
    {
        return error(
            StatusCode::CONFLICT,
            "Android usage profile changed; refresh and retry",
        );
    }
    let pricing = state.pricing.as_ref().map(|p| {
        p.spawn_background_refresh();
        p.pricing_snapshot()
    });
    match tokio::task::spawn_blocking(move || run(state.root, profile, req.command, pricing)).await {
        Ok(Ok(body)) => Json(body).into_response(),
        Ok(Err(e)) if e.kind() == io::ErrorKind::WouldBlock => error(
            StatusCode::CONFLICT,
            "Usage consent changed; refresh and retry",
        ),
        Ok(Err(e)) if e.kind() == io::ErrorKind::InvalidInput => {
            error(StatusCode::BAD_REQUEST, "Invalid usage statistics request")
        }
        _ => error(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Usage statistics are temporarily unavailable",
        ),
    }
}

fn change(path: &std::path::Path, expected: u64, next: PrivacyChange) -> io::Result<Value> {
    let receipt = period_store::change_privacy(path, expected, next, now_ms())?;
    Ok(json!({"success":true,"receipt":receipt}))
}

fn valid_day(day: &str) -> bool {
    day.len() == 10 && chrono::NaiveDate::parse_from_str(day, "%Y-%m-%d").is_ok()
}

fn run(
    no_backup: PathBuf,
    profile: String,
    command: Command,
    pricing: Option<crate::services::pricing_catalog::ModelPricingSnapshot>,
) -> io::Result<Value> {
    match command {
        Command::Status => Ok(
            json!({"success":true,"privacy":period_store::privacy(&no_backup)?,
            "legacyAvailable":period_store::legacy_history_available(&no_backup)?}),
        ),
        Command::Seed {
            collection_started_at_ms,
        } => {
            let privacy = period_store::migrate_consent(
                &no_backup,
                PreviousConsent {
                    collection_started_at_ms,
                },
                now_ms(),
            )?;
            Ok(json!({"success":true,"privacy":privacy}))
        }
        Command::Enable {
            expected_generation,
        } => change(&no_backup, expected_generation, PrivacyChange::Enable),
        Command::Disable {
            expected_generation,
        } => change(&no_backup, expected_generation, PrivacyChange::Disable),
        Command::Clear {
            expected_generation,
        } => change(&no_backup, expected_generation, PrivacyChange::Clear),
        Command::RetryClearCleanup => {
            period_store::retry_clear_cleanup(&no_backup)?;
            Ok(json!({"success":true}))
        }
        Command::Period {
            boundaries_ms,
            selection,
        } => {
            let pricing_ref = pricing.as_ref().filter(|p| !p.is_empty());
            Ok(json!({"success":true,
                "summary":period_projection::query_selected_with_pricing(&no_backup, &profile, boundaries_ms, selection, pricing_ref)?
            }))
        }
        Command::LegacyHistory {
            first_day,
            last_day,
            offset,
        } => {
            const LIMIT: usize = 64;
            if !valid_day(&first_day) || !valid_day(&last_day) || first_day > last_day {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "invalid legacy usage day bounds",
                ));
            }
            let all = period_store::legacy_history(&no_backup)?;
            let mut buckets = all
                .into_iter()
                .filter(|b| b.day() >= first_day.as_str() && b.day() <= last_day.as_str())
                .skip(offset)
                .take(LIMIT + 1)
                .collect::<Vec<_>>();
            let next_offset = (buckets.len() > LIMIT).then(|| offset.saturating_add(LIMIT));
            buckets.truncate(LIMIT);
            if let Some(catalog) = pricing.as_ref().filter(|p| !p.is_empty()) {
                for bucket in &mut buckets {
                    bucket.apply_pricing(catalog);
                }
            }
            Ok(
                json!({"success":true,"legacy":{"scope":"previous-device","buckets":buckets,"nextOffset":next_offset}}),
            )
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    async fn send(service: Router, token: Option<&str>, body: &str) -> (u16, Value) {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let serve = tokio::spawn(async move { axum::serve(listener, service).await.unwrap() });
        let mut client = tokio::net::TcpStream::connect(addr).await.unwrap();
        let auth = token
            .map(|t| format!("x-agclio-host-control: {t}\r\n"))
            .unwrap_or_default();
        let req = format!(
            "POST /api/local/usage/statistics HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n{auth}\r\n{body}",
            body.len()
        );
        client.write_all(req.as_bytes()).await.unwrap();
        let mut bytes = Vec::new();
        client.read_to_end(&mut bytes).await.unwrap();
        serve.abort();
        let text = String::from_utf8(bytes).unwrap();
        let (headers, payload) = text.split_once("\r\n\r\n").unwrap();
        let status = headers.split_whitespace().nth(1).unwrap().parse().unwrap();
        (status, serde_json::from_str(payload).unwrap_or(Value::Null))
    }

    #[tokio::test]
    async fn android_host_control_is_required_and_malformed_requests_fail_closed() {
        let tmp = tempfile::tempdir().unwrap();
        let secret = "ab".repeat(32);
        let state = HostRequests::new_android(secret.clone(), "cd".repeat(16)).unwrap();
        let service = routes::<()>(tmp.path().to_owned(), state);
        let request = r#"{"profile":"default","command":{"operation":"status"}}"#;
        assert_eq!(send(service.clone(), None, request).await.0, 403);
        assert_eq!(
            send(
                service.clone(),
                Some(&secret),
                r#"{"profile":"other","command":{"operation":"status"}}"#
            )
            .await
            .0,
            409
        );
        let (status, value) = send(service.clone(), Some(&secret), request).await;
        assert_eq!(status, 200);
        assert_eq!(value["privacy"]["consent"]["generation"], 0);
        let seed =
            r#"{"profile":"default","command":{"operation":"seed","collectionStartedAtMs":1}}"#;
        assert_eq!(
            send(service.clone(), Some(&secret), seed).await.1["privacy"]["consent"]["generation"],
            1
        );
        assert_eq!(
            send(
                service.clone(),
                Some(&secret),
                r#"{"profile":"default","command":{"operation":"disable","expectedGeneration":0}}"#
            )
            .await
            .0,
            409
        );
        assert_eq!(send(service,Some(&secret),r#"{"profile":"default","command":{"operation":"enable","expectedGeneration":1,"fakePath":"/tmp/statistics"}}"#).await.0,422);
    }

    #[tokio::test]
    async fn ordinary_nonandroid_host_control_token_is_not_device_stats_authority() {
        let tmp = tempfile::tempdir().unwrap();
        let secret = "ab".repeat(32);
        let state = HostRequests::new(secret.clone()).unwrap();
        let service = routes::<()>(tmp.path().to_owned(), state);
        let body = r#"{"profile":"default","command":{"operation":"status"}}"#;
        assert_eq!(send(service, Some(&secret), body).await.0, 403);
    }

    #[tokio::test]
    async fn local_nonandroid_host_reuses_statistics_route_with_profile_guards() {
        let tmp = tempfile::tempdir().unwrap();
        let service = routes_local::<()>(tmp.path().to_owned());
        let request = r#"{"profile":"default","command":{"operation":"status"}}"#;
        let (status, value) = send(service.clone(), None, request).await;
        assert_eq!(status, 200);
        assert_eq!(value["privacy"]["consent"]["generation"], 0);
        assert_eq!(
            send(
                service.clone(),
                None,
                r#"{"profile":"other","command":{"operation":"status"}}"#
            )
            .await
            .0,
            409
        );
        assert_eq!(
            send(
                service,
                None,
                r#"{"profile":"default","command":{"operation":"enable","expectedGeneration":0,"fakePath":"/tmp/statistics"}}"#
            )
            .await
            .0,
            422
        );
    }

    #[test]
    fn legacy_history_applies_pricing_when_bucket_cost_missing() {
        use crate::services::pricing_catalog::{ModelPricingSnapshot, ModelTokenRates};
        use std::collections::BTreeMap;

        let dir = tempfile::tempdir().unwrap();
        let legacy = json!({
            "version": 2,
            "buckets": [
                {"d":"2026-04-01","h":10,"e":"claude","m":"claude-sonnet-4-5","i":1000000,"o":1000000,"r":0,"cr":0,"cw":0,"n":1,"c":0.0},
                {"d":"2026-04-01","h":11,"e":"claude","m":"claude-sonnet-4-5","i":1000000,"o":0,"r":0,"cr":0,"cw":0,"n":1,"c":9.99}
            ]
        });
        std::fs::write(
            dir.path().join("token_usage_stats_v2.json"),
            serde_json::to_vec(&legacy).unwrap(),
        )
        .unwrap();

        let mut bare = BTreeMap::new();
        bare.insert(
            "claude-sonnet-4-5".to_string(),
            ModelTokenRates {
                input_per_million: 3.0,
                output_per_million: 15.0,
                cache_read_per_million: None,
                cache_write_per_million: None,
                reasoning_per_million: None,
                context_window: None,
            },
        );
        let pricing = ModelPricingSnapshot {
            scoped_rates: BTreeMap::new(),
            bare_rates: bare,
            updated_at_ms: 1,
            source: "test".to_string(),
            etag: None,
        };

        let res = run(
            dir.path().to_path_buf(),
            "p1".to_string(),
            Command::LegacyHistory {
                first_day: "2026-04-01".to_string(),
                last_day: "2026-04-01".to_string(),
                offset: 0,
            },
            Some(pricing),
        )
        .unwrap();
        let buckets = res["legacy"]["buckets"].as_array().unwrap();
        assert_eq!(buckets.len(), 2);
        assert!((buckets[0]["c"].as_f64().unwrap() - 18.0).abs() < 1e-6);
        assert!((buckets[1]["c"].as_f64().unwrap() - 9.99).abs() < 1e-6);
    }
}
