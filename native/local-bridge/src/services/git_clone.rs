//! Clone through the selected runtime; publish only a complete checkout.
use super::{
    fs_actions::{event_line, open_directory, rename_entry, ProgressSender, Stage},
    git::{action_response, is_allowed_git_url, validate_standalone_path},
    git_runtime::{captured, run_owned_live, Binding},
    fs_stream::open_at,
};
use axum::{
    body::Body,
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{ffi::{CString, OsStr}, fs, io, path::Path, sync::Arc};
use tokio::{process::Command, sync::mpsc};

#[derive(Deserialize)]
pub(super) struct CloneRequest {
    url: String,
    #[serde(default)]
    name: String,
    // Original standalone clients supply an absolute destination.
    destination: Option<String>,
}

fn clone_target(request: &CloneRequest, root: &Path) -> Result<(String, String), &'static str> {
    let url = url::Url::parse(request.url.trim()).map_err(|_| "Invalid repository URL")?;
    if url.scheme() != "https" || url.host_str().is_none() || !url.username().is_empty()
        || url.password().is_some() || url.query().is_some() || url.fragment().is_some()
    {
        return Err("Use an HTTPS repository URL without embedded credentials");
    }
    // Preserve the prior Android folder-name contract, including derivation
    // only when the caller did not choose a name.
    let derived = url.path().trim_end_matches('/').rsplit('/').next().unwrap_or("");
    let name = if let Some(dest) = &request.destination {
        let dest = Path::new(dest);
        if !request.name.trim().is_empty() || dest.parent() != Some(root) {
            return Err("Clone destination must be directly under the projects directory");
        }
        dest.file_name().and_then(|s| s.to_str()).ok_or("Invalid repository folder name")?
    } else if !request.name.trim().is_empty() {
        request.name.trim()
    } else {
        derived.strip_suffix(".git").unwrap_or(derived)
    };
    if name.is_empty() || name.len() > 240 || matches!(name, "." | "..")
        || !name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
    {
        return Err("Invalid repository folder name");
    }
    let name = name.to_owned();
    Ok((url.into(), name))
}

fn disconnected() -> io::Error {
    io::Error::new(io::ErrorKind::Interrupted, "Git clone cancelled")
}

async fn clone_bound(
    binding: Arc<Binding>, stamp: Option<&Value>, root: &Path, url: &str, name: &str, tx: &ProgressSender,
) -> io::Result<Value> {
    if tx.is_closed() { return Err(disconnected()); }
    let _environment = binding.lock_environment()?;
    binding.while_current(stamp, || Ok(())).await?;
    let target = root.join(name);
    match fs::symlink_metadata(&target) {
        Ok(_) => return Err(io::Error::new(io::ErrorKind::AlreadyExists, "Destination already exists")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(e),
    }
    let projects = open_directory(root, root)?;
    let stage = Stage::new(&projects)?;
    let dir = stage.path_under(root);
    // CWD maps to the guest through the same scoped binding as all other
    // Git operations. The fixed relative destination avoids host/guest path
    // confusion, and Git's HTTPS credential.helper/askpass still use that HOME.
    let (ok, out, err) = run_owned_live(binding.clone(), dir.to_str().ok_or_else(|| io::Error::other("Invalid projects path"))?,
        &["-c", "protocol.file.allow=never", "-c", "protocol.ext.allow=never",
          "clone", "--progress", "--", url, "checkout"], Some(tx)).await?;
    if !ok {
        return Ok(json!({"success":false,"output":out,
            "error": if err.is_empty() { "Git clone failed" } else { &err }}));
    }
    binding.while_current(stamp, || {
        if tx.is_closed() { return Err(disconnected()); }
        let checkout = open_at(&stage.dir, OsStr::new("checkout"), libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        open_at(&checkout, OsStr::new(".git"), libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        let name = CString::new(name).map_err(io::Error::other)?;
        // No check-and-replace race: a competing clone or symlink wins and
        // remains untouched, even if it arrived after the initial test.
        rename_entry(&stage.dir, &c"checkout".to_owned(), &projects, &name, false)
    }).await?;
    Ok(json!({"success":true, "output":if out.is_empty(){err}else{out}, "clonedPath": target}))
}

pub(super) async fn route(headers: HeaderMap, Json(req): Json<CloneRequest>) -> Response {
    let Some(binding) = captured() else {
        return standalone(req).await;
    };
    let stamp = match binding.capture_clone_stamp(&headers).await {
        Ok(stamp) => stamp,
        Err(error) => return (StatusCode::CONFLICT, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    };
    let root = match binding.shared_root().canonicalize() {
        Ok(root) => root,
        Err(e) => return action_response(Err(e.to_string())),
    };
    let (url, name) = match clone_target(&req, &root) {
        Ok(target) => target,
        Err(error) => return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":error}))).into_response(),
    };
    let streaming = headers.get(header::ACCEPT).and_then(|v| v.to_str().ok()) == Some("application/x-ndjson");
    let (tx, mut rx) = mpsc::channel(32);
    let work = match binding.reserve_work(){Ok(lease)=>lease,Err(e)=>return action_response(Err(e.to_string()))};
    tokio::spawn(async move {
        let _work = work;
        let result = clone_bound(binding, stamp.as_ref(), &root, &url, &name, &tx).await
            .unwrap_or_else(|error| json!({"success":false,"error":error.to_string()}));
        drop(_work);
        let _ = tx.send(event_line(json!({"type":"result","result":result}))).await;
    });
    if !streaming {
        // Keep the old JSON response shape. Dropping this handler also drops
        // the receiver and asks Runtime Core to stop/reap the command.
        while let Some(line) = rx.recv().await {
            if let Ok(event) = serde_json::from_slice::<Value>(&line) {
                if event["type"] == "result" {
                    let result = event["result"].clone();
                    let status = if result["success"] == true { StatusCode::OK } else { StatusCode::UNPROCESSABLE_ENTITY };
                    return (status, Json(result)).into_response();
                }
            }
        }
        return action_response(Err("Git clone result unavailable".into()));
    }
    let stream = futures_util::stream::unfold(rx, |mut rx| async {
        rx.recv().await.map(|line| (Ok::<_, io::Error>(line), rx))
    });
    Response::builder()
        .header(header::CONTENT_TYPE, "application/x-ndjson")
        .header(header::CACHE_CONTROL, "no-store").body(Body::from_stream(stream))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

async fn standalone(req: CloneRequest) -> Response {
    if !is_allowed_git_url(&req.url) {
        return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "Unsupported or invalid git repository URL"}))).into_response();
    }
    let Some(destination) = req.destination else {
        return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":"Clone destination required"}))).into_response();
    };
    if let Err(error) = validate_standalone_path(&destination, true) {
        return (StatusCode::FORBIDDEN, Json(json!({"success":false,"error":error}))).into_response();
    }
    let output = Command::new("git").args(["clone", "--", req.url.trim(), &destination])
        .env("GIT_TERMINAL_PROMPT", "0").kill_on_drop(true).output().await;
    action_response(output.map(|out| (out.status.success(), String::from_utf8_lossy(&out.stdout).into_owned(),
        String::from_utf8_lossy(&out.stderr).into_owned())).map_err(|e| e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn managed_clone_targets_respect_the_android_folder_and_credential_contract() {
        let root = Path::new("/opt/agclio/projects");
        let request = |url: &str, name: &str, destination: Option<&str>| CloneRequest {
            url: url.into(), name: name.into(), destination: destination.map(str::to_owned),
        };
        let remote = "https://example.invalid/owner/alpha.git";
        assert_eq!(clone_target(&request(remote, "", None), root).unwrap().1, "alpha");
        assert_eq!(clone_target(&request(remote, "test-2", None), root).unwrap().1, "test-2");
        assert!(clone_target(&request(remote, "../outside", None), root).is_err());
        assert!(clone_target(&request(remote, "", Some("/tmp/x")), root).is_err());
        assert!(clone_target(&request("https://token@example.invalid/alpha.git", "", None), root).is_err());
        assert!(clone_target(&request("https://example.invalid/a.git?q=secret", "", None), root).is_err());
        assert!(clone_target(&request("ext::unexpected", "alpha", None), root).is_err());
    }
}
