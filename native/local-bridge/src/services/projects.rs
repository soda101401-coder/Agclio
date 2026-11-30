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
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub is_custom: bool,
}

impl ProjectsState {
    fn custom_projects_file(&self) -> PathBuf {
        self.home_dir.join(".antigem").join("custom_projects.json")
    }

    fn load_custom(&self) -> Vec<String> {
        let path = self.custom_projects_file();
        fs::read_to_string(path)
            .ok()
            .and_then(|s| serde_json::from_str::<Vec<String>>(&s).ok())
            .unwrap_or_default()
    }

    fn save_custom(&self, paths: &[String]) -> std::io::Result<()> {
        let path = self.custom_projects_file();
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let body = serde_json::to_string_pretty(paths)
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e))?;
        atomic_save(&path, body.as_bytes())
    }

    pub fn list(&self) -> Vec<ProjectSummary> {
        let mut out = Vec::new();
        let mut seen = HashSet::new();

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

        for custom in self.load_custom() {
            let p = PathBuf::from(&custom);
            if shared_project_path(&self.projects_dir, &p).map(|p| p.is_dir()).unwrap_or(false) && seen.insert(custom.clone()) {
                let name = p
                    .file_name()
                    .map(|n| n.to_string_lossy().into_owned())
                    .unwrap_or_else(|| custom.clone());
                out.push(ProjectSummary {
                    name,
                    path: custom,
                    is_custom: true,
                });
            }
        }
        out
    }
}

pub async fn list_projects(State(state): State<ProjectsState>) -> impl IntoResponse {
    let projects = state.list();
    Json(json!({
        "success": true,
        "projects": projects,
        "projectsDir": state.projects_dir.to_string_lossy(),
    }))
}

#[derive(Deserialize)]
pub struct ProjectPathReq {
    pub path: String,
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
    let mut custom = state.load_custom();
    if !custom.iter().any(|p| p == trimmed) {
        custom.push(trimmed.to_owned());
        if let Err(e) = state.save_custom(&custom) {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(json!({"success": false, "error": e.to_string()})),
            );
        }
    }
    (
        StatusCode::OK,
        Json(json!({"success": true, "projects": state.list()})),
    )
}

pub async fn remove_project(
    State(state): State<ProjectsState>,
    Json(req): Json<ProjectPathReq>,
) -> impl IntoResponse {
    let trimmed = req.path.trim();
    let _guard = PROJECT_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let mut custom = state.load_custom();
    custom.retain(|p| p != trimmed);
    if let Err(e) = state.save_custom(&custom) {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        );
    }
    (
        StatusCode::OK,
        Json(json!({"success": true, "projects": state.list()})),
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
        let mut custom = state.load_custom();
        let path = dir.to_string_lossy().into_owned();
        if !custom.contains(&path) {
            custom.push(path);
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
