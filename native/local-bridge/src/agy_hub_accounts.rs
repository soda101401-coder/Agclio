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
const LIVE_UNIFIED: &str = "antigravity-cli/antigravity-oauth-token-unified";
const LIVE_CANDIDATES: &[&str] = &[
    LIVE_UNIFIED,
    "antigravity-cli/antigravity-oauth-token",
    "antigravity-oauth-token-unified",
    "antigravity-oauth-token",
    LIVE,
];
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
    profile: String,
}
impl AccountScope {
    pub(crate) fn new(home: PathBuf) -> io::Result<Self> {
        Self::for_profile(home, "default".to_owned())
    }

    pub(crate) fn for_profile(home: PathBuf, profile: String) -> io::Result<Self> {
        let _ = directory(&home, false)?;
        Ok(Self { home, profile })
    }

    pub(crate) fn profile(&self) -> &str {
        &self.profile
    }
    fn root(&self) -> io::Result<PathBuf> {
        let _ = directory(&self.home, false)?;
        if self.profile.is_empty() || self.profile == "default" {
            Ok(self.home.join(".gemini"))
        } else {
            let slug = hex::encode(&Sha256::digest(self.profile.as_bytes())[..8]);
            Ok(self.home.join(".gemini").join("profiles").join(slug))
        }
    }
    pub(crate) fn live_token_stamp(&self) -> Option<(u64, i64, i64, u64)> {
        use std::os::unix::fs::MetadataExt;
        let root = self.root().ok()?;
        let path = resolve_live_path(&root).ok()??;
        let meta = fs::symlink_metadata(path).ok()?;
        Some((meta.ino(), meta.mtime(), meta.mtime_nsec(), meta.size()))
    }
}

fn resolve_live_path(root: &Path) -> io::Result<Option<PathBuf>> {
    for rel in LIVE_CANDIDATES {
        let candidate = root.join(rel);
        match fs::symlink_metadata(&candidate) {
            Ok(_) => return Ok(Some(candidate)),
            Err(e) if absent(&e) => continue,
            Err(e) => return Err(e),
        }
    }
    Ok(None)
}

fn preferred_live_path(root: &Path) -> io::Result<PathBuf> {
    if let Some(existing) = resolve_live_path(root)? {
        return Ok(existing);
    }
    let unified_dir = root.join("antigravity-cli");
    if unified_dir.metadata().is_ok_and(|meta| meta.is_dir()) {
        return Ok(root.join(LIVE_UNIFIED));
    }
    Ok(root.join(LIVE))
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
    #[serde(default, alias = "profilePictureUrl")]
    avatar_url: Option<String>,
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
fn email(value: &Value) -> &str {
    [
        value["id_token_email"].as_str(),
        value["email"].as_str(),
        value["account"]["email"].as_str(),
    ]
    .into_iter()
    .flatten()
    .map(str::trim)
    .find(|s| !s.is_empty())
    .unwrap_or("")
}
fn avatar_url(value: &Value) -> Option<&str> {
    [
        value["avatarUrl"].as_str(),
        value["profilePictureUrl"].as_str(),
        value["picture"].as_str(),
        value["id_token_picture"].as_str(),
        value["token"]["avatarUrl"].as_str(),
        value["token"]["profilePictureUrl"].as_str(),
        value["token"]["picture"].as_str(),
        value["token"]["id_token_picture"].as_str(),
    ]
    .into_iter()
    .flatten()
    .map(str::trim)
    .find(|s| !s.is_empty() && *s != "null")
}
fn identity(value: &str) -> String { hex::encode(Sha256::digest(value.trim().to_lowercase().as_bytes())) }
fn key(value: &Value) -> Option<&str> {
    let inner = &value["token"];
    ["refresh_token", "access_token"]
        .into_iter()
        .find_map(|field| inner[field].as_str().filter(|s| !s.is_empty()))
        .or_else(|| {
            ["refresh_token", "access_token"]
                .into_iter()
                .find_map(|field| value[field].as_str().filter(|s| !s.is_empty()))
        })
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

#[derive(Default)]
struct BackupIssues {
    partial: bool,
    save_blocked: bool,
}

impl BackupIssues {
    fn report(&self, mut state: Value) -> Value {
        if self.partial { state["partial"] = json!(true); }
        if self.save_blocked { state["current"]["saveBlocked"] = json!(true); }
        state
    }
}

fn load(root: &Path) -> io::Result<(Option<PathBuf>, Option<Value>, Vec<SavedAccount>, BackupIssues)> {
    match directory(root, false) {
        Ok(_) => {}, Err(e) if absent(&e) => return Ok((None, None, vec![], BackupIssues::default())), Err(e) => return Err(e),
    }
    let live_path = resolve_live_path(root)?;
    let live = match live_path.as_deref() {
        Some(path) => read(path)?,
        None => None,
    };
    if live.as_ref().is_some_and(|v| !valid_token(v)) { return Err(invalid()); }
    let dir = root.join(SAVED);
    match directory(&dir, false) {
        Ok(_) => {}, Err(e) if absent(&e) => return Ok((live_path, live, vec![], BackupIssues::default())), Err(e) => return Err(e),
    }

    // A damaged backup is not a sign-out. Keep it untouched, and exclude
    // every claimant of a conflicting identity, regardless of directory order.
    let mut saved = Vec::new();
    let mut rejected = std::collections::HashSet::new();
    let mut count = 0;
    for entry in fs::read_dir(&dir)? {
        let path = entry?.path();
        if path.extension().and_then(|v| v.to_str()) != Some("json") { continue; }
        count += 1;
        if count > MAX_ACCOUNTS { return Err(invalid()); }
        let value = match read(&path) {
            Ok(Some(value)) => value,
            Ok(None) => Value::Null,
            Err(e) if e.kind() == io::ErrorKind::InvalidData => Value::Null,
            Err(e) => return Err(e),
        };
        let account = SavedAccount { path, value };
        let addr = account.email();
        let inner = email(account.token());
        if !valid_token(account.token()) || addr.is_empty() || !addr.eq_ignore_ascii_case(inner) ||
            saved.iter().any(|other: &SavedAccount| other.email().eq_ignore_ascii_case(addr)) {
            for name in [addr, inner] {
                if !name.is_empty() { rejected.insert(identity(name)); }
            }
            // Both the old email.json and the current hash.json can reserve an
            // identity even if the payload is unreadable. Never use a filename to sign in.
            if let Some(stem) = account.path.file_stem().and_then(|s| s.to_str()) {
                if stem.contains('@') { rejected.insert(identity(stem)); }
                if stem.len() == 64 { rejected.insert(stem.to_ascii_lowercase()); }
            }
            continue;
        }
        saved.push(account);
    }
    saved.retain(|v| !rejected.contains(&identity(v.email())));
    saved.sort_by_key(|v| text(&v.value, "name").to_lowercase());
    let partial = saved.len() != count;
    let mut save_blocked = false;
    if let Some(addr) = live.as_ref().map(email) {
        let id = identity(addr);
        let existing = saved.iter().any(|v| v.email().eq_ignore_ascii_case(addr));
        save_blocked = rejected.contains(&id) || (!existing &&
            (count == MAX_ACCOUNTS || dir.join(format!("{id}.json")).try_exists()?));
    }
    Ok((live_path, live, saved, BackupIssues { partial, save_blocked }))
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

fn save(root: &Path, live: &Value, saved: &[SavedAccount], avatar: Option<&str>) -> io::Result<()> {
    let addr = email(live);
    if addr.is_empty() { return Err(invalid()); }
    let old = saved.iter().find(|v| v.email().eq_ignore_ascii_case(addr));
    let dir = root.join(SAVED);
    directory(&dir, true)?;
    let path = old.map(|v| v.path.clone()).unwrap_or_else(|| dir.join(format!("{}.json", identity(addr))));
    // A new name collision must never overwrite an unrelated stored account.
    if old.is_none() {
        match fs::symlink_metadata(&path) {
            Err(e) if absent(&e) => {}
            Err(e) => return Err(e),
            Ok(_) => return Err(invalid()),
        }
    }
    let name = old.map(|v| text(&v.value, "name")).filter(|s| !s.is_empty()).unwrap_or(addr);
    let used = old.and_then(|v| v.value["usedAt"].as_i64()).filter(|v| *v != 0).unwrap_or_else(now);
    let resolved_avatar = avatar
        .map(str::trim)
        .filter(|s| !s.is_empty() && *s != "null")
        .or_else(|| avatar_url(live))
        .or_else(|| old.and_then(|v| avatar_url(&v.value)));
    let mut record = json!({"name":name,"email":addr,"savedAt":now(),"usedAt":used,"token":clean(live.clone())});
    if let Some(url) = resolved_avatar {
        record["avatarUrl"] = json!(url);
        record["profilePictureUrl"] = json!(url);
    }
    write(&path, &record)
}

fn is_saved(live: &Value, saved: &[SavedAccount]) -> bool { saved.iter().any(|v| same_login(live, v.token())) }
fn state(live: Option<&Value>, saved: &[SavedAccount]) -> Value {
    let current = match live {
        Some(v) => {
            let addr = email(v);
            let matched_saved = saved.iter().find(|s| s.email().eq_ignore_ascii_case(addr));
            let resolved_avatar = avatar_url(v).or_else(|| matched_saved.and_then(|s| avatar_url(&s.value)));
            let mut obj = json!({"signedIn":true,"email":addr,"authMethod":text(v,"auth_method"),"saved":is_saved(v,saved)});
            if let Some(url) = resolved_avatar {
                obj["avatarUrl"] = json!(url);
                obj["profilePictureUrl"] = json!(url);
            }
            obj
        }
        None => json!({"signedIn":false}),
    };
    let accounts: Vec<_> = saved.iter().map(|v| {
        let mut obj = json!({
            "name":text(&v.value,"name"),"email":v.email(),"authMethod":text(v.token(),"auth_method"),
            "savedAt":v.value["savedAt"].as_i64().unwrap_or(0),"usedAt":v.value["usedAt"].as_i64().unwrap_or(0),
            "active":live.is_some_and(|l| same_login(l,v.token()))
        });
        if let Some(url) = avatar_url(&v.value).or_else(|| avatar_url(v.token())) {
            obj["avatarUrl"] = json!(url);
            obj["profilePictureUrl"] = json!(url);
        }
        obj
    }).collect();
    json!({"success":true,"supported":live.is_some() || !saved.is_empty(),"current":current,"accounts":accounts})
}

fn native_state(live: Option<&Value>, saved: &[SavedAccount], request: &Request) -> Value {
    let mut result = state(live, saved);
    let verified = live.is_some_and(|v| !email(v).is_empty() &&
        request.expected_account.as_deref() == Some(identity(email(v)).as_str()));
    if request.native_signed_in != live.is_some() || (request.native_signed_in && !verified) {
        // Keep saved-account management unlocked whenever saved accounts exist.
        result["supported"] = json!(!saved.is_empty());
        let mut current = json!({
            "signedIn": request.native_signed_in,
            "saved": false,
            "mismatch": true,
            "error": "原生认证与本地账户文件不一致"
        });
        if let Some(url) = request.avatar_url.as_deref().map(str::trim).filter(|s| !s.is_empty() && *s != "null") {
            current["avatarUrl"] = json!(url);
            current["profilePictureUrl"] = json!(url);
        }
        result["current"] = current;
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
    let (live_path, live, saved, issues) = load(&root)?;
    let target = saved.iter().find(|v| v.email().eq_ignore_ascii_case(request.email.trim()));
    let verified = live.as_ref().is_some_and(|v| !email(v).is_empty() &&
        request.expected_account.as_deref() == Some(identity(email(v)).as_str()));
    let reread_live = || -> io::Result<Option<Value>> {
        match live_path.as_deref() {
            Some(path) => read(path),
            None => match resolve_live_path(&root)? {
                Some(path) => read(&path),
                None => Ok(None),
            },
        }
    };
    match request.action.as_str() {
        "state" => {
            // Maintain only an explicitly saved account, and only after the
            // running CLI confirms its identity. Never write the live login.
            if request.native_signed_in && verified && !request.prepare_only && !issues.save_blocked {
                if let Some(value) = live.as_ref() {
                    if !is_saved(value, &saved) &&
                        saved.iter().any(|v| v.email().eq_ignore_ascii_case(email(value))) &&
                        reread_live()?.as_ref() == Some(value) {
                        save(&root, value, &saved, request.avatar_url.as_deref())?;
                        let (_, live, saved, issues) = load(&root)?;
                        return Ok(issues.report(native_state(live.as_ref(), &saved, request)));
                    }
                }
            }
            return Ok(issues.report(native_state(live.as_ref(), &saved, request)));
        },
        "save" => {
            if !request.native_signed_in || !verified { return Ok(failure("native_account_unconfirmed")); }
            if issues.save_blocked { return Ok(failure("agy_saved_account_conflict")); }
            if reread_live()? != live { return Ok(failure("account_changed")); }
            save(&root, live.as_ref().ok_or_else(invalid)?, &saved, request.avatar_url.as_deref())?;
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
                return Ok(issues.report(current));
            }
            if issues.save_blocked { return Ok(failure("agy_saved_account_conflict")); }
            if let Some(value) = live.as_ref() {
                if !is_saved(value, &saved) && !request.save_current && !request.force {
                    return Ok(json!({"success":false,"error":"current_not_saved","email":email(value)}));
                }
            }
            if request.prepare_only {
                let mut current = native_state(live.as_ref(), &saved, request);
                current["requiresRestart"] = json!(true);
                return Ok(issues.report(current));
            }
            if let Some(value) = live.as_ref() {
                if request.save_current && !is_saved(value, &saved) {
                    save(&root, value, &saved, request.avatar_url.as_deref())?;
                }
            }
            // Re-read the live file before replacement. Token refresh by an
            // external process is not a reason to overwrite a new login.
            if reread_live()? != live { return Ok(failure("account_changed")); }
            if let Some(target) = target.filter(|_| request.action == "switch") {
                let destination = match live_path {
                    Some(path) => path,
                    None => preferred_live_path(&root)?,
                };
                write(&destination, &clean(target.token().clone()))?;
                // Last-used metadata is secondary; failure must not retry a
                // replacement which has already committed.
                let mut value = target.value.clone();
                value["usedAt"] = json!(now());
                let _ = write(&target.path, &value);
            } else {
                for rel in LIVE_CANDIDATES {
                    remove(&root.join(rel))?;
                }
            }
        }
        _ => return Ok(failure("unknown_account_action")),
    }
    let (_, live, saved, issues) = load(&root)?;
    Ok(issues.report(if request.replaces_live() { state(live.as_ref(), &saved) }
        else { native_state(live.as_ref(), &saved, request) }))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn verified_request(action: &str, live: &Value) -> Request {
        Request { generation: 1, action: action.into(), email: String::new(), save_current: false,
            force: false, prepare_only: false, expected_account: Some(identity(email(live))), native_signed_in: true, avatar_url: None }
    }

    #[test]
    fn damaged_backup_does_not_block_a_verified_save_or_reload() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let root = scope.root().unwrap();
        let live = json!({"id_token_email":"new@example.invalid","token":{"refresh_token":"current-secret"}});
        write(&root.join(LIVE), &live).unwrap();
        let other = json!({"id_token_email":"other@example.invalid","token":{"refresh_token":"other-secret"}});
        save(&root, &other, &[], None).unwrap();
        let broken = root.join(SAVED).join("damaged.json");
        fs::write(&broken, b"invalid fixture").unwrap();
        let mut req = verified_request("state", &live);
        let before = execute(&scope, &req).unwrap();
        assert_eq!(before["accounts"].as_array().unwrap().len(), 1);
        assert_eq!(before["partial"], true);
        assert_eq!(before["current"]["saved"], false);
        req.action = "save".into();
        req.expected_account = Some(identity(email(&other)));
        assert_eq!(execute(&scope, &req).unwrap()["error"], "native_account_unconfirmed");
        req.expected_account = Some(identity(email(&live)));
        assert_eq!(execute(&scope, &req).unwrap()["current"]["saved"], true);
        req.action = "state".into();
        let after = execute(&scope, &req).unwrap();
        assert_eq!(after["accounts"].as_array().unwrap().len(), 2);
        assert_eq!(after["current"]["saved"], true);
        assert!(!after.to_string().contains("secret"));
        assert_eq!(fs::read(&broken).unwrap(), b"invalid fixture");
        assert_eq!(read(&root.join(LIVE)).unwrap(), Some(live));
    }

    #[test]
    fn conflicting_backups_are_never_chosen_or_replaced() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let root = scope.root().unwrap();
        let live = json!({"id_token_email":"a@example.invalid","token":{"refresh_token":"current"}});
        write(&root.join(LIVE), &live).unwrap();
        let old = json!({"email":"A@example.invalid","token":{
            "id_token_email":"a@example.invalid","token":{"refresh_token":"old"}}});
        let path = root.join(SAVED).join("one.json");
        write(&path, &old).unwrap();
        let duplicate = root.join(SAVED).join("two.json");
        let mut req = verified_request("state", &live);
        for conflict in [old.clone(), json!({"email":"someone@example.invalid","token":old["token"]}),
            json!({"email":"a@example.invalid","token":{}})] {
            write(&duplicate, &conflict).unwrap();
            req.action = "state".into();
            let state = execute(&scope, &req).unwrap();
            assert_eq!(state["partial"], true);
            assert_eq!(state["current"]["saveBlocked"], true);
            assert!(state["accounts"].as_array().unwrap().is_empty());
            req.email = email(&live).to_string();
            for action in ["save", "switch", "delete"] {
                req.action = action.into();
                assert_eq!(execute(&scope, &req).unwrap()["success"], false);
            }
            req.action = "clear".into();
            req.save_current = true;
            assert_eq!(execute(&scope, &req).unwrap()["success"], false);
            assert_eq!(read(&path).unwrap().as_ref(), Some(&old));
            assert_eq!(read(&duplicate).unwrap().as_ref(), Some(&conflict));
            assert_eq!(read(&root.join(LIVE)).unwrap().as_ref(), Some(&live));
            assert_eq!(fs::read_dir(root.join(SAVED)).unwrap().count(), 2);
        }
    }

    #[test]
    fn empty_backup_at_current_destination_is_not_overwritten() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let root = scope.root().unwrap();
        let live = json!({"id_token_email":"a@example.invalid","token":{"refresh_token":"current"}});
        write(&root.join(LIVE), &live).unwrap();
        directory(&root.join(SAVED), true).unwrap();
        let path = root.join(SAVED).join(format!("{}.json", identity(email(&live))));
        fs::write(&path, b" ").unwrap();
        assert_eq!(execute(&scope, &verified_request("save", &live)).unwrap()["success"], false);
        assert_eq!(fs::read(&path).unwrap(), b" ");
    }

    #[test]
    fn unreadable_legacy_copy_reserves_its_identity() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let root = scope.root().unwrap();
        let live = json!({"id_token_email":"a@example.invalid","token":{"refresh_token":"current"}});
        write(&root.join(LIVE), &live).unwrap();
        directory(&root.join(SAVED), true).unwrap();
        let old = root.join(SAVED).join("A@example.invalid.json");
        fs::write(&old, b"truncated").unwrap();
        assert_eq!(execute(&scope, &verified_request("save", &live)).unwrap()["success"], false);
        assert_eq!(fs::read(&old).unwrap(), b"truncated");
        assert_eq!(fs::read_dir(root.join(SAVED)).unwrap().count(), 1);
    }

    #[test]
    fn saved_account_query_reports_only_safe_error_categories() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join(".gemini");
        fs::create_dir(&root).unwrap();
        fs::write(root.join(LIVE), b"invalid fixture").unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let request = Request { generation: 1, action: "state".into(), email: String::new(),
            save_current: false, force: false, prepare_only: false, expected_account: None, native_signed_in: true, avatar_url: None };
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
        save(&root, &old, &[], None).unwrap();
        write(&other_root.join(LIVE), &old).unwrap();
        save(&other_root, &old, &[], None).unwrap();
        write(&root.join(LIVE), &new).unwrap();
        let scope = AccountScope::new(home).unwrap();
        let mut request = Request { generation: 1, action: "state".into(), email: String::new(),
            save_current: false, force: false, prepare_only: false, expected_account: None, native_signed_in: true, avatar_url: None };
        let unconfirmed = execute(&scope, &request).unwrap();
        assert_eq!(unconfirmed["current"]["saved"], false);
        assert_eq!(unconfirmed["supported"], true);
        assert_eq!(unconfirmed["current"]["mismatch"], true);
        assert!(unconfirmed["current"]["email"].is_null());
        assert_eq!(unconfirmed["accounts"][0]["active"], false);
        request.expected_account = Some(identity(email(&new)));
        request.prepare_only = true;
        assert_eq!(execute(&scope, &request).unwrap()["current"]["saved"], false);
        request.prepare_only = false;
        assert_eq!(execute(&scope, &request).unwrap()["current"]["saved"], true);
        assert_eq!(load(&root).unwrap().2[0].token(), &new);
        assert_eq!(load(&other_root).unwrap().2[0].token(), &old);
        let different = json!({"id_token_email":"different@example.invalid","token":{"refresh_token":"other"}});
        write(&root.join(LIVE), &different).unwrap();
        request.expected_account = Some(identity(email(&different)));
        assert_eq!(execute(&scope, &request).unwrap()["current"]["saved"], false);
        assert_eq!(load(&root).unwrap().2.len(), 1);
    }

    #[test]
    fn account_preflight_reports_whether_native_restart_is_needed() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let mut request = Request { generation: 1, action: "clear".into(), email: String::new(),
            save_current: false, force: true, prepare_only: true, expected_account: None, native_signed_in: false, avatar_url: None };
        assert_eq!(execute(&scope, &request).unwrap()["requiresRestart"], false);

        let root = dir.path().join(".gemini");
        let token = json!({"id_token_email":"fixture@example.invalid","token":{"refresh_token":"fixture"}});
        write(&root.join(LIVE), &token).unwrap();
        save(&root, &token, &[], None).unwrap();
        request.native_signed_in = true;
        request.expected_account = Some(identity(email(&token)));
        assert_eq!(execute(&scope, &request).unwrap()["requiresRestart"], true);
        request.action = "switch".into();
        request.email = email(&token).to_owned();
        assert_eq!(execute(&scope, &request).unwrap()["requiresRestart"], false);
        assert_eq!(load(&root).unwrap().1, Some(token));
    }

    #[test]
    fn deleting_saved_account_does_not_infer_login_from_a_stale_token() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let root = dir.path().join(".gemini");
        let token = json!({"id_token_email":"fixture@example.invalid","token":{"refresh_token":"fixture"}});
        write(&root.join(LIVE), &token).unwrap();
        save(&root, &token, &[], None).unwrap();
        let request = Request { generation: 1, action: "delete".into(), email: email(&token).to_owned(),
            save_current: false, force: false, prepare_only: false, expected_account: None, native_signed_in: false, avatar_url: None };
        let result = execute(&scope, &request).unwrap();
        assert_eq!(result["success"], true);
        assert_eq!(result["current"]["signedIn"], false);
        assert_eq!(result["supported"], false);
        assert!(result["accounts"].as_array().unwrap().is_empty());
        assert_eq!(load(&root).unwrap().1, Some(token));
    }

    #[test]
    fn unified_token_path_and_avatar_projection_work() {
        let dir = tempfile::tempdir().unwrap();
        let scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let root = scope.root().unwrap();
        let unified_path = root.join(LIVE_UNIFIED);
        let live = json!({
            "email": "unified@example.invalid",
            "picture": "https://example.invalid/avatar.png",
            "refresh_token": "unified-secret"
        });
        write(&unified_path, &live).unwrap();
        assert!(scope.live_token_stamp().is_some());

        let mut req = verified_request("save", &live);
        let saved_state = execute(&scope, &req).unwrap();
        assert_eq!(saved_state["success"], true);
        assert_eq!(saved_state["current"]["avatarUrl"], "https://example.invalid/avatar.png");
        assert_eq!(saved_state["current"]["profilePictureUrl"], "https://example.invalid/avatar.png");
        assert_eq!(saved_state["accounts"][0]["avatarUrl"], "https://example.invalid/avatar.png");
        assert_eq!(saved_state["accounts"][0]["profilePictureUrl"], "https://example.invalid/avatar.png");

        req.action = "clear".into();
        let cleared = execute(&scope, &req).unwrap();
        assert_eq!(cleared["success"], true);
        assert_eq!(cleared["current"]["signedIn"], false);
        assert!(!unified_path.exists());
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

    #[test]
    fn non_default_profiles_use_isolated_roots_and_stamps() {
        let dir = tempfile::tempdir().unwrap();
        let default_scope = AccountScope::new(dir.path().to_path_buf()).unwrap();
        let work_scope = AccountScope::for_profile(dir.path().to_path_buf(), "work".into()).unwrap();
        let personal_scope = AccountScope::for_profile(dir.path().to_path_buf(), "personal".into()).unwrap();
        assert_eq!(default_scope.root().unwrap(), dir.path().join(".gemini"));
        assert_ne!(work_scope.root().unwrap(), default_scope.root().unwrap());
        assert_ne!(work_scope.root().unwrap(), personal_scope.root().unwrap());
        let token = json!({"id_token_email":"work@example.invalid","token":{"refresh_token":"r-work"}});
        write(&work_scope.root().unwrap().join(LIVE), &token).unwrap();
        assert!(work_scope.live_token_stamp().is_some());
        assert!(personal_scope.live_token_stamp().is_none());
        assert!(default_scope.live_token_stamp().is_none());
    }
}
