use axum::{extract::State, http::StatusCode, response::IntoResponse, Json};
use serde::{Deserialize, Serialize};
use serde_json::json;
use super::{fs::atomic_save, fs_actions::{open_directory, rename_entry, Stage}, fs_stream::{c_name, open_at, parent_and_name}};
use std::{ffi::OsStr, io::{self, Write}};

static PROJECT_WRITES: std::sync::Mutex<()> = std::sync::Mutex::new(());
use std::{
    collections::HashSet,
    fs,
    path::{Path, PathBuf},
};

// Return the canonical display path only after opening the directory through
// the shared descriptor traversal. Filesystem mutations must open it again.
fn shared_project_directory(root: &Path, input: &Path) -> io::Result<PathBuf> {
    let (_, path, _) = parent_and_name(root, &input.join(".agclio-dir-probe"))?;
    Ok(path)
}

#[derive(Clone)]
pub struct ProjectsState {
    pub home_dir: PathBuf,
    pub projects_dir: PathBuf,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProjectSummary {
    pub name: String,
    pub path: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub is_custom: bool,
}

impl ProjectsState {
    fn custom_projects_file(&self) -> PathBuf {
        self.home_dir.join(".antigem").join("custom_projects.json")
    }

    fn load_custom(&self) -> std::io::Result<Vec<ProjectSummary>> {
        let path = self.custom_projects_file();
        match fs::read_to_string(&path) {
            Ok(body) => {
                if let Ok(entries) = serde_json::from_str::<Vec<ProjectSummary>>(&body) {
                    return Ok(entries);
                }
                let paths: Vec<String> = serde_json::from_str(&body).map_err(std::io::Error::other)?;
                let mut entries = Vec::new();
                for path in paths {
                    let name = Path::new(&path).file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_else(|| path.clone());
                    entries.push(ProjectSummary { name, path, is_custom: true });
                }
                // The former Rust array lost custom names; recover them from
                // legacy registrations if those files still exist.
                for old in self.legacy_projects()? {
                    if let Some(existing) = entries.iter_mut().find(|p| p.path == old.path) {
                        existing.name = old.name;
                    } else { entries.push(old); }
                }
                Ok(entries)
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => self.legacy_projects(),
            Err(e) => Err(e),
        }
    }

    fn legacy_projects(&self) -> std::io::Result<Vec<ProjectSummary>> {
        let mut out = Vec::<ProjectSummary>::new();
        let root = self.projects_dir.canonicalize()?;
        let legacy_home = self.home_dir.join("home");
        for home in [&self.home_dir, &legacy_home] {
            let file = home.join(".antigem/projects.json");
            let body = match fs::read_to_string(&file) {
                Ok(body) => body,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(e) => return Err(e),
            };
            let entries: Vec<ProjectSummary> = serde_json::from_str(&body).map_err(std::io::Error::other)?;
            for mut entry in entries {
                let input = PathBuf::from(&entry.path);
                let relative = input.strip_prefix(&self.projects_dir).or_else(|_| input.strip_prefix(&root))
                    .or_else(|_| input.strip_prefix("/opt/agclio/projects"));
                let Ok(relative) = relative else { continue };
                let candidate = root.join(relative);
                let Ok(path) = shared_project_directory(&root, &candidate) else { continue };
                if !path.is_dir() || path == root { continue }
                entry.path = path.to_string_lossy().into_owned();
                if entry.name.trim().is_empty() { entry.name = path.file_name().unwrap_or_default().to_string_lossy().into_owned(); }
                entry.is_custom = true;
                if !out.iter().any(|p| p.path == entry.path) { out.push(entry); }
            }
        }
        Ok(out)
    }

    fn save_custom(&self, projects: &[ProjectSummary]) -> std::io::Result<()> {
        let path = self.custom_projects_file();
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let body = serde_json::to_string_pretty(projects).map_err(std::io::Error::other)?;
        atomic_save(&path, body.as_bytes())
    }

    pub fn list(&self) -> std::io::Result<Vec<ProjectSummary>> {
        let root = match self.projects_dir.canonicalize() {
            Ok(path) => path,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(error) => return Err(error),
        };
        let mut dirs = Vec::new();
        for entry in fs::read_dir(&root)? {
            let entry = entry?;
            if entry.file_type()?.is_dir() && !entry.file_name().to_string_lossy().starts_with('.') {
                dirs.push(entry.path());
            }
        }
        dirs.sort();

        let mut out = Vec::new();
        let mut seen = HashSet::new();
        for mut item in self.load_custom()? {
            if let Ok(path) = shared_project_directory(&self.projects_dir, Path::new(&item.path)) {
                if path == root { continue; }
                item.path = path.to_string_lossy().into_owned();
                item.is_custom = true;
                if seen.insert(item.path.clone()) { out.push(item); }
            }
        }
        for dir in dirs {
            let path = dir.to_string_lossy().into_owned();
            if seen.insert(path.clone()) {
                let name = dir.file_name().unwrap_or_default().to_string_lossy().into_owned();
                out.push(ProjectSummary { name, path, is_custom: false });
            }
        }
        Ok(out)
    }
}

pub async fn list_projects(State(state): State<ProjectsState>) -> impl IntoResponse {
    match tokio::task::spawn_blocking(move || {
        match state.list() {
            Ok(projects) => (StatusCode::OK, Json(json!({"success":true,"projects":projects,"projectsDir":state.projects_dir}))),
            Err(e) => registry_error(e),
        }
    }).await {
        Ok(response) => response,
        Err(error) => registry_error(std::io::Error::other(error.to_string())),
    }
}

fn registry_error(e: std::io::Error) -> (StatusCode, Json<serde_json::Value>) {
    (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":e.to_string()})))
}

#[derive(Deserialize)]
pub struct ProjectPathReq {
    pub path: String,
    #[serde(default)]
    pub name: String,
}

pub async fn add_project(
    State(state): State<ProjectsState>,
    Json(req): Json<ProjectPathReq>,
) -> impl IntoResponse {
    match tokio::task::spawn_blocking(move || add_project_sync(state, req)).await {
        Ok(response) => response,
        Err(error) => registry_error(io::Error::other(error.to_string())),
    }
}

fn add_project_sync(state: ProjectsState, req: ProjectPathReq) -> (StatusCode, Json<serde_json::Value>) {
    let trimmed = req.path.trim();
    let _guard = PROJECT_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let canonical = match shared_project_directory(&state.projects_dir, Path::new(trimmed)) {
        Ok(path) if path != state.projects_dir.canonicalize().unwrap_or_default() => path,
        _ => return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "directory does not exist"})),
        ),
    };
    let path = canonical.to_string_lossy().into_owned();
    let name = if req.name.trim().is_empty() { canonical.file_name().unwrap_or_default().to_string_lossy().into_owned() }
        else { req.name.trim().to_owned() };
    let mut custom = match state.load_custom() { Ok(v) => v, Err(e) => return registry_error(e) };
    custom.retain(|p| p.path != path && p.path != trimmed);
    custom.insert(0, ProjectSummary { name: name.clone(), path: path.clone(), is_custom: true });
    if let Err(e) = state.save_custom(&custom) { return registry_error(e); }
    (StatusCode::OK, Json(json!({"success":true,"name":name,"path":path})))
}

pub async fn remove_project(
    State(state): State<ProjectsState>,
    Json(req): Json<ProjectPathReq>,
) -> impl IntoResponse {
    match tokio::task::spawn_blocking(move || remove_project_sync(state, req)).await {
        Ok(response) => response,
        Err(error) => registry_error(io::Error::other(error.to_string())),
    }
}

fn remove_project_sync(state: ProjectsState, req: ProjectPathReq) -> (StatusCode, Json<serde_json::Value>) {
    let trimmed = req.path.trim();
    let _guard = PROJECT_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let mut custom = match state.load_custom() { Ok(v) => v, Err(e) => return registry_error(e) };
    custom.retain(|p| p.path != trimmed);
    if let Err(e) = state.save_custom(&custom) {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        );
    }
    (
        StatusCode::OK,
        Json(json!({"success": true, "path": trimmed})),
    )
}

#[derive(Deserialize)]
pub struct CreateProjectReq {
    pub name: String,
    #[serde(default)]
    pub template: String,
    #[serde(default)]
    pub path: Option<String>,
}

pub async fn create_project(
    State(state): State<ProjectsState>,
    Json(req): Json<CreateProjectReq>,
) -> impl IntoResponse {
    match tokio::task::spawn_blocking(move || create_project_sync(state, req)).await {
        Ok(response) => response,
        Err(error) => registry_error(io::Error::other(error.to_string())),
    }
}

fn create_project_sync(state: ProjectsState, req: CreateProjectReq) -> (StatusCode, Json<serde_json::Value>) {
    let name = req.name.trim();
    if name.is_empty()
        || name == "."
        || name == ".."
        || name.contains('/')
        || name.contains('\\')
    {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "invalid project name"})),
        );
    }
    let _guard = PROJECT_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let files: Vec<(&str, String)> = match req.template.as_str() {
        "" | "empty" | "blank" => vec![],
        "python" => vec![("main.py", "def main():\n    print('Hello from Python IDE!')\n\nif __name__ == '__main__':\n    main()\n".into()), ("README.md", format!("# {name}\n"))],
        "node" => vec![("index.js", "console.log('Hello from Node.js IDE!');\n".into()), ("package.json", json!({"name": name, "version": "1.0.0", "main": "index.js"}).to_string())],
        "web" => vec![("index.html", "<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\"><title>Web IDE</title><link rel=\"stylesheet\" href=\"style.css\"></head><body><h1>Hello Web IDE!</h1><script src=\"app.js\"></script></body></html>\n".into()), ("style.css", "body { font-family: sans-serif; padding: 20px; }\n".into()), ("app.js", "console.log('Web App Ready');\n".into())],
        "cpp" => vec![("main.cpp", "#include <iostream>\n\nint main() {\n    std::cout << \"Hello from C++ IDE!\" << std::endl;\n    return 0;\n}\n".into())],
        "kotlin" => vec![("Main.kt", "fun main() {\n    println(\"Hello from Kotlin IDE!\")\n}\n".into())],
        _ => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "unsupported project template"}))),
    };
    let requested = req.path.as_deref().filter(|s| !s.trim().is_empty()).map(PathBuf::from).unwrap_or_else(|| state.projects_dir.clone());
    let target = if requested != state.projects_dir && requested.file_name().and_then(|n| n.to_str()) == Some(name) { requested } else { requested.join(name) };
    let parent = match target.parent().and_then(|p| shared_project_directory(&state.projects_dir, p).ok()) {
        Some(p) if p.is_dir() => p,
        _ => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid shared project parent"}))),
    };
    let dir = parent.join(name);
    let mut custom = match state.load_custom() { Ok(v) => v, Err(e) => return registry_error(e) };
    let published = (|| -> io::Result<()> {
        let parent_fd = open_directory(&state.projects_dir, &parent)?;
        let stage = Stage::new(&parent_fd)?;
        let payload_name = c_name(OsStr::new("project"))?;
        use std::os::fd::AsRawFd;
        if unsafe { libc::mkdirat(stage.dir.as_raw_fd(), payload_name.as_ptr(), 0o755) } != 0 {
            return Err(io::Error::last_os_error());
        }
        let payload = open_at(&stage.dir, OsStr::new("project"), libc::O_RDONLY | libc::O_DIRECTORY, 0)?;
        for (filename, content) in files {
            let mut file = open_at(&payload, OsStr::new(filename), libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o644)?;
            file.write_all(content.as_bytes())?;
            file.sync_all()?;
        }
        payload.sync_all()?;
        rename_entry(&stage.dir, &payload_name, &parent_fd, &c_name(OsStr::new(name))?, false)
    })();
    if let Err(e) = published {
        let status = if e.kind() == io::ErrorKind::AlreadyExists { StatusCode::CONFLICT }
            else if e.kind() == io::ErrorKind::PermissionDenied { StatusCode::FORBIDDEN }
            else { StatusCode::INTERNAL_SERVER_ERROR };
        return (status, Json(json!({"success":false,"error":e.to_string()})));
    }
    let path = dir.to_string_lossy().into_owned();
    if !custom.iter().any(|p| p.path == path) {
        custom.push(ProjectSummary { name: name.to_owned(), path: path.clone(), is_custom: true });
        if let Err(error) = state.save_custom(&custom) {
            // Publication already succeeded. Do not delete a live project
            // that an Agent could have opened while registry persistence failed.
            return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({
                "success":false,"path":path,"error":format!("project created, registry update failed: {error}")
            })));
        }
    }
    (
        StatusCode::OK,
        Json(json!({"success": true, "project": ProjectSummary {
            name: name.to_owned(), path: dir.to_string_lossy().into_owned(),
            is_custom: parent != state.projects_dir.canonicalize().unwrap_or_default(),
        }})),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn first_workspace_get_distinguishes_missing_root_from_broken_root() {
        let home = tempfile::tempdir().unwrap();
        let projects = home.path().join("projects");
        let state = ProjectsState { home_dir: home.path().to_owned(), projects_dir: projects.clone() };
        let app = axum::Router::new()
            .route("/api/projects", axum::routing::get(list_projects))
            .route("/api/projects/add", axum::routing::post(add_project))
            .route("/api/projects/remove", axum::routing::post(remove_project))
            .with_state(state);
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap(); });
        let client = reqwest::Client::new();
        let list_url = format!("{base}/api/projects");
        let first = client.get(&list_url).send().await.unwrap();
        assert_eq!(first.status(), StatusCode::OK, "first launch without a project root");
        assert_eq!(first.json::<serde_json::Value>().await.unwrap()["projects"], json!([]));
        assert!(!projects.exists(), "a read must not create the root");

        fs::write(&projects, b"not a directory").unwrap();
        let broken = client.get(&list_url).send().await.unwrap();
        assert_eq!(broken.status(), StatusCode::INTERNAL_SERVER_ERROR);
        assert_eq!(broken.json::<serde_json::Value>().await.unwrap()["success"], false);

        fs::remove_file(&projects).unwrap();
        let nested = projects.join("a/sub");
        fs::create_dir_all(&nested).unwrap();
        fs::create_dir(projects.join("z")).unwrap();
        fs::create_dir(projects.join(".hidden")).unwrap();
        let add = client.post(format!("{base}/api/projects/add"))
            .json(&json!({"path": nested, "name":"My alias"})).send().await.unwrap();
        assert_eq!(add.status(), StatusCode::OK);
        let loaded = client.get(&list_url).send().await.unwrap().json::<serde_json::Value>().await.unwrap();
        assert_eq!(loaded["projects"].as_array().unwrap().len(), 3);
        assert_eq!(loaded["projects"][0]["name"], "My alias");
        assert_eq!(loaded["projects"][0]["isCustom"], true);
        assert_eq!(loaded["projects"][1]["name"], "a");
        assert_eq!(loaded["projects"][2]["name"], "z");
        let remove = client.post(format!("{base}/api/projects/remove"))
            .json(&json!({"path": nested})).send().await.unwrap();
        assert_eq!(remove.status(), StatusCode::OK);
        let loaded = client.get(&list_url).send().await.unwrap().json::<serde_json::Value>().await.unwrap();
        assert_eq!(loaded["projects"].as_array().unwrap().len(), 2);
        assert!(nested.is_dir(), "unregister does not delete the project");
        server.abort();
    }

    #[tokio::test]
    async fn add_project_resolves_once_and_preserves_custom_name() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path().canonicalize().unwrap();
        let projects = root.join("projects");
        let project = projects.join("sample");
        fs::create_dir_all(&project).unwrap();
        let state = ProjectsState { home_dir: root, projects_dir: projects.clone() };
        let response = add_project(State(state.clone()), Json(ProjectPathReq {
            path: project.to_string_lossy().into_owned(), name: "Custom name".into(),
        })).await.into_response();
        assert_eq!(response.status(), StatusCode::OK);
        assert_eq!(state.list().unwrap()[0].name, "Custom name");
        let root_response = add_project(State(state.clone()), Json(ProjectPathReq {
            path: projects.to_string_lossy().into_owned(), name: String::new(),
        })).await.into_response();
        assert_eq!(root_response.status(), StatusCode::BAD_REQUEST);
        let link = projects.join("alias");
        std::os::unix::fs::symlink(&project, &link).unwrap();
        let link_response = add_project(State(state), Json(ProjectPathReq {
            path: link.to_string_lossy().into_owned(), name: String::new(),
        })).await.into_response();
        assert_eq!(link_response.status(), StatusCode::BAD_REQUEST);
    }
}
