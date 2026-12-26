//! Official Antigravity marketplaces behind the existing shared extensions endpoint.
use super::{invalid_input, now_ms, ExtensionsGatewayState};
use super::super::storage::{reply_err, resolve_profile, write_json_atomic};
use axum::{extract::{Query, State}, http::{HeaderMap, StatusCode}, response::{IntoResponse, Response}, Json};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{collections::{BTreeMap, HashSet}, fs, io, io::Read, path::Path};

const MARKETPLACE_TTL_MS: i64 = 15 * 60 * 1000;
const MAX_CATALOG_BYTES: usize = 4 * 1024 * 1024;
const CATALOG_SCHEMA: u8 = 1;

fn default_true() -> bool {
    true
}

const MARKETPLACE_SOURCES: &[(&str, &str)] = &[
    (
        "antigravity-plugins-official",
        "https://www.gstatic.com/antigravity/plugins/marketplace.json",
    ),
    (
        "antigravity-plugins-partners",
        "https://www.gstatic.com/antigravity/plugins-partners/marketplace.json",
    ),
];

// ============================================================================
// 3. Extensions / Plugins Marketplace (/api/v2/extensions/marketplace)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MarketplaceExtensionDto {
    pub id: String,
    pub name: String,
    pub source: String,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default)]
    pub author: Option<String>,
    #[serde(default)]
    pub category: Option<String>,
    #[serde(default)]
    pub homepage: Option<String>,
    #[serde(default)]
    pub logo_url: Option<String>,
    #[serde(default)]
    pub keywords: Vec<String>,
    #[serde(default)]
    pub installed: bool,
    #[serde(default)]
    pub enabled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct InstalledExtensionRecord {
    pub id: String,
    pub source: String,
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MarketplaceCacheFile {
    #[serde(default)]
    schema: u8,
    #[serde(default)]
    fetched_at_ms: i64,
    #[serde(default)]
    entries: Vec<MarketplaceExtensionDto>,
}

#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct InstalledExtensionsStore {
    #[serde(default)]
    installed: Vec<InstalledExtensionRecord>,
    #[serde(default)]
    updated_at_ms: i64,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct MarketplaceQuery {
    #[serde(default)]
    source: Option<String>,
    #[serde(default)]
    query: Option<String>,
    #[serde(default)]
    refresh: bool,
    #[serde(default)]
    cache_only: bool,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct MarketplaceMutationRequest {
    /// One of `"install"`, `"uninstall"`, `"enable"`, `"disable"`, `"sync"`.
    pub action: String,
    #[serde(default)]
    pub id: Option<String>,
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default)]
    pub installed: Option<Vec<InstalledExtensionRecord>>,
}

fn read_installed_store(path: &Path) -> io::Result<InstalledExtensionsStore> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(io::Error::other),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(InstalledExtensionsStore::default()),
        Err(err) => Err(err),
    }
}

fn read_marketplace_cache(path: &Path) -> Option<MarketplaceCacheFile> {
    let mut bytes = Vec::new();
    fs::File::open(path).ok()?.take((MAX_CATALOG_BYTES * 2 + 1) as u64)
        .read_to_end(&mut bytes).ok()?;
    if bytes.len() > MAX_CATALOG_BYTES * 2 { return None; }
    let cache: MarketplaceCacheFile = serde_json::from_slice(&bytes).ok()?;
    (cache.schema == CATALOG_SCHEMA).then_some(cache)
}

fn catalog_text(value: &Value) -> Option<&str> {
    value.as_str().map(str::trim).filter(|text| !text.is_empty())
}

fn catalog_texts(value: &Value) -> impl Iterator<Item = &str> {
    value.as_array().into_iter().flatten().filter_map(catalog_text)
}

fn parse_marketplace_payload(source: &str, raw: &Value) -> io::Result<Vec<MarketplaceExtensionDto>> {
    let items = raw["plugins"].as_array()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "official marketplace did not return a plugins array"))?;
    let mut seen = HashSet::new();
    Ok(items.iter().filter_map(|item| {
        let id = catalog_text(&item["name"])?;
        if id.len() > 128 || !id.as_bytes()[0].is_ascii_alphanumeric()
            || !id.bytes().all(|ch| ch.is_ascii_alphanumeric() || matches!(ch, b'_' | b'.' | b'-'))
            || !seen.insert(id)
        { return None; }
        let category = catalog_text(&item["category"]).map(str::to_owned).or_else(|| {
            let names: Vec<_> = catalog_texts(&item["category"]).collect();
            (!names.is_empty()).then(|| names.join(" · "))
        });
        Some(MarketplaceExtensionDto {
            id: id.to_owned(),
            name: catalog_text(&item["displayName"]).unwrap_or(id).to_owned(),
            source: source.to_owned(),
            description: catalog_text(&item["description"]).map(str::to_owned),
            version: catalog_text(&item["version"]).map(str::to_owned),
            author: catalog_text(&item["author"]).or_else(|| catalog_text(&item["author"]["name"])).map(str::to_owned),
            category,
            homepage: catalog_text(&item["homepage"]).or_else(|| catalog_text(&item["url"])).map(str::to_owned),
            logo_url: catalog_text(&item["logo"]).map(str::to_owned),
            keywords: catalog_texts(&item["keywords"]).map(str::to_owned).collect(),
            installed: false,
            enabled: false,
        })
    }).collect())
}

fn marketplace_logos(entries: &[MarketplaceExtensionDto]) -> BTreeMap<String, String> {
    let mut logos = BTreeMap::new();
    for entry in entries {
        let Some(logo) = entry.logo_url.as_ref() else { continue; };
        let abbreviated = ["-plugin", "-mcp", "-skills", "-antigravity"].into_iter()
            .fold(entry.id.as_str(), |name, suffix| name.strip_suffix(suffix).unwrap_or(name));
        for name in [entry.id.as_str(), entry.name.as_str(), abbreviated] {
            let key: String = name.to_lowercase().chars().filter(char::is_ascii_alphanumeric).collect();
            if !key.is_empty() { logos.entry(key).or_insert_with(|| logo.clone()); }
        }
    }
    logos
}

async fn fetch_marketplace_source(
    state: &ExtensionsGatewayState,
    source: &str,
    url: &str,
) -> io::Result<Vec<MarketplaceExtensionDto>> {
    let mut response = state.http.get(url).header("Accept", "application/json")
        .send().await.and_then(reqwest::Response::error_for_status).map_err(io::Error::other)?;
    let mut raw = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(io::Error::other)? {
        if raw.len() + chunk.len() > MAX_CATALOG_BYTES {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "official marketplace exceeds 4 MiB"));
        }
        raw.extend_from_slice(&chunk);
    }
    let inner = raw.strip_prefix(&[0xef, 0xbb, 0xbf]).unwrap_or(&raw);
    parse_marketplace_payload(source, &serde_json::from_slice(inner).map_err(io::Error::other)?)
}

async fn load_marketplace_source(
    state: &ExtensionsGatewayState,
    source: &str,
    url: &str,
    query: &MarketplaceQuery,
) -> io::Result<(Vec<MarketplaceExtensionDto>, bool)> {
    let cache_path = state.marketplace_cache_path(source);
    let cached = read_marketplace_cache(&cache_path);
    let now = now_ms();
    if query.cache_only {
        return Ok((cached.map(|cache| cache.entries).unwrap_or_default(), true));
    }
    if !query.refresh && cached.as_ref().is_some_and(|c| now.saturating_sub(c.fetched_at_ms) < MARKETPLACE_TTL_MS) {
        return Ok((cached.expect("fresh marketplace cache").entries, true));
    }
    match fetch_marketplace_source(state, source, url).await {
        Ok(entries) => {
            let _ = write_json_atomic(&cache_path, &MarketplaceCacheFile {
                schema: CATALOG_SCHEMA, fetched_at_ms: now_ms(), entries: entries.clone(),
            });
            Ok((entries, false))
        }
        Err(error) => cached.map(|cache| (cache.entries, true)).ok_or(error),
    }
}

pub(super) async fn get_marketplace(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Query(query): Query<MarketplaceQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let installed_store = match read_installed_store(&state.marketplace_installed_path(&profile)) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };

    let selected_source = query
        .source
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let mut all_entries = Vec::new();
    let mut successful = false;
    let mut fetch_error = None;
    let mut from_cache = true;
    let sources = MARKETPLACE_SOURCES.iter().copied()
        .filter(|(source, _)| selected_source.is_none_or(|want| want == *source));
    let results = futures_util::future::join_all(sources.map(|(source, url)| {
        load_marketplace_source(&state, source, url, &query)
    })).await;
    for result in results {
        match result {
            Ok((entries, cached)) => {
                successful = true;
                from_cache &= cached;
                all_entries.extend(entries);
            }
            Err(error) => fetch_error = Some(error),
        }
    }
    if !successful {
        if let Some(error) = fetch_error {
            return (StatusCode::BAD_GATEWAY, Json(json!({
                "success": false, "error": format!("Official marketplace unavailable: {error}"),
            }))).into_response();
        }
    }

    for entry in &mut all_entries {
        if let Some(rec) = installed_store
            .installed
            .iter()
            .find(|r| r.id == entry.id && (r.source.is_empty() || r.source == entry.source))
        {
            entry.installed = true;
            entry.enabled = rec.enabled;
        }
    }

    if let Some(needle) = query
        .query
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase)
    {
        all_entries.retain(|e| {
            e.id.to_ascii_lowercase().contains(&needle)
                || e.name.to_ascii_lowercase().contains(&needle)
                || e.description
                    .as_deref()
                    .is_some_and(|d| d.to_ascii_lowercase().contains(&needle))
                || e.keywords.iter().any(|keyword| keyword.to_ascii_lowercase().contains(&needle))
        });
    }

    let logo_map = marketplace_logos(&all_entries);
    Json(json!({
        "success": true,
        "profile": profile,
        "fromCache": from_cache,
        "logoMap": logo_map,
        "entries": all_entries,
        "installed": installed_store.installed,
    }))
    .into_response()
}

pub(super) async fn mutate_marketplace(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Json(req): Json<MarketplaceMutationRequest>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let action = req.action.trim().to_ascii_lowercase();
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    let path = state.marketplace_installed_path(&profile);
    let mut store = match read_installed_store(&path) {
        Ok(s) => s,
        Err(err) => return reply_err(err),
    };
    let ts = now_ms();

    match action.as_str() {
        "install" => {
            let id = match req.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id.to_owned(),
                None => return reply_err(invalid_input("missing extension id")),
            };
            let source = req
                .source
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or(MARKETPLACE_SOURCES[0].0)
                .to_owned();
            store.installed.retain(|r| r.id != id);
            store.installed.push(InstalledExtensionRecord {
                id,
                source,
                version: req.version,
                enabled: true,
                updated_at_ms: ts,
            });
        }
        "uninstall" | "remove" => {
            let id = match req.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id,
                None => return reply_err(invalid_input("missing extension id")),
            };
            store.installed.retain(|r| r.id != id);
        }
        "enable" | "disable" => {
            let id = match req.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(id) => id,
                None => return reply_err(invalid_input("missing extension id")),
            };
            let want_enabled = action == "enable";
            if let Some(rec) = store.installed.iter_mut().find(|r| r.id == id) {
                rec.enabled = want_enabled;
                rec.updated_at_ms = ts;
            } else {
                return (
                    StatusCode::NOT_FOUND,
                    Json(json!({ "success": false, "error": format!("extension not installed: {id}") })),
                )
                    .into_response();
            }
        }
        "sync" => {
            store.installed = req.installed.unwrap_or_default();
        }
        _ => {
            return reply_err(invalid_input(format!(
                "unsupported marketplace action: {action}"
            )))
        }
    }

    store.updated_at_ms = ts;
    if let Err(err) = write_json_atomic(&path, &store) {
        return reply_err(err);
    }
    Json(json!({
        "success": true,
        "profile": profile,
        "installed": store.installed,
        "updatedAtMs": store.updated_at_ms,
    }))
    .into_response()
}


#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, atomic::{AtomicUsize, Ordering}};

    #[test]
    fn marketplace_keeps_official_ids_fields_order_and_logo_aliases() {
        let source = MARKETPLACE_SOURCES[0].0;
        let entries = parse_marketplace_payload(source, &json!({"plugins": [
            {"name":"gcalendar-plugin","id":"not-native","displayName":"Google Calendar",
              "author":{"name":" Google LLC "},"logo":"https://example.test/calendar.svg",
              "category":["Productivity", " Calendar "],"keywords":["calendar",3," "],
              "description":" Calendar integration ","version":"1.0.0"},
            {"name":"../bad"}, {"name":"gcalendar-plugin","displayName":"Duplicate"},
            {"name":"search","author":"Partner"}
        ]})).unwrap();
        assert_eq!(entries.len(), 2);
        let item = &entries[0];
        assert_eq!(item.id, "gcalendar-plugin");
        assert_eq!(item.name, "Google Calendar");
        assert_eq!(item.author.as_deref(), Some("Google LLC"));
        assert_eq!(item.keywords, ["calendar"]);
        assert_eq!(item.category.as_deref(), Some("Productivity · Calendar"));
        assert_eq!(entries[1].name, "search");
        assert_eq!(entries[1].author.as_deref(), Some("Partner"));
        assert_eq!(marketplace_logos(&entries).keys().map(String::as_str).collect::<Vec<_>>(),
            ["gcalendar", "gcalendarplugin", "googlecalendar"]);
        assert!(parse_marketplace_payload(source, &json!({"error": "cdn unavailable"})).is_err());
        assert!(parse_marketplace_payload(source, &json!({"plugins": []})).unwrap().is_empty());
    }

    #[tokio::test]
    async fn marketplace_cache_only_never_fetches_and_failed_refresh_keeps_last_good_catalog() {
        let home = tempfile::tempdir().unwrap();
        let state = ExtensionsGatewayState::new(home.path().to_path_buf());
        let source = MARKETPLACE_SOURCES[1].0;
        let calls = Arc::new(AtomicUsize::new(0));
        let count = calls.clone();
        let app = axum::Router::new().route("/", axum::routing::get(move || {
            let count = count.clone();
            async move {
                if count.fetch_add(1, Ordering::Relaxed) == 0 {
                    "\u{feff}{\"plugins\":[{\"name\":\"test-plugin\",\"logo\":\"https://example.test/p.svg\"}]}"
                } else {
                    "{\"error\":\"temporary failure\"}"
                }
            }
        }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let policy = MarketplaceQuery { cache_only: true, ..Default::default() };
        let (empty, cache) = load_marketplace_source(&state, source, &url, &policy).await.unwrap();
        assert!(empty.is_empty() && cache);
        assert_eq!(calls.load(Ordering::Relaxed), 0);
        let (fetched, cache) = load_marketplace_source(&state, source, &url, &MarketplaceQuery::default()).await.unwrap();
        assert!(!cache);
        assert_eq!(fetched[0].source, source);
        let (recent, cache) = load_marketplace_source(&state, source, &url, &MarketplaceQuery::default()).await.unwrap();
        assert!(cache && recent == fetched);
        assert_eq!(calls.load(Ordering::Relaxed), 1);
        let (stale, cache) = load_marketplace_source(&state, source, &url, &MarketplaceQuery {
            refresh: true, ..Default::default()
        }).await.unwrap();
        assert!(cache && stale == fetched);
        assert_eq!(calls.load(Ordering::Relaxed), 2);
        let router: axum::Router =
            super::super::routes(home.path().to_path_buf(), state.session_store.clone());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let route_url = format!(
            "http://{}/api/v2/extensions/marketplace?source={source}&cacheOnly=true",
            listener.local_addr().unwrap()
        );
        let gateway = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let response: Value = state.http.get(route_url).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert_eq!(response["entries"][0]["id"], "test-plugin");
        assert_eq!(response["logoMap"]["test"], "https://example.test/p.svg");
        assert_eq!(calls.load(Ordering::Relaxed), 2);
        assert!(load_marketplace_source(&state, MARKETPLACE_SOURCES[0].0, &url, &MarketplaceQuery::default()).await.is_err());
        gateway.abort();
        server.abort();
    }
}
