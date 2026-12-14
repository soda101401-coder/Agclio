//! Compatibility with the existing Go account store. Native AGY remains the
//! authentication authority; this local-only adapter never returns credentials.
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File, OpenOptions}, io::{self, Read, Write},
    os::unix::fs::{DirBuilderExt, OpenOptionsExt},
    path::{Path, PathBuf}, sync::atomic::{AtomicU64, Ordering},
};

const LIVE: &str = "jetski-standalone-oauth-token";
const SAVED: &str = "antigem-accounts";
const MAX_FILE: u64 = 1024 * 1024;
const MAX_ACCOUNTS: usize = 256;
static NEXT_TEMP: AtomicU64 = AtomicU64::new(0);

fn invalid() -> io::Error { io::Error::new(io::ErrorKind::InvalidData, "AGY account storage is unavailable or changed") }

/// Only stable categories leave the account store. Never return the raw filesystem error.
pub(crate) fn state_storage_error(kind: io::ErrorKind) -> &'static str {
    match kind {
        io::ErrorKind::InvalidData => "agy_saved_accounts_format",
        io::ErrorKind::PermissionDenied => "agy_saved_accounts_permission",
        _ => "agy_saved_accounts_storage",
    }
}
fn absent(e: &io::Error) -> bool { e.kind() == io::ErrorKind::NotFound }
fn now() -> i64 { chrono::Utc::now().timestamp_millis() }

#[derive(Clone)]
pub(crate) struct AccountScope {
    home: PathBuf,
}
impl AccountScope {
    pub(crate) fn new(home: PathBuf) -> io::Result<Self> {
        let _ = directory(&home, false)?;
        Ok(Self { home })
    }
    fn root(&self) -> io::Result<PathBuf> {
        let _ = directory(&self.home, false)?;
        Ok(self.home.join(".gemini"))
    }
    pub(crate) fn live_token_stamp(&self) -> Option<(u64, i64, i64, u64)> {
        use std::os::unix::fs::MetadataExt;
        let meta = fs::symlink_metadata(self.home.join(".gemini").join(LIVE)).ok()?;
        Some((meta.ino(), meta.mtime(), meta.mtime_nsec(), meta.size()))
    }
}

#[derive(Clone, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Request {
    pub generation: u64,
    pub action: String,
    #[serde(default)]
    email: String,
    #[serde(default)]
    save_current: bool,
    #[serde(default)]
    force: bool,
    #[serde(default)]
    pub prepare_only: bool,
    #[serde(default)]
    expected_account: Option<String>,
    #[serde(default)]
    native_signed_in: bool,
}

impl Request {
    pub(crate) fn replaces_live(&self) -> bool { matches!(self.action.as_str(), "switch" | "clear") }
}

fn directory(path: &Path, create: bool) -> io::Result<fs::Metadata> {
    if create && path.metadata().is_err_and(|e| absent(&e)) {
        fs::DirBuilder::new().mode(0o700).recursive(true).create(path)?;
    }
    let meta = fs::metadata(path)?;
    if !meta.is_dir() {
        return Err(invalid());
    }
    Ok(meta)
}

fn read(path: &Path) -> io::Result<Option<Value>> {
    let file = match OpenOptions::new().read(true).custom_flags(libc::O_CLOEXEC).open(path) {
        Ok(file) => file, Err(e) if absent(&e) => return Ok(None), Err(e) => return Err(e),
    };
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() > MAX_FILE { return Err(invalid()); }
    let mut bytes = Vec::new();
    file.take(MAX_FILE + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_FILE { return Err(invalid()); }
    if bytes.iter().all(u8::is_ascii_whitespace) { return Ok(None); }
    let value: Value = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    if !value.is_object() { return Err(invalid()); }
    Ok(Some(value))
}

fn text<'a>(value: &'a Value, field: &str) -> &'a str { value[field].as_str().unwrap_or("") }
fn email(value: &Value) -> &str { text(value, "id_token_email").trim() }
fn identity(value: &str) -> String { hex::encode(Sha256::digest(value.trim().to_lowercase().as_bytes())) }
fn key(value: &Value) -> Option<&str> {
    let inner = &value["token"];
    ["refresh_token", "access_token"].into_iter()
        .find_map(|field| inner[field].as_str().filter(|s| !s.is_empty()))
}
fn valid_token(value: &Value) -> bool { key(value).is_some() }
fn same_login(a: &Value, b: &Value) -> bool {
    key(a).is_some() && key(a) == key(b) && email(a).eq_ignore_ascii_case(email(b))
}
fn clean(mut value: Value) -> Value {
    if let Some(object) = value.as_object_mut() { object.remove("writer_id"); }
    value
}

struct SavedAccount { path: PathBuf, value: Value }
impl SavedAccount {
    fn token(&self) -> &Value { &self.value["token"] }
    fn email(&self) -> &str {
        let value = text(&self.value, "email");
        if value.is_empty() { email(self.token()) } else { value }
    }
}

fn load(root: &Path) -> io::Result<(Option<Value>, Vec<SavedAccount>)> {
    match directory(root, false) {
        Ok(_) => {}, Err(e) if absent(&e) => return Ok((None, vec![])), Err(e) => return Err(e),
    }
    let live = read(&root.join(LIVE))?;
    if live.as_ref().is_some_and(|v| !valid_token(v)) { return Err(invalid()); }
    let dir = root.join(SAVED);
    match directory(&dir, false) {
        Ok(_) => {}, Err(e) if absent(&e) => return Ok((live, vec![])), Err(e) => return Err(e),
    }
    let mut saved = Vec::new();
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        if entry.path().extension().and_then(|v| v.to_str()) != Some("json") { continue; }
        if saved.len() >= MAX_ACCOUNTS { return Err(invalid()); }
        let value = read(&entry.path())?.ok_or_else(invalid)?;
        if !valid_token(&value["token"]) { return Err(invalid()); }
        let account = SavedAccount { path: entry.path(), value };
        if account.email().is_empty() || !account.email().eq_ignore_ascii_case(email(account.token())) ||
            saved.iter().any(|other: &SavedAccount| other.email().eq_ignore_ascii_case(account.email())) {
            return Err(invalid());
        }
        saved.push(account);
    }
    saved.sort_by_key(|v| text(&v.value, "name").to_lowercase());
    Ok((live, saved))
}

fn write(path: &Path, value: &Value) -> io::Result<()> {
    let parent = path.parent().ok_or_else(invalid)?;
    directory(parent, true)?;
    // Validate existing target without following a symlink or hardlink.
    let _ = read(path)?;
    let bytes = serde_json::to_vec(value).map_err(|_| invalid())?;
    if bytes.len() as u64 > MAX_FILE { return Err(invalid()); }
    let temp = parent.join(format!(".antigem-rust-{}-{}.tmp", std::process::id(), NEXT_TEMP.fetch_add(1, Ordering::Relaxed)));
    let mut file = OpenOptions::new().create_new(true).write(true).mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(&temp)?;
    let result = (|| {
        file.write_all(&bytes)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&temp, path)?;
        File::open(parent)?.sync_all()
    })();
    if result.is_err() { let _ = fs::remove_file(temp); }
    result
}

fn remove(path: &Path) -> io::Result<()> {
    if read(path)?.is_none() { return Ok(()); }
    fs::remove_file(path)?;
    File::open(path.parent().ok_or_else(invalid)?)?.sync_all()
}

fn save(root: &Path, live: &Value, saved: &[SavedAccount]) -> io::Result<()> {
    let addr = email(live);
    if addr.is_empty() { return Err(invalid()); }
    let old = saved.iter().find(|v| v.email().eq_ignore_ascii_case(addr));
    let dir = root.join(SAVED);
    directory(&dir, true)?;
    let path = old.map(|v| v.path.clone()).unwrap_or_else(|| dir.join(format!("{}.json", identity(addr))));
    // A new name collision must never overwrite an unrelated stored account.
    if old.is_none() && read(&path)?.is_some() { return Err(invalid()); }
    let name = old.map(|v| text(&v.value, "name")).filter(|s| !s.is_empty()).unwrap_or(addr);
    let used = old.and_then(|v| v.value["usedAt"].as_i64()).filter(|v| *v != 0).unwrap_or_else(now);
    write(&path, &json!({"name":name,"email":addr,"savedAt":now(),"usedAt":used,"token":clean(live.clone())}))
}

fn is_saved(live: &Value, saved: &[SavedAccount]) -> bool { saved.iter().any(|v| same_login(live, v.token())) }
fn state(live: Option<&Value>, saved: &[SavedAccount]) -> Value {
    let current = match live {
        Some(v) => json!({"signedIn":true,"email":email(v),"authMethod":text(v,"auth_method"),"saved":is_saved(v,saved)}),
        None => json!({"signedIn":false}),
    };
    let accounts: Vec<_> = saved.iter().map(|v| json!({
        "name":text(&v.value,"name"),"email":v.email(),"authMethod":text(v.token(),"auth_method"),
        "savedAt":v.value["savedAt"].as_i64().unwrap_or(0),"usedAt":v.value["usedAt"].as_i64().unwrap_or(0),
        "active":live.is_some_and(|l| same_login(l,v.token()))
    })).collect();
    json!({"success":true,"supported":live.is_some() || !saved.is_empty(),"current":current,"accounts":accounts})
}

fn native_state(live: Option<&Value>, saved: &[SavedAccount], request: &Request) -> Value {
    let mut result = state(live, saved);
    let verified = live.is_some_and(|v| !email(v).is_empty() &&
        request.expected_account.as_deref() == Some(identity(email(v)).as_str()));
    if request.native_signed_in != live.is_some() || (request.native_signed_in && !verified) {
        result["supported"] = json!(false);
        result["current"] = json!({"signedIn":request.native_signed_in,"saved":false,
            "error":"原生认证与本地账户文件不一致"});
        if let Some(accounts) = result["accounts"].as_array_mut() {
            for account in accounts { account["active"] = json!(false); }
        }
    }
    result
}

fn failure(code: &str) -> Value { json!({"success":false,"error":code}) }

/// Preflight is strictly read-only. The caller must stop its owned Hub before
/// applying a replacement; unrelated CLI processes must not be editing HOME.
pub(crate) fn execute(scope: &AccountScope, request: &Request) -> io::Result<Value> {
    let root = scope.root()?;
    let (live, saved) = load(&root)?;
    let target = saved.iter().find(|v| v.email().eq_ignore_ascii_case(request.email.trim()));
    let verified = live.as_ref().is_some_and(|v| !email(v).is_empty() &&
        request.expected_account.as_deref() == Some(identity(email(v)).as_str()));
    match request.action.as_str() {
        "state" => {
            // Maintain only an explicitly saved account, and only after the
            // running CLI confirms its identity. Never write the live login.
            if request.native_signed_in && verified && !request.prepare_only {
                if let Some(value) = live.as_ref() {
                    if !is_saved(value, &saved) &&
                        saved.iter().any(|v| v.email().eq_ignore_ascii_case(email(value))) &&
                        read(&root.join(LIVE))?.as_ref() == Some(value) {
                        save(&root, value, &saved)?;
                        let (live, saved) = load(&root)?;
                        return Ok(state(live.as_ref(), &saved));
                    }
                }
            }
            return Ok(native_state(live.as_ref(), &saved, request));
        },
        "save" => {
            if !request.native_signed_in || !verified { return Ok(failure("native_account_unconfirmed")); }
            save(&root, live.as_ref().ok_or_else(invalid)?, &saved)?;
        }
        "delete" => {
            let Some(target) = target else { return Ok(failure("account_not_found")); };
            remove(&target.path)?;
        }
        "switch" | "clear" => {
            if request.action == "switch" && target.is_none() { return Ok(failure("account_not_found")); }
            // Never interpret an invalid file or unknown identity as signed out.
            if (live.is_some() || request.native_signed_in) && !verified {
                return Ok(failure("native_account_unconfirmed"));
            }
            if (request.action == "switch" && live.as_ref().zip(target).is_some_and(|(a,b)| same_login(a,b.token())))
                || (request.action == "clear" && live.is_none() && !request.native_signed_in) {
                let mut current = native_state(live.as_ref(), &saved, request);
                current["requiresRestart"] = json!(false);
                return Ok(current);
            }
            if let Some(value) = live.as_ref() {
                if !is_saved(value, &saved) && !request.save_current && !request.force {
                    return Ok(json!({"success":false,"error":"current_not_saved","email":email(value)}));
                }
            }
            if request.prepare_only {
                let mut current = native_state(live.as_ref(), &saved, request);
                current["requiresRestart"] = json!(true);
                return Ok(current);
            }
            if let Some(value) = live.as_ref() {
                if request.save_current && !is_saved(value, &saved) { save(&root, value, &saved)?; }
            }
            // Re-read the live file before replacement. Token refresh by an
            // external process is not a reason to overwrite a new login.
            if read(&root.join(LIVE))? != live { return Ok(failure("account_changed")); }
            if let Some(target) = target.filter(|_| request.action == "switch") {
                write(&root.join(LIVE), &clean(target.token().clone()))?;
                // Last-used metadata is secondary; failure must not retry a
                // replacement which has already committed.
                let mut value = target.value.clone();
                value["usedAt"] = json!(now());
                let _ = write(&target.path, &value);
            } else {
                remove(&root.join(LIVE))?;
            }
        }
        _ => return Ok(failure("unknown_account_action")),
    }
    let (live, saved) = load(&root)?;
    Ok(if request.replaces_live() { state(live.as_ref(), &saved) }
        else { native_state(live.as_ref(), &saved, request) })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn saved_account_query_reports_only_safe_error_categories() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join(".gemini");
        fs::create_dir(&root).unwrap();
        fs::write(root.join(LIVE), b"invalid fixture").unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let request = Request { generation: 1, action: "state".into(), email: String::new(),
            save_current: false, force: false, prepare_only: false, expected_account: None, native_signed_in: true };
        let failure = execute(&scope, &request).unwrap_err();
        assert_eq!(state_storage_error(failure.kind()), "agy_saved_accounts_format");
        assert_eq!(state_storage_error(io::ErrorKind::PermissionDenied), "agy_saved_accounts_permission");
        assert_eq!(state_storage_error(io::ErrorKind::Other), "agy_saved_accounts_storage");
        assert_eq!(fs::read(root.join(LIVE)).unwrap(), b"invalid fixture");
    }

    #[test]
    fn verified_relogin_refreshes_existing_backup_only_in_its_home() {
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path().join("ubuntu");
        let other = dir.path().join("termux");
        let root = home.join(".gemini");
        let other_root = other.join(".gemini");
        let old = json!({"id_token_email":"fixture@example.invalid","token":{"refresh_token":"old"}});
        let new = json!({"id_token_email":"fixture@example.invalid","token":{"refresh_token":"new"}});
        write(&root.join(LIVE), &old).unwrap();
        save(&root, &old, &[]).unwrap();
        write(&other_root.join(LIVE), &old).unwrap();
        save(&other_root, &old, &[]).unwrap();
        write(&root.join(LIVE), &new).unwrap();
        let scope = AccountScope::new(home).unwrap();
        let mut request = Request { generation: 1, action: "state".into(), email: String::new(),
            save_current: false, force: false, prepare_only: false, expected_account: None, native_signed_in: true };
        let unconfirmed = execute(&scope, &request).unwrap();
        assert_eq!(unconfirmed["current"]["saved"], false);
        assert_eq!(unconfirmed["supported"], false);
        assert!(unconfirmed["current"]["email"].is_null());
        assert_eq!(unconfirmed["accounts"][0]["active"], false);
        request.expected_account = Some(identity(email(&new)));
        request.prepare_only = true;
        assert_eq!(execute(&scope, &request).unwrap()["current"]["saved"], false);
        request.prepare_only = false;
        assert_eq!(execute(&scope, &request).unwrap()["current"]["saved"], true);
        assert_eq!(load(&root).unwrap().1[0].token(), &new);
        assert_eq!(load(&other_root).unwrap().1[0].token(), &old);
        let different = json!({"id_token_email":"different@example.invalid","token":{"refresh_token":"other"}});
        write(&root.join(LIVE), &different).unwrap();
        request.expected_account = Some(identity(email(&different)));
        assert_eq!(execute(&scope, &request).unwrap()["current"]["saved"], false);
        assert_eq!(load(&root).unwrap().1.len(), 1);
    }

    #[test]
    fn account_preflight_reports_whether_native_restart_is_needed() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let mut request = Request { generation: 1, action: "clear".into(), email: String::new(),
            save_current: false, force: true, prepare_only: true, expected_account: None, native_signed_in: false };
        assert_eq!(execute(&scope, &request).unwrap()["requiresRestart"], false);

        let root = dir.path().join(".gemini");
        let token = json!({"id_token_email":"fixture@example.invalid","token":{"refresh_token":"fixture"}});
        write(&root.join(LIVE), &token).unwrap();
        save(&root, &token, &[]).unwrap();
        request.native_signed_in = true;
        request.expected_account = Some(identity(email(&token)));
        assert_eq!(execute(&scope, &request).unwrap()["requiresRestart"], true);
        request.action = "switch".into();
        request.email = email(&token).to_owned();
        assert_eq!(execute(&scope, &request).unwrap()["requiresRestart"], false);
        assert_eq!(load(&root).unwrap().0, Some(token));
    }

    #[test]
    fn deleting_saved_account_does_not_infer_login_from_a_stale_token() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let root = dir.path().join(".gemini");
        let token = json!({"id_token_email":"fixture@example.invalid","token":{"refresh_token":"fixture"}});
        write(&root.join(LIVE), &token).unwrap();
        save(&root, &token, &[]).unwrap();
        let request = Request { generation: 1, action: "delete".into(), email: email(&token).to_owned(),
            save_current: false, force: false, prepare_only: false, expected_account: None, native_signed_in: false };
        let result = execute(&scope, &request).unwrap();
        assert_eq!(result["success"], true);
        assert_eq!(result["current"]["signedIn"], false);
        assert_eq!(result["supported"], false);
        assert!(result["accounts"].as_array().unwrap().is_empty());
        assert_eq!(load(&root).unwrap().0, Some(token));
    }

    #[test]
    fn responses_exclude_credentials_and_legacy_fields_are_preserved() {
        let token = json!({"id_token_email":"example@example.invalid","auth_method":"oauth",
            "token":{"refresh_token":"fixture-secret"},"writer_id":"old","extra":true});
        let account = SavedAccount {path:PathBuf::from("fixture"),value:json!({"name":"Example","email":"example@example.invalid","token":token})};
        let output = state(Some(account.token()), std::slice::from_ref(&account)).to_string();
        assert!(!output.contains("fixture-secret"));
        assert!(output.contains("example@example.invalid"));
        let restored = clean(account.token().clone());
        assert!(restored.get("writer_id").is_none());
        assert_eq!(restored["extra"], true);
    }
}
