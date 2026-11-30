use axum::{extract::State, http::StatusCode, response::IntoResponse, Json};
use serde::{Deserialize, Serialize};
use serde_json::json;
use super::fs::{atomic_save, shared_project_path};
use std::io::Write;

static PROJECT_WRITES: std::sync::Mutex<()> = std::sync::Mutex::new(());
use std::{
    collections::HashSet,
    fs,
    path::{Path, PathBuf},
};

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
                let Ok(path) = shared_project_path(&root, &candidate) else { continue };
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

    fn load_for_write(&self) -> std::io::Result<Vec<ProjectSummary>> {
        self.load_custom()
    }

    pub fn list(&self) -> std::io::Result<Vec<ProjectSummary>> {
        let mut out = Vec::new();
        let mut seen = HashSet::new();
        for mut item in self.load_custom()? {
            if let Ok(path) = shared_project_path(&self.projects_dir, Path::new(&item.path)) {
                if !path.is_dir() || path == self.projects_dir.canonicalize()? { continue; }
                item.path = path.to_string_lossy().into_owned();
                item.is_custom = true;
                if seen.insert(item.path.clone()) { out.push(item); }
            }
        }

        if let Ok(entries) = fs::read_dir(&self.projects_dir) {
            let mut dirs: Vec<PathBuf> = entries
                .flatten()
                .map(|e| e.path())
                .filter(|p| {
                    fs::symlink_metadata(p).map(|m| m.is_dir()).unwrap_or(false)
                        && !p
                            .file_name()
                            .and_then(|n| n.to_str())
                            .unwrap_or("")
                            .starts_with('.')
                })
                .collect();
            dirs.sort();
            for p in dirs {
                let s = p.to_string_lossy().into_owned();
                if seen.insert(s.clone()) {
                    let name = p
                        .file_name()
                        .map(|n| n.to_string_lossy().into_owned())
                        .unwrap_or_else(|| s.clone());
                    out.push(ProjectSummary {
                        name,
                        path: s,
                        is_custom: false,
                    });
                }
            }
        }

        Ok(out)
    }
}

pub async fn list_projects(State(state): State<ProjectsState>) -> impl IntoResponse {
    match state.list() {
        Ok(projects) => (StatusCode::OK, Json(json!({"success":true,"projects":projects,"projectsDir":state.projects_dir}))),
        Err(e) => registry_error(e),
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
    let trimmed = req.path.trim();
    let _guard = PROJECT_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    if !shared_project_path(&state.projects_dir, Path::new(trimmed)).map(|p| p.is_dir() && p != state.projects_dir.canonicalize().unwrap_or_default()).unwrap_or(false) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "directory does not exist"})),
        );
    }
    let canonical = match shared_project_path(&state.projects_dir, Path::new(trimmed)) {
        Ok(p) => p, Err(e) => return registry_error(e),
    };
    let path = canonical.to_string_lossy().into_owned();
    let name = if req.name.trim().is_empty() { canonical.file_name().unwrap_or_default().to_string_lossy().into_owned() }
        else { req.name.trim().to_owned() };
    let mut custom = match state.load_for_write() { Ok(v) => v, Err(e) => return registry_error(e) };
    custom.retain(|p| p.path != path && p.path != trimmed);
    custom.insert(0, ProjectSummary { name: name.clone(), path: path.clone(), is_custom: true });
    if let Err(e) = state.save_custom(&custom) { return registry_error(e); }
    (StatusCode::OK, Json(json!({"success":true,"name":name,"path":path})))
}

pub async fn remove_project(
    State(state): State<ProjectsState>,
    Json(req): Json<ProjectPathReq>,
) -> impl IntoResponse {
    let trimmed = req.path.trim();
    let _guard = PROJECT_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let mut custom = match state.load_for_write() { Ok(v) => v, Err(e) => return registry_error(e) };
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
    let parent = match target.parent().and_then(|p| shared_project_path(&state.projects_dir, p).ok()) {
        Some(p) if p.is_dir() => p,
        _ => return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid shared project parent"}))),
    };
    let dir = parent.join(name);
    if let Err(e) = fs::create_dir(&dir) {
        let status = if e.kind() == std::io::ErrorKind::AlreadyExists { StatusCode::CONFLICT } else { StatusCode::INTERNAL_SERVER_ERROR };
        return (status, Json(json!({"success": false, "error": e.to_string()})));
    }
    let mut created = Vec::new();
    let result: std::io::Result<()> = (|| {
        for (filename, content) in files {
            let path = dir.join(filename);
            let mut file = fs::OpenOptions::new().write(true).create_new(true).open(&path)?;
            created.push(path);
            file.write_all(content.as_bytes())?;
            file.sync_all()?;
        }
        let mut custom = state.load_for_write()?;
        let path = dir.to_string_lossy().into_owned();
        if !custom.iter().any(|p| p.path == path) {
            custom.push(ProjectSummary { name: name.to_owned(), path, is_custom: true });
            state.save_custom(&custom)?;
        }
        Ok(())
    })();
    if let Err(e) = result {
        for path in created { let _ = fs::remove_file(path); }
        let _ = fs::remove_dir(&dir);
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success": false, "error": e.to_string()})));
    }
    (
        StatusCode::OK,
        Json(json!({"success": true, "project": ProjectSummary {
            name: name.to_owned(), path: dir.to_string_lossy().into_owned(),
            is_custom: parent != state.projects_dir.canonicalize().unwrap_or_default(),
        }})),
    )
}
