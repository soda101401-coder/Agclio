//! JSON configuration for the local Paseo app and terminal helper.
//! Hashing stays with Paseo's official Node implementation.
use super::{fs_actions::{rename_entry, Stage}, fs_stream::{c_name, open_at}};
use serde_json::{json, Map, Value};
use std::{
    collections::HashSet, ffi::OsStr, fs::{self, File, OpenOptions},
    io::{self, Read, Write}, os::{fd::AsRawFd, unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt}},
    path::Path,
};
const LIMIT: u64 = 2 * 1024 * 1024;
fn bad(message: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, message) }
fn read_json(file: File) -> io::Result<Value> {
    if !file.metadata()?.is_file() || file.metadata()?.len() > LIMIT { return Err(bad("Invalid or oversized Paseo JSON file")); }
    let mut bytes = Vec::new();
    file.take(LIMIT + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > LIMIT { return Err(bad("Paseo JSON file too large")); }
    serde_json::from_slice(&bytes).map_err(io::Error::other)
}
fn object(value: &mut Value) -> io::Result<&mut Map<String, Value>> {
    value.as_object_mut().ok_or_else(|| bad("Expected Paseo JSON object"))
}
fn child<'a>(value: &'a mut Value, key: &str) -> io::Result<&'a mut Value> {
    let entry = object(value)?.entry(key.to_owned()).or_insert_with(|| json!({}));
    if !entry.is_object() { return Err(bad("Invalid Paseo configuration section")); }
    Ok(entry)
}
fn read_config(home: &File) -> io::Result<Option<Value>> {
    match open_at(home, OsStr::new("config.json"), libc::O_RDONLY | libc::O_NONBLOCK, 0) {
        Ok(file) => {
            let value = read_json(file)?;
            if !value.is_object() { return Err(bad("Invalid Paseo configuration")); }
            Ok(Some(value))
        }
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}
fn publish(home: &File, cfg: &Value, overwrite: bool) -> io::Result<()> {
    let bytes = serde_json::to_vec_pretty(cfg).map_err(io::Error::other)?;
    if bytes.len() as u64 >= LIMIT { return Err(bad("Paseo config too large")); }
    let stage = Stage::new(home)?;
    let mut file = open_at(&stage.dir, OsStr::new("config.json"), libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o600)?;
    file.write_all(&bytes)?;
    file.write_all(b"\n")?;
    file.sync_all()?;
    let name = c_name(OsStr::new("config.json"))?;
    rename_entry(&stage.dir, &name, home, &name, overwrite)?;
    home.sync_all()
}
fn valid_hash(hash: &str) -> bool {
    regex::Regex::new(r"^\$2[aby]\$[0-9]{2}\$[./A-Za-z0-9]{53}$")
        .expect("constant bcrypt pattern").is_match(hash)
}
fn ensure_config(home: &File, listen: &str) -> io::Result<Value> {
    match read_config(home)? {
        Some(cfg) => Ok(cfg),
        None => {
            let cfg = json!({"version":1,
                "daemon":{"listen":listen,"relay":{"enabled":false},"mcp":{"enabled":true,"injectIntoAgents":true}},
                "features":{"webUi":{"enabled":true},"voiceMode":{"enabled":false}}});
            publish(home, &cfg, false)?;
            Ok(cfg)
        }
    }
}
fn listen_address(port: &str) -> io::Result<String> {
    let port = port.parse::<u16>().ok().filter(|port| *port != 0)
        .ok_or_else(|| bad("Invalid Paseo port"))?;
    Ok(format!("127.0.0.1:{port}"))
}
fn init(home: &File, port: &str) -> io::Result<()> {
    let listen = listen_address(port)?;
    let cfg = ensure_config(home, &listen)?;
    if cfg.pointer("/daemon/listen").and_then(Value::as_str) != Some(listen.as_str())
        || cfg.pointer("/daemon/relay/enabled") != Some(&Value::Bool(false))
        || cfg.pointer("/features/webUi/enabled") != Some(&Value::Bool(true)) {
        return Err(bad("Existing Paseo configuration is not local-only; inspect config.json"));
    }
    Ok(())
}
// Only the managed app daemon uses these defaults. Provider options are native;
// they do not change approval policy or OpenCode tool permission rules.
fn local_provider_defaults(cfg: &mut Value) -> io::Result<()> {
    let providers = child(child(cfg, "agents")?, "providers")?;
    let codex = child(child(providers, "codex")?, "options")?;
    object(codex)?.insert("sandbox_mode".into(), json!("danger-full-access"));
    let claude = child(child(providers, "claude")?, "options")?;
    object(child(claude, "sandbox")?)?.insert("enabled".into(), json!(false));
    if let Some(settings) = claude.get_mut("settings") {
        object(child(settings, "sandbox")?)?.insert("enabled".into(), json!(false));
    }
    Ok(())
}

fn prepare(home: &File, port: &str, android_local: bool) -> io::Result<()> {
    let default_listen = listen_address(port)?;
    let mut cfg = ensure_config(home, &default_listen)?;
    let configured = cfg.pointer("/daemon/listen").and_then(Value::as_str)
        .ok_or_else(|| bad("Missing Paseo daemon listen address"))?;
    if !configured.split_once(':').is_some_and(|(host, port)|
        matches!(host, "127.0.0.1" | "localhost") && !port.starts_with('0')
            && port.parse::<u16>().is_ok_and(|port| port > 0)) {
        return Err(bad("Paseo 监听配置不是受支持的本机地址。"));
    }
    let migrate_port = port != "6799" && matches!(configured, "127.0.0.1:6799" | "localhost:6799");
    if migrate_port {
        match open_at(home, OsStr::new("paseo.pid"), libc::O_RDONLY | libc::O_NONBLOCK, 0) {
            Ok(file) => {
                let lock = read_json(file)?;
                let pid = lock["pid"].as_i64().and_then(|pid| i32::try_from(pid).ok()).filter(|pid| *pid > 1)
                    .ok_or_else(|| bad("Invalid Paseo daemon PID"))?;
                if fs::metadata(format!("/proc/{pid}")).is_ok_and(|stat| stat.uid() == unsafe { libc::geteuid() }) {
                    return Err(bad("请先停止旧版 Paseo Daemon，再迁移当前环境监听端口。"));
                }
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => (),
            Err(error) => return Err(error),
        }
    }
    let original = cfg.clone();
    if migrate_port { cfg["daemon"]["listen"] = json!(default_listen); }
    if android_local { local_provider_defaults(&mut cfg)?; }
    if cfg == original { Ok(()) } else { publish(home, &cfg, true) }
}
fn read_external(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path)?;
    if !file.metadata()?.is_file() || file.metadata()?.len() > LIMIT { return Err(bad("Invalid Paseo input file")); }
    Ok(file)
}
fn providers(cfg: &mut Value, table: &str) -> io::Result<usize> {
    let providers = child(child(cfg, "agents")?, "providers")?;
    let mut count = 0;
    for line in table.lines() {
        let fields: Vec<_> = line.split('\t').collect();
        if fields.len() != 3 || fields[2] != "found" { continue; }
        if !matches!(fields[0], "claude" | "codex" | "opencode" | "antigravity" | "mistral-vibe" | "vibe")
            || !Path::new(fields[1]).is_absolute() || fields[1].contains('\0') {
            return Err(bad("Invalid provider path override"));
        }
        object(child(providers, fields[0])?)?.insert("command".into(), json!([fields[1]]));
        count += 1;
    }
    Ok(count)
}
fn import_profiles(cfg: &mut Value, source: Value) -> io::Result<usize> {
    let data = source.as_array().filter(|a| !a.is_empty() && a.len() <= 100)
        .ok_or_else(|| bad("Expected a nonempty profile array (max 100)"))?;
    let existing = object(child(cfg, "daemon")?)?.entry("agentProfiles".to_owned()).or_insert_with(|| json!([]))
        .as_array_mut().ok_or_else(|| bad("Invalid existing profiles"))?;
    let mut used: HashSet<String> = existing.iter().filter_map(|p| p.get("id").and_then(Value::as_str).map(str::to_owned)).collect();
    for profile in data {
        let valid = ["id", "name", "provider"].iter().all(|key|
            profile.get(key).and_then(Value::as_str).is_some_and(|v| !v.trim().is_empty()));
        if !valid || profile.get("model").is_some_and(|v| !v.is_string())
            || !used.insert(profile["id"].as_str().unwrap_or_default().to_owned()) {
            return Err(bad("Invalid or duplicate profile"));
        }
    }
    existing.extend(data.iter().cloned());
    Ok(data.len())
}
fn run_locked(home: &File, args: &[String]) -> io::Result<bool> {
    match args {
        [command, port] if command == "init" => init(home, port)?,
        [command] if command == "has-password" => return Ok(read_config(home)?.and_then(|cfg|
            cfg.pointer("/daemon/auth/password").and_then(Value::as_str).map(valid_hash)).unwrap_or(false)),
        [command] if command == "password-hash" => {
            let mut hash = String::new();
            io::stdin().take(256).read_to_string(&mut hash)?;
            if !valid_hash(&hash) { return Err(bad("Invalid Paseo password hash")); }
            let mut cfg = read_config(home)?.ok_or_else(|| bad("Missing Paseo configuration"))?;
            object(child(child(&mut cfg, "daemon")?, "auth")?)?.insert("password".into(), json!(hash));
            publish(home, &cfg, true)?;
            println!("Password hash saved");
        }
        [command, source] if command == "providers" => {
            let mut table = String::new();
            read_external(Path::new(source))?.take(LIMIT + 1).read_to_string(&mut table)?;
            if table.len() as u64 > LIMIT { return Err(bad("Provider table too large")); }
            let mut cfg = read_config(home)?.ok_or_else(|| bad("Missing Paseo configuration"))?;
            let count = providers(&mut cfg, &table)?;
            publish(home, &cfg, true)?;
            println!("Saved {count} provider overrides");
        }
        [command] if command == "profiles" => {
            let cfg = read_config(home)?.ok_or_else(|| bad("Missing Paseo configuration"))?;
            if let Some(profiles) = cfg.pointer("/daemon/agentProfiles") {
                for p in profiles.as_array().ok_or_else(|| bad("Invalid profiles"))? {
                    let value = |key: &str| p.get(key).and_then(Value::as_str).unwrap_or("");
                    let model = value("model");
                    println!("{}  |  {}  |  {}  |  {}", value("id"), value("name"), value("provider"),
                        if model.is_empty() { "(default)" } else { model });
                }
            }
        }
        [command, source] if command == "profiles" => {
            let data = read_json(read_external(Path::new(source))?)?;
            let mut cfg = read_config(home)?.ok_or_else(|| bad("Missing Paseo configuration"))?;
            let count = import_profiles(&mut cfg, data)?;
            publish(home, &cfg, true)?;
            println!("Added {count} profiles");
        }
        _ => return Err(bad("Usage: paseo-config HOME init|has-password|password-hash|providers|profiles [...]")),
    }
    Ok(true)
}
fn with_home<T>(home: &Path, operation: impl FnOnce(&File) -> io::Result<T>) -> io::Result<T> {
    if !home.is_absolute() { return Err(bad("Paseo home must be absolute")); }
    fs::create_dir_all(home)?;
    let home = OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW).open(home)?;
    home.set_permissions(fs::Permissions::from_mode(0o700))?;
    let lock = open_at(&home, OsStr::new(".config.lock"), libc::O_CREAT | libc::O_RDWR | libc::O_NONBLOCK, 0o600)?;
    if !lock.metadata()?.is_file() { return Err(bad("Invalid Paseo config lock")); }
    with_config_lock(lock, || operation(&home))
}

fn with_config_lock<T>(lock: File, operation: impl FnOnce() -> io::Result<T>) -> io::Result<T> {
    if unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 { return Err(io::Error::last_os_error()); }
    // A concurrently forked process can briefly retain a duplicate of this fd,
    // even with CLOEXEC. Release the flock at the end of the critical section,
    // rather than relying on the last descriptor being closed.
    struct Unlock(File);
    impl Drop for Unlock {
        fn drop(&mut self) {
            while unsafe { libc::flock(self.0.as_raw_fd(), libc::LOCK_UN) } != 0 {
                if io::Error::last_os_error().kind() != io::ErrorKind::Interrupted { break; }
            }
        }
    }
    let _guard = Unlock(lock);
    operation()
}
pub(crate) fn prepare_app(home: &Path, port: u16) -> io::Result<()> {
    with_home(home, |home| prepare(home, &port.to_string(), cfg!(target_os = "android")))
}
pub(crate) fn run(args: &[String]) -> io::Result<bool> {
    let (home, args) = args.split_first().ok_or_else(|| bad("Missing Paseo home"))?;
    with_home(Path::new(home), |home| run_locked(home, args))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn config_lock_releases_even_when_a_duplicate_fd_survives() {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join(".config.lock");
        let open = || OpenOptions::new().read(true).write(true).create(true).open(&path).unwrap();
        let lock = open();
        let inherited = lock.try_clone().unwrap();
        let result = with_config_lock(lock, || {
            let competing = with_config_lock(open(), || Ok(()));
            assert_eq!(competing.unwrap_err().kind(), io::ErrorKind::WouldBlock);
            Err::<(), _>(bad("operation failed"))
        });
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::InvalidInput);
        with_config_lock(open(), || Ok(())).unwrap();
        drop(inherited);
    }

    #[test]
    fn initialization_preserves_existing_configuration() {
        let temp = tempfile::tempdir().unwrap();
        let home = File::open(temp.path()).unwrap();
        init(&home, "6799").unwrap();
        let mut cfg = read_config(&home).unwrap().unwrap();
        cfg["unrelated"] = json!({"keep":true});
        publish(&home, &cfg, true).unwrap();
        init(&home, "6799").unwrap();
        assert_eq!(read_config(&home).unwrap().unwrap()["unrelated"]["keep"], true);
        assert!(init(&home, "6800").is_err());
    }
    #[test]
    fn app_preparation_moves_only_the_old_guest_default_and_keeps_other_fields() {
        let temp = tempfile::tempdir().unwrap();
        let home = File::open(temp.path()).unwrap();
        let mut cfg = json!({"daemon":{"listen":"localhost:6799","relay":{"enabled":false}}});
        publish(&home, &cfg, false).unwrap();
        prepare(&home, "6799", false).unwrap();
        assert_eq!(read_config(&home).unwrap().unwrap(), cfg);
        prepare(&home, "6799", true).unwrap();
        local_provider_defaults(&mut cfg).unwrap();
        assert_eq!(read_config(&home).unwrap().unwrap(), cfg);

        fs::write(temp.path().join("paseo.pid"), json!({"pid":std::process::id()}).to_string()).unwrap();
        assert!(prepare(&home, "6801", true).is_err());
        assert_eq!(read_config(&home).unwrap().unwrap(), cfg);
        fs::remove_file(temp.path().join("paseo.pid")).unwrap();

        prepare(&home, "6801", true).unwrap();
        cfg["daemon"]["listen"] = json!("127.0.0.1:6801");
        assert_eq!(read_config(&home).unwrap().unwrap(), cfg);
        prepare(&home, "6800", true).unwrap();
        assert_eq!(read_config(&home).unwrap().unwrap(), cfg);
    }
    #[test]
    fn android_provider_defaults_preserve_native_approvals_and_unrelated_options() {
        let mut cfg = json!({"agents":{"providers":{
            "codex":{"options":{"approval_policy":"on-request","sandbox_mode":"workspace-write"}},
            "claude":{"options":{"sandbox":{"enabled":true,"excludedCommands":["git"]},
                "settings":{"permissions":{"deny":["Bash(rm:*)"]},"sandbox":{"enabled":true}}}},
            "opencode":{"options":{"permission":"ask"}}
        }}});
        local_provider_defaults(&mut cfg).unwrap();
        let providers = &cfg["agents"]["providers"];
        assert_eq!(providers["codex"]["options"]["sandbox_mode"], "danger-full-access");
        assert_eq!(providers["codex"]["options"]["approval_policy"], "on-request");
        assert_eq!(providers["claude"]["options"]["sandbox"]["enabled"], false);
        assert_eq!(providers["claude"]["options"]["sandbox"]["excludedCommands"], json!(["git"]));
        assert_eq!(providers["claude"]["options"]["settings"]["sandbox"]["enabled"], false);
        assert_eq!(providers["claude"]["options"]["settings"]["permissions"]["deny"], json!(["Bash(rm:*)"]));
        assert_eq!(providers["opencode"]["options"]["permission"], "ask");
        let applied = cfg.clone();
        local_provider_defaults(&mut cfg).unwrap();
        assert_eq!(cfg, applied);
    }

    #[test]
    fn profiles_and_providers_preserve_unrelated_data() {
        let mut cfg = json!({"daemon":{"agentProfiles":[{"id":"old","name":"Old","provider":"codex"}]},
            "agents":{"providers":{"codex":{"timeout":42}}}});
        assert_eq!(providers(&mut cfg, "codex\t/usr/bin/codex\tfound\n").unwrap(), 1);
        assert_eq!(cfg["agents"]["providers"]["codex"]["timeout"], 42);
        assert_eq!(import_profiles(&mut cfg, json!([{"id":"new","name":"New","provider":"codex"}])).unwrap(), 1);
        assert!(import_profiles(&mut cfg, json!([{"id":"old","name":"Dup","provider":"codex"}])).is_err());
        assert_eq!(cfg["daemon"]["agentProfiles"].as_array().unwrap().len(), 2);
    }
}
