//! Bounded, read-only view of native AGY MCP discovery; not a liveness probe.
use super::{
    reply_err, reply_msg, reply_ok, resolve_profile, NativeConfigRequest, NativeExtensionsState,
};
use crate::services::{
    fs_actions::open_directory, fs_stream::open_at, mcp_memory::persistence_scope::shared_profile,
};
use axum::{
    http::{HeaderMap, StatusCode},
    response::Response,
};
use serde::Serialize;
use serde_json::{json, Value};
use std::{
    ffi::OsStr,
    fs,
    io::{self, Read},
    os::{fd::AsRawFd, unix::fs::MetadataExt},
    path::Path,
};

const CACHE: &str = ".gemini/antigravity-cli/mcp";
const MAX_FILE_BYTES: usize = 64 * 1024;
const MAX_TOTAL_BYTES: usize = 128 * 1024;
const MAX_FILES: usize = 128;
const MAX_DIRECTORY_ENTRIES: usize = 4096;

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

pub(super) fn valid_server_name(name: &str) -> bool {
    !name.trim().is_empty()
        && name.encode_utf16().count() <= 128
        && !name.starts_with('.')
        && !name
            .chars()
            .any(|ch| matches!(ch, '/' | '\\') || ch.is_control())
}

/// Strip just JSONC comments and trailing commas. Preserve string literals,
/// newline and token boundaries, then let serde_json validate the entire input.
pub(super) fn parse_jsonc(text: &str) -> io::Result<Value> {
    let mut bytes = text.trim_start_matches('\u{feff}').as_bytes().to_vec();
    let mut quoted = false;
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'\\' if quoted => i += 1,
            b'"' => quoted = !quoted,
            b'/' if !quoted && bytes.get(i + 1) == Some(&b'/') => {
                while bytes.get(i).is_some_and(|b| !matches!(*b, b'\n' | b'\r')) {
                    bytes[i] = b' ';
                    i += 1;
                }
                continue;
            }
            b'/' if !quoted && bytes.get(i + 1) == Some(&b'*') => {
                bytes[i] = b' ';
                bytes[i + 1] = b' ';
                i += 2;
                loop {
                    match bytes.get(i..i + 2) {
                        Some(b"*/") => {
                            bytes[i] = b' ';
                            bytes[i + 1] = b' ';
                            i += 2;
                            break;
                        }
                        Some(_) => {
                            if !matches!(bytes[i], b'\n' | b'\r') {
                                bytes[i] = b' ';
                            }
                            i += 1;
                        }
                        None => return Err(invalid("Unterminated AGY MCP config comment")),
                    }
                }
                continue;
            }
            _ => {}
        }
        i += 1;
    }
    i = 0;
    quoted = false;
    while i < bytes.len() {
        match bytes[i] {
            b'\\' if quoted => i += 1,
            b'"' => quoted = !quoted,
            b',' if !quoted => {
                let next = bytes[i + 1..].iter().find(|b| !b.is_ascii_whitespace());
                if matches!(next, Some(b']' | b'}')) {
                    // Do not turn "{,}" or "[,]" into a valid empty value.
                    let prev = bytes[..i].iter().rev().find(|b| !b.is_ascii_whitespace());
                    if !matches!(prev, None | Some(b'{' | b'[' | b',')) {
                        bytes[i] = b' ';
                    }
                }
            }
            _ => {}
        }
        i += 1;
    }
    serde_json::from_slice(&bytes).map_err(|_| invalid("Invalid AGY MCP config JSON"))
}

#[derive(PartialEq, Eq)]
pub(super) struct ConfigProof<'a> {
    path: &'a str,
    fingerprint: &'a str,
}

pub(super) fn cache_config<'a>(
    observed: &'a Value,
    profile: &str,
    fingerprint: &str,
    server: &str,
) -> io::Result<ConfigProof<'a>> {
    let revision = observed["fingerprint"]
        .as_str()
        .filter(|value| *value == fingerprint)
        .ok_or_else(|| invalid("AGY MCP config changed; reopen the native settings"))?;
    if observed["profile"].as_str() != Some(profile)
        || observed["exists"].as_bool() != Some(true)
        || observed["sharedAgentMounts"].as_bool() != Some(true)
    {
        return Err(invalid("AGY MCP config owner changed"));
    }
    let path = observed["path"]
        .as_str()
        .filter(|value| !value.is_empty())
        .ok_or_else(|| invalid("AGY MCP config path not confirmed"))?;
    let text = observed["text"]
        .as_str()
        .filter(|text| text.len() <= MAX_TOTAL_BYTES)
        .ok_or_else(|| invalid("AGY MCP config is unavailable or oversized"))?;
    let config = parse_jsonc(text)?;
    let servers = config["mcpServers"]
        .as_object()
        .filter(|servers| servers.values().all(Value::is_object))
        .ok_or_else(|| invalid("Invalid AGY MCP server definitions"))?;
    if !servers.contains_key(server) {
        return Err(invalid("Not a server in the selected native configuration"));
    }
    Ok(ConfigProof {
        path,
        fingerprint: revision,
    })
}

#[derive(Serialize)]
struct Tool {
    name: String,
    description: Option<String>,
    parameters: Option<Value>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Cache {
    path: String,
    instructions: Option<String>,
    tools: Vec<Tool>,
    invalid_count: usize,
}

fn read_cache(home: &Path, runtime: &str, profile: &str, server: &str) -> io::Result<Cache> {
    if !valid_server_name(server) || !shared_profile(profile) {
        return Err(invalid("Invalid AGY MCP cache scope"));
    }
    // Linux launch binds profile/agy-home/.gemini to /root/.gemini. Pin all
    // physical parents below filesDir instead of trusting a public path.
    let relative = Path::new(CACHE).join(server);
    let (host, visible) = if let Some(distro) = runtime.strip_prefix("app:linux:") {
        if !distro.starts_with("agclio-")
            || distro.len() > 80
            || !distro
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        {
            return Err(invalid("Invalid AGY native environment"));
        }
        (
            home.join("agent-data/profiles")
                .join(profile)
                .join("agy-home")
                .join(&relative),
            Path::new("/root").join(&relative),
        )
    } else {
        // The native extensions UI runs under app-owned Linux. Native Android
        // and terminal-only Termux don't publish this per-profile cache mount.
        return Err(invalid("AGY MCP cache is unavailable in this runtime"));
    };
    let result = Cache {
        path: visible.to_string_lossy().into_owned(),
        instructions: None,
        tools: Vec::new(),
        invalid_count: 0,
    };
    let dir = match open_directory(home, &host) {
        Ok(dir) => dir,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(result),
        Err(error) => return Err(error),
    };
    read_cache_entries(dir, result)
}
pub(super) fn read_bound_cache(gemini: &std::fs::File, server: &str) -> io::Result<Cache> {
    if !valid_server_name(server) {
        return Err(invalid("Invalid AGY MCP cache server"));
    }
    let result = Cache {
        path: format!("/root/.gemini/antigravity-cli/mcp/{server}"),
        instructions: None,
        tools: Vec::new(),
        invalid_count: 0,
    };
    let rel = Path::new("antigravity-cli/mcp").join(server);
    let dir = match super::native_config_fs::directory(gemini, &rel, false) {
        Ok(dir) => dir,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(result),
        Err(e) => return Err(e),
    };
    read_cache_entries(dir, result)
}
fn read_cache_entries(dir: std::fs::File, mut result: Cache) -> io::Result<Cache> {
    let mut count = 0;
    let mut total = 0;
    let mut names = std::collections::HashSet::new();
    for (index, entry) in fs::read_dir(format!("/proc/self/fd/{}", dir.as_raw_fd()))?.enumerate() {
        if index >= MAX_DIRECTORY_ENTRIES {
            return Err(invalid("AGY MCP cache directory is oversized"));
        }
        let name = entry?.file_name();
        let instructions = name == OsStr::new("instructions.md");
        if !instructions
            && (name.as_encoded_bytes().first() == Some(&b'.')
                || Path::new(&name).extension() != Some(OsStr::new("json")))
        {
            continue;
        }
        count += 1;
        if count > MAX_FILES {
            return Err(invalid("Too many AGY MCP cache entries"));
        }
        let file = open_at(&dir, &name, libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
        let meta = file.metadata()?;
        if !meta.is_file() || meta.nlink() != 1 || meta.len() > MAX_FILE_BYTES as u64 {
            return Err(invalid(
                "AGY MCP cache contains a linked, oversized or nonregular entry",
            ));
        }
        let mut bytes = Vec::new();
        file.take((MAX_FILE_BYTES + 1) as u64)
            .read_to_end(&mut bytes)?;
        total += bytes.len();
        if bytes.len() > MAX_FILE_BYTES || total > MAX_TOTAL_BYTES {
            return Err(invalid("AGY MCP cache is oversized"));
        }
        let parsed = if instructions {
            if let Ok(text) = String::from_utf8(bytes) {
                result.instructions = Some(text);
                continue;
            }
            None
        } else {
            serde_json::from_slice::<Value>(&bytes)
                .ok()
                .and_then(|obj| {
                    let tool = obj["name"]
                        .as_str()
                        .filter(|name| !name.trim().is_empty())?;
                    if name != OsStr::new(&format!("{tool}.json")) || !names.insert(tool.to_owned())
                    {
                        return None;
                    }
                    Some(Tool {
                        name: tool.to_owned(),
                        description: obj["description"].as_str().map(str::to_owned),
                        parameters: obj.get("parameters").cloned(),
                    })
                })
        };
        if let Some(tool) = parsed {
            result.tools.push(tool);
        } else {
            result.invalid_count += 1;
        }
    }
    result
        .tools
        .sort_by(|left, right| left.name.encode_utf16().cmp(right.name.encode_utf16()));
    Ok(result)
}

pub(super) async fn observe(
    state: &NativeExtensionsState,
    headers: &HeaderMap,
    req: NativeConfigRequest,
) -> Response {
    let (Some(server), Some(fingerprint)) = (req.name, req.fingerprint) else {
        return reply_msg(
            StatusCode::BAD_REQUEST,
            "AGY MCP cache requires a server and revision",
        );
    };
    if req.kind.as_deref() != Some("MCP")
        || req.text.is_some()
        || req.runtime_id.trim().is_empty()
        || !valid_server_name(&server)
        || fingerprint.len() != 64
        || !fingerprint.bytes().all(|byte| byte.is_ascii_hexdigit())
    {
        return reply_msg(StatusCode::BAD_REQUEST, "Invalid AGY MCP cache request");
    }
    let profile = match resolve_profile(headers) {
        Ok(profile) => profile,
        Err(e) => return reply_err(e),
    };
    let Some(home) = state.home_dir.clone() else {
        return reply_msg(
            StatusCode::SERVICE_UNAVAILABLE,
            "AGY MCP cache storage unavailable",
        );
    };
    let runtime = req.runtime_id;
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;

    // Check the workspace/global config through its current authoritative
    // resolver. The selected file's path is evidence, never a physical input
    // to the cache reader. A concurrent native edit invalidates this read.
    let before = match super::native_guest_config::in_scope(
        state,
        &profile,
        &runtime,
        req.selected_scope,
        "inspect",
        Some("MCP"),
        None,
        req.workspace.as_deref(),
        None,
        None,
        req.expected_path.as_deref(),
        req.expected_binding.as_deref(),
        true,
    )
    .await
    {
        Ok(observation) => observation,
        Err(response) => return response,
    };
    let proof = match cache_config(&before, &profile, &fingerprint, &server) {
        Ok(proof) => proof,
        Err(e) => return reply_msg(StatusCode::CONFLICT, e.to_string()),
    };
    let scope = (runtime.clone(), profile.clone(), server.clone());
    let result =
        tokio::task::spawn_blocking(move || read_cache(&home, &scope.0, &scope.1, &scope.2)).await;
    let cache = match result {
        Ok(Ok(cache)) => cache,
        Ok(Err(_)) => {
            return reply_msg(
                StatusCode::CONFLICT,
                "Native AGY MCP cache is unreadable or oversized",
            )
        }
        Err(_) => {
            return reply_msg(
                StatusCode::SERVICE_UNAVAILABLE,
                "AGY MCP cache reader unavailable",
            )
        }
    };
    let after = match super::native_guest_config::in_scope(
        state,
        &profile,
        &runtime,
        req.selected_scope,
        "inspect",
        Some("MCP"),
        None,
        req.workspace.as_deref(),
        None,
        None,
        before["path"].as_str(),
        before["binding"].as_str(),
        true,
    )
    .await
    {
        Ok(observation) => observation,
        Err(response) => return response,
    };
    if cache_config(&after, &profile, &fingerprint, &server)
        .ok()
        .as_ref()
        != Some(&proof)
    {
        return reply_msg(
            StatusCode::CONFLICT,
            "Native AGY MCP config changed; refresh before retrying",
        );
    }
    reply_ok(&json!({"success":true,"runtimeId":runtime,"observation":{
        "profile":profile,"configPath":proof.path,"cache":cache
    }}))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn validates_config_revision_jsonc_and_exact_server() {
        let cfg = json!({"profile": "work", "path": "/root/.gemini/config/mcp_config.json", "fingerprint": "f", "sharedAgentMounts": true,
            "exists": true, "text": "\u{feff}{ /* note */ \"mcpServers\": {\"my server\": {\"url\": \"https://example.org/a//b\",}, }, }"});
        let observed = cache_config(&cfg, "work", "f", "my server").unwrap();
        assert_eq!(observed.path, "/root/.gemini/config/mcp_config.json");
        assert!(cache_config(&cfg, "other", "f", "my server").is_err());
        assert!(cache_config(&cfg, "work", "a", "my server").is_err());
        assert!(cache_config(&cfg, "work", "f", "server").is_err());
        let mut degraded = cfg.clone();
        degraded["sharedAgentMounts"] = json!(false);
        assert!(cache_config(&degraded, "work", "f", "my server").is_err());
        assert!(parse_jsonc("{\"foo\": tr/**/ue}").is_err());
        assert!(parse_jsonc("{\"foo\": \"https://ok//no\",,}").is_err());
        assert!(parse_jsonc("{\"foo\": \"hello\\\"//also ok\",}").is_ok());
        assert!(parse_jsonc("{} /* dangling").is_err());
        assert!(!valid_server_name(".."));
        assert!(!valid_server_name("foo/other"));
        assert!(valid_server_name("日本語 tool"));
    }

    #[test]
    fn reads_only_the_selected_profiles_private_cache() {
        let tmp = tempfile::tempdir().unwrap();
        let base = tmp.path();
        let selected =
            base.join("agent-data/profiles/work/agy-home/.gemini/antigravity-cli/mcp/foo");
        let other =
            base.join("agent-data/profiles/personal/agy-home/.gemini/antigravity-cli/mcp/foo");
        fs::create_dir_all(&selected).unwrap();
        fs::create_dir_all(&other).unwrap();
        fs::write(selected.join("instructions.md"), "works").unwrap();
        fs::write(
            selected.join("tool.json"),
            r#"{"name":"tool","parameters":{"type":"object"}}"#,
        )
        .unwrap();
        fs::write(selected.join("wrong-name.json"), r#"{"name":"bad"}"#).unwrap();
        fs::write(other.join("private.json"), r#"{"name":"private"}"#).unwrap();
        let view = read_cache(base, "app:linux:agclio-debian", "work", "foo").unwrap();
        assert_eq!(view.instructions.as_deref(), Some("works"));
        assert_eq!(
            view.tools
                .iter()
                .map(|t| t.name.as_str())
                .collect::<Vec<_>>(),
            ["tool"]
        );
        assert_eq!(view.invalid_count, 1);
        assert_eq!(view.path, "/root/.gemini/antigravity-cli/mcp/foo");
        assert!(
            read_cache(base, "app:linux:agclio-debian", "missing", "foo")
                .unwrap()
                .tools
                .is_empty()
        );
        assert!(read_cache(base, "app:linux:agclio-../../private", "work", "foo").is_err());
        assert!(read_cache(base, "app:linux:agclio-debian", "../personal", "foo").is_err());
    }

    #[test]
    fn fails_closed_for_redirected_and_oversized_cache() {
        let tmp = tempfile::tempdir().unwrap();
        let base = tmp.path();
        let cache = base.join("agent-data/profiles/work/agy-home/.gemini/antigravity-cli/mcp");
        let target = base.join("target");
        fs::create_dir_all(&cache).unwrap();
        fs::create_dir(&target).unwrap();
        symlink(&target, cache.join("foo")).unwrap();
        assert!(read_cache(base, "app:linux:agclio-debian", "work", "foo").is_err());
        fs::remove_file(cache.join("foo")).unwrap();
        fs::create_dir(cache.join("foo")).unwrap();
        symlink(base.join("does-not-exist"), cache.join("foo/broken.json")).unwrap();
        assert!(read_cache(base, "app:linux:agclio-debian", "work", "foo").is_err());
        fs::remove_file(cache.join("foo/broken.json")).unwrap();
        fs::write(cache.join("foo/huge.json"), vec![b' '; MAX_FILE_BYTES + 1]).unwrap();
        assert!(read_cache(base, "app:linux:agclio-debian", "work", "foo").is_err());
    }

    #[tokio::test]
    async fn native_config_route_displays_verified_cache_and_rejects_late_profile_receipt() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp
            .path()
            .join("agent-data/profiles/work/agy-home/.gemini/antigravity-cli/mcp/foo");
        fs::create_dir_all(&dir).unwrap();
        fs::write(
            dir.join("read.json"),
            r#"{"name":"read","description":"cached read"}"#,
        )
        .unwrap();

        let secret = "f".repeat(64);
        let runtime = "app:linux:agclio-debian";
        use base64::{engine::general_purpose::STANDARD, Engine};
        use sha2::{Digest, Sha256};
        let config = r#"{"mcpServers":{"foo":{}}}"#;
        let fingerprint = hex::encode(Sha256::digest(config.as_bytes()));
        let encoded = format!("FILE:{}", STANDARD.encode(config));
        let workspace = "/work/my workspace";
        let path = "/work/my workspace/.agents/mcp_config.json";
        let binding = "work|app:linux:agclio-debian|owner-1|1|install-1";
        let broker =
            crate::session_runtime::host_requests::HostRequests::new(secret.clone()).unwrap();
        let app: axum::Router = super::super::native_extension_routes(
            Some(broker.clone()),
            Some(temp.path().to_path_buf()),
        )
        .merge(broker.routes());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let http = reqwest::Client::builder()
            .no_proxy()
            .timeout(std::time::Duration::from_secs(5))
            .build()
            .unwrap();
        let body = json!({"operation":"readMcpCache","kind":"MCP","name":"foo","runtimeId":runtime,
            "workspace":workspace,"fingerprint":fingerprint,"expectedPath":path,"expectedBinding":binding});

        for failure in [None, Some("profile"), Some("binding"), Some("path")] {
            let call = http
                .post(format!("{base}/api/v2/agy/native-config"))
                .header("x-agclio-persistence-environment", "work")
                .json(&body);
            let response = tokio::spawn(async move { call.send().await.unwrap() });
            for attempt in 0..2 {
                let next = http
                    .post(format!("{base}/api/local/session-host/next"))
                    .header("x-agclio-host-control", &secret)
                    .send()
                    .await
                    .unwrap()
                    .json::<Value>()
                    .await
                    .unwrap();
                let item = &next["item"];
                assert_eq!(item["request"]["runtimeId"], runtime);
                assert_eq!(item["request"]["profile"], "work");
                assert_eq!(item["request"]["kind"], "nativeGuestConfig");
                let intent = &item["request"]["intent"];
                assert_eq!(intent["operation"], "inspect");
                assert_eq!(intent["base"], "workspace");
                assert_eq!(intent["relative"], ".agents/mcp_config.json");
                assert_eq!(intent["mode"], "file");
                assert_eq!(intent["strictMounts"], true);
                assert_eq!(intent["workspace"], workspace);
                assert_eq!(intent["expectedPath"], path);
                assert_eq!(intent["expectedBinding"], binding);
                assert!(intent["text"].is_null());
                assert!(intent["fingerprint"].is_null());
                // Return actual encoded file bytes, not a precomputed trusted
                // revision. A late owner/path/binding mismatch masks the cache.
                let profile = if attempt == 1 && failure == Some("profile") {
                    "personal"
                } else {
                    "work"
                };
                let observed_binding = if attempt == 1 && failure == Some("binding") {
                    "retired binding"
                } else {
                    binding
                };
                let observed_path = if attempt == 1 && failure == Some("path") {
                    "/work/other/.agents/mcp_config.json"
                } else {
                    path
                };
                let receipt = json!({"requestId":item["requestId"],"success":true,
                    "result":{"runtimeId":runtime,"profile":profile,"binding":observed_binding,
                        "path":observed_path,"output":encoded}});
                let ack = http
                    .post(format!("{base}/api/local/session-host/receipt"))
                    .header("x-agclio-host-control", &secret)
                    .json(&receipt)
                    .send()
                    .await
                    .unwrap()
                    .json::<Value>()
                    .await
                    .unwrap();
                assert_eq!(ack["accepted"], true);
            }
            let response = response.await.unwrap();
            if failure.is_some() {
                assert_eq!(response.status(), StatusCode::CONFLICT);
            } else {
                assert_eq!(response.status(), StatusCode::OK);
                let result = response.json::<Value>().await.unwrap();
                assert_eq!(result["observation"]["cache"]["tools"][0]["name"], "read");
                assert_eq!(
                    result["observation"]["cache"]["path"],
                    "/root/.gemini/antigravity-cli/mcp/foo"
                );
                assert_eq!(result["runtimeId"], runtime);
            }
        }
        server.abort();
    }
}
