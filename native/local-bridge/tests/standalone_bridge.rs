use std::{
    fs,
    io::{BufRead, BufReader},
    process::{Command, Stdio},
};
use tempfile::TempDir;

#[test]
fn component_tool_cli_rejects_invalid_args_and_clears_cache() {
    let bin = env!("CARGO_BIN_EXE_agclio-local-bridge");
    let tmp = TempDir::new().unwrap();

    // Missing args -> exit 2
    let out = Command::new(bin).arg("component-tool").output().unwrap();
    assert_eq!(out.status.code(), Some(2));

    // SDK package without --accept-android-sdk-license -> exit 2
    let out = Command::new(bin)
        .args([
            "component-tool",
            tmp.path().to_str().unwrap(),
            "android-platform-36",
        ])
        .output()
        .unwrap();
    assert_eq!(out.status.code(), Some(2));

    // --clear-cache removes cached archive and exits 0
    let cache_dir = tmp.path().join(".tool-work/node");
    fs::create_dir_all(&cache_dir).unwrap();
    let archive = cache_dir.join("archive-deadbeef");
    fs::write(&archive, b"dummy").unwrap();
    let out = Command::new(bin)
        .args([
            "component-tool",
            tmp.path().to_str().unwrap(),
            "node",
            "--clear-cache",
        ])
        .output()
        .unwrap();
    assert_eq!(out.status.code(), Some(0));
    assert!(!archive.exists());
}

#[test]
fn component_tool_reuses_legacy_paseo_package_and_rejects_corruption() {
    let bin = env!("CARGO_BIN_EXE_agclio-local-bridge");
    let workspace = TempDir::new().unwrap();
    let store = workspace.path().canonicalize().unwrap();
    let fingerprint = "a".repeat(64);
    let release = store.join(format!("paseo/npm-{fingerprint}/1.2.3"));
    fs::create_dir_all(&release).unwrap();
    let content = release.join("package-lock.json");
    fs::write(&content, "{}").unwrap();
    fs::write(release.join(".agclio-source-sha256"),
        "c5bdba06f0685d81564b7600ffd66a8973c75dec43452d0ff752090022863162\n").unwrap();
    let candidate = store.join("candidate");
    let run = |action, path: &std::path::Path| {
        let request = serde_json::json!({
            "action": action, "fingerprint": fingerprint, "version": "1.2.3", "path": path
        });
        Command::new(bin)
            .args(["component-tool", store.to_str().unwrap(), "paseo",
                &format!("--service-package-json={request}")])
            .output()
            .unwrap()
    };
    let restored = run("restore", &candidate);
    assert!(restored.status.success(), "{:?}", restored);
    assert_eq!(fs::read_to_string(candidate.join("package-lock.json")).unwrap(), "{}");
    assert!(!candidate.join(".agclio-source-sha256").exists());

    fs::remove_dir_all(&candidate).unwrap();
    fs::write(&content, "changed").unwrap();
    let corrupted = run("restore", &candidate);
    assert_eq!(corrupted.status.code(), Some(3));
    assert!(!candidate.exists());

    fs::remove_dir_all(&release).unwrap();
    let source = store.join("source");
    fs::create_dir(&source).unwrap();
    fs::write(source.join("package-lock.json"), "{}").unwrap();
    assert!(run("retain", &source).status.success());
    assert!(run("retain", &source).status.success());
    assert!(run("restore", &candidate).status.success());
}

#[test]
fn cli_deployment_owns_its_environment_through_import() {
    use std::os::fd::AsRawFd;
    use std::os::unix::fs::PermissionsExt;

    let binary = env!("CARGO_BIN_EXE_agclio-local-bridge");
    let temp = TempDir::new().unwrap();
    let root = temp.path().canonicalize().unwrap();
    let store = root.join("store");
    let release = store.join("opencode/linux-arm64/1.2.3");
    fs::create_dir_all(&release).unwrap();
    let mut elf = [0u8; 64];
    elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
    elf[16..18].copy_from_slice(&3u16.to_le_bytes());
    elf[18..20].copy_from_slice(&183u16.to_le_bytes());
    elf[54..56].copy_from_slice(&56u16.to_le_bytes());
    fs::write(release.join("opencode"), elf).unwrap();
    fs::set_permissions(release.join("opencode"), fs::Permissions::from_mode(0o700)).unwrap();
    fs::write(release.join(".agclio-source-sha256"), format!("{}\n", "a".repeat(64))).unwrap();

    let home = root.join("home");
    let other = root.join("other");
    fs::create_dir(&home).unwrap();
    fs::create_dir(&other).unwrap();
    let preparation = root.join("preparation.lock");
    let gate = fs::OpenOptions::new().write(true).create_new(true).open(&preparation).unwrap();
    let mut lock: libc::flock = unsafe { std::mem::zeroed() };
    lock.l_type = libc::F_WRLCK as _;
    lock.l_whence = libc::SEEK_SET as _;
    assert_eq!(unsafe { libc::fcntl(gate.as_raw_fd(), libc::F_SETLK, &lock) }, 0);
    let deployment = |home: &std::path::Path, wait_for_preparation| {
        let mut request = serde_json::json!({
            "home": home, "action": "select",
            "query": {"abi": "arm64-v8a", "libc": "glibc", "allowGlibcLoader": false, "version": "1.2.3"}
        });
        if wait_for_preparation {
            request["preparationLock"] = serde_json::json!(preparation);
        }
        let mut command = Command::new(binary);
        command.arg("component-tool").arg(&store).arg("opencode")
            .arg(format!("--deploy-cli-json={request}"));
        command
    };
    let mut owner = deployment(&home, true).stdout(Stdio::piped()).spawn().unwrap();
    let mut output = BufReader::new(owner.stdout.take().unwrap());
    let mut line = String::new();
    loop {
        line.clear();
        assert!(output.read_line(&mut line).unwrap() > 0, "Worker did not select a CLI release");
        if line.starts_with("AGCLIO_CLI_VERSION ") { break; }
    }
    let same = deployment(&home, false).output().unwrap();
    let independent = deployment(&other, false).output().unwrap();
    drop(gate);
    assert!(owner.wait().unwrap().success());
    assert_eq!(same.status.code(), Some(75), "{same:?}");
    assert!(independent.status.success(), "{independent:?}");
    assert!(deployment(&home, false).output().unwrap().status.success());
}

#[tokio::test]
async fn standalone_bridge_end_to_end_lifecycle_and_public_services() {
    let bin = env!("CARGO_BIN_EXE_agclio-local-bridge");
    let tmp = TempDir::new().unwrap();
    let token_path = tmp.path().join("bridge.token");
    let token = "abcdef123456";
    fs::write(&token_path, token).unwrap();
    let home = tmp.path().join("home");
    let projects = home.join("projects");
    let components = home.join("components");
    fs::create_dir_all(&projects).unwrap();
    fs::create_dir_all(&components).unwrap();

    let nonce = "0123456789abcdef0123456789abcdef";
    let mut child = Command::new(bin)
        .args([
            "--port",
            "0",
            "--token-file",
            token_path.to_str().unwrap(),
            "--home-dir",
            home.to_str().unwrap(),
            "--workspace-dir",
            projects.to_str().unwrap(),
            "--projects-dir",
            projects.to_str().unwrap(),
            "--components-dir",
            components.to_str().unwrap(),
        ])
        .env("AGCLIO_BRIDGE_READY_NONCE", nonce)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::inherit())
        .spawn()
        .unwrap();

    let stdout = child.stdout.take().unwrap();
    let mut reader = BufReader::new(stdout);
    let mut ready_line = String::new();
    reader.read_line(&mut ready_line).unwrap();
    let ready: serde_json::Value = serde_json::from_str(&ready_line).unwrap();
    assert_eq!(ready["protocol"], "agclio-bridge-v1");
    assert_eq!(ready["backend"], "rust");
    assert_eq!(ready["mode"], "standalone");
    assert_eq!(ready["nonce"], nonce);
    let port = ready["port"].as_u64().unwrap();
    assert!(port > 0);

    let base = format!("http://127.0.0.1:{port}");
    let auth_header = format!("x-ag{token}_9qx");
    let client = reqwest::Client::new();

    // 1. Health is unauthenticated
    let health: serde_json::Value = client
        .get(format!("{base}/api/health"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(health["status"], "ok");
    assert_eq!(health["backend"], "rust");

    // 2. Protected route without token returns 401
    let unauth = client.get(format!("{base}/api/status")).send().await.unwrap();
    assert_eq!(unauth.status(), reqwest::StatusCode::UNAUTHORIZED);

    // 3. Server info & status
    let info: serde_json::Value = client
        .get(format!("{base}/api/server/info"))
        .header(&auth_header, "1")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(info["backend"], "rust");
    assert_eq!(info["mode"], "standalone");

    // 4. Component inventory
    let inv: serde_json::Value = client
        .get(format!("{base}/api/components/inventory"))
        .header(&auth_header, "1")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(inv["success"], true);
    assert!(inv["components"].as_array().unwrap().len() >= 20);

    // 5. Projects create + list
    let created: serde_json::Value = client
        .post(format!("{base}/api/projects/create"))
        .header(&auth_header, "1")
        .json(&serde_json::json!({"name": "demo"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(created["success"], true);

    // 6. File create + read + patch
    let demo_path = projects.join("demo");
    let _ = client
        .post(format!("{base}/api/file/create"))
        .header(&auth_header, "1")
        .json(&serde_json::json!({
            "project": demo_path.to_str().unwrap(),
            "path": "hello.txt",
            "content": "hello world"
        }))
        .send()
        .await
        .unwrap();
    let _ = client
        .post(format!("{base}/api/file/patch"))
        .header(&auth_header, "1")
        .json(&serde_json::json!({
            "project": demo_path.to_str().unwrap(),
            "path": "hello.txt",
            "oldText": "world",
            "newText": "rust"
        }))
        .send()
        .await
        .unwrap();
    let read: serde_json::Value = client
        .get(format!("{base}/api/file/read"))
        .header(&auth_header, "1")
        .query(&[
            ("project", demo_path.to_str().unwrap()),
            ("path", "hello.txt"),
        ])
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(read["content"], "hello rust");

    // 7. MCP config + Memory + Checkpoints round-trip
    let mcp: serde_json::Value = client
        .post(format!("{base}/api/mcp/config"))
        .header(&auth_header, "1")
        .json(&serde_json::json!({"mcpServers": {"test": {"url": "http://127.0.0.1:9999"}}}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(mcp["success"], true);

    let memory_dir = home.join(".antigem/memory/global");
    fs::create_dir_all(&memory_dir).unwrap();
    fs::write(memory_dir.join("note.md"), "---\nmode: always\ndescription: fixture\n---\nhello memory\n").unwrap();
    let mem: serde_json::Value = client
        .get(format!("{base}/api/memory/list"))
        .header(&auth_header, "1")
        .send().await.unwrap().json().await.unwrap();
    assert_eq!(mem["success"], true);
    assert_eq!(mem["memories"][0]["text"], "hello memory");
    assert_eq!(mem["memories"][0]["mode"], "always");
    // Native persistence routes validate inputs instead of returning the old
    // migration placeholder. Keep a positive save/read regression as well.
    let saved = client.post(format!("{base}/api/memory/save"))
        .header(&auth_header, "1")
        .json(&serde_json::json!({"file":"native-note.md","scope":"global","text":"native rust memory","mode":"always"}))
        .send().await.unwrap();
    assert_eq!(saved.status(), reqwest::StatusCode::OK);
    let saved: serde_json::Value = saved.json().await.unwrap();
    assert_eq!(saved["success"], true);
    assert_eq!(saved["memory"]["text"], "native rust memory");
    let listed: serde_json::Value = client.get(format!("{base}/api/memory/list"))
        .header(&auth_header, "1").send().await.unwrap().json().await.unwrap();
    assert!(listed["memories"].as_array().unwrap().iter().any(|item|
        item["id"] == saved["memory"]["id"] && item["text"] == "native rust memory"));
    for (route, missing) in [
        ("memory/save", "missing text"),
        ("memory/history/save", "missing chat_id"),
        ("checkpoints/restore", "missing project"),
    ] {
        let response = client.post(format!("{base}/api/{route}"))
            .header(&auth_header, "1").json(&serde_json::json!({}))
            .send().await.unwrap();
        assert_eq!(response.status(), reqwest::StatusCode::BAD_REQUEST, "{route}");
        let value: serde_json::Value = response.json().await.unwrap();
        assert_eq!(value["success"], false, "{route}");
        assert_eq!(value["error"], missing, "{route}");
    }
    // The native sync route accepts empty input and applies a given block only once.
    let write = serde_json::json!({
        "write_only": true, "agent": "codex",
        "turns": [{"role": "assistant", "text": "```agclio-memory\nfile: sync-test.md\nscope: global\n---\nsynced once\n```"}]
    });
    for (body, expected) in [(serde_json::json!({}), 0), (write.clone(), 1), (write, 0)] {
        let response = client.post(format!("{base}/api/memory/sync"))
            .header(&auth_header, "1").json(&body).send().await.unwrap();
        assert_eq!(response.status(), reqwest::StatusCode::OK);
        let value: serde_json::Value = response.json().await.unwrap();
        assert_eq!(value["success"], true);
        assert_eq!(value["count"], expected);
        if expected == 1 {
            assert_eq!(value["applied"][0]["action"], "saved");
            assert_eq!(value["applied"][0]["id"], "global/sync-test.md");
        } else {
            assert_eq!(value["applied"], serde_json::json!([]));
        }
    }
    assert!(fs::read_to_string(memory_dir.join("sync-test.md")).unwrap().contains("synced once"));

    let cp: serde_json::Value = client
        .get(format!("{base}/api/checkpoints/settings"))
        .header(&auth_header, "1")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(cp["success"], true);
    assert_eq!(cp["settings"]["mode"], "off");
    assert_eq!(cp["settings"]["retention_days"], 30);

    // 8. Graceful shutdown
    let shut: serde_json::Value = client
        .post(format!("{base}/api/shutdown"))
        .header(&auth_header, "1")
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(shut["success"], true);

    let status = child.wait().unwrap();
    assert!(status.success());
}

#[tokio::test]
async fn standalone_public_services_survive_codex_start_failure() {
    let tmp = TempDir::new().unwrap();
    let token_path = tmp.path().join("bridge.token");
    let token = "abcdef123456";
    fs::write(&token_path, token).unwrap();
    let missing_core = tmp.path().join("missing-runtime-core");
    let mut child = Command::new(env!("CARGO_BIN_EXE_agclio-local-bridge"))
        .args([
            "--port",
            "0",
            "--token-file",
            token_path.to_str().unwrap(),
            "--home-dir",
            tmp.path().to_str().unwrap(),
            "--codex-stdio",
            missing_core.to_str().unwrap(),
            "/missing-codex",
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();

    let mut line = String::new();
    BufReader::new(child.stdout.take().unwrap())
        .read_line(&mut line)
        .unwrap();
    let ready: serde_json::Value = serde_json::from_str(&line).unwrap();
    assert!(ready["codexError"].as_str().unwrap().contains("startup failed"));
    let capabilities = ready["capabilities"].as_array().unwrap();
    assert!(capabilities.iter().any(|value| value == "components"));
    assert!(!capabilities.iter().any(|value| value == "codex-stdio"));
    let port = ready["port"].as_u64().unwrap();
    let response = reqwest::Client::new()
        .get(format!("http://127.0.0.1:{port}/api/components/jobs"))
        .header(format!("x-ag{token}_9qx"), "1")
        .timeout(std::time::Duration::from_secs(5))
        .send()
        .await;
    drop(child.stdin.take());
    assert!(child.wait().unwrap().success());
    assert!(response.unwrap().status().is_success());
}


#[test]
fn server_managed_requires_authentication() {
    let out = Command::new(env!("CARGO_BIN_EXE_agclio-local-bridge"))
        .args(["--port", "0", "--server-managed"])
        .output()
        .unwrap();
    assert!(!out.status.success());
    assert!(String::from_utf8_lossy(&out.stderr).contains("--server-managed requires --token-file"));
}

#[tokio::test]
async fn server_managed_survives_closed_stdin_and_accepts_authenticated_shutdown() {
    struct Guard(std::process::Child);
    impl Drop for Guard {
        fn drop(&mut self) {
            let _ = self.0.kill();
            let _ = self.0.wait();
        }
    }
    let tmp = TempDir::new().unwrap();
    let token = tmp.path().join("bridge.token");
    fs::write(&token, "abcdef123456").unwrap();
    let mut child = Guard(Command::new(env!("CARGO_BIN_EXE_agclio-local-bridge"))
        .args(["--server-managed", "--port", "0", "--token-file"])
        .arg(&token)
        .arg("--home-dir").arg(tmp.path())
        .arg("--workspace-dir").arg(tmp.path())
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .spawn().unwrap());
    let mut line = String::new();
    BufReader::new(child.0.stdout.take().unwrap()).read_line(&mut line).unwrap();
    let ready: serde_json::Value = serde_json::from_str(&line).unwrap();
    assert!(ready["capabilities"].as_array().unwrap().iter().any(|v| v == "server-managed-v1"));
    let base = format!("http://127.0.0.1:{}", ready["port"].as_u64().unwrap());
    // Wait past the ordinary stdin-EOF graceful shutdown deadline.
    tokio::time::sleep(std::time::Duration::from_secs(1)).await;
    assert!(child.0.try_wait().unwrap().is_none());
    let client = reqwest::Client::builder().timeout(std::time::Duration::from_secs(5)).build().unwrap();
    assert_eq!(client.get(format!("{base}/api/status")).send().await.unwrap().status(), reqwest::StatusCode::UNAUTHORIZED);
    let status: serde_json::Value = client.get(format!("{base}/api/status"))
        .header("x-agabcdef123456_9qx", "1").send().await.unwrap().json().await.unwrap();
    assert_eq!(status["backend"], "rust");
    assert!(client.post(format!("{base}/api/shutdown"))
        .header("x-agabcdef123456_9qx", "1").send().await.unwrap().status().is_success());
    let exit = tokio::time::timeout(std::time::Duration::from_secs(10), async {
        loop {
            if let Some(status) = child.0.try_wait().unwrap() { break status; }
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        }
    }).await.expect("server did not exit");
    assert!(exit.success());
}
