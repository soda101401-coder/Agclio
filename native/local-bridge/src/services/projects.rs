use axum::{extract::State, http::StatusCode, response::IntoResponse, Json};
use serde::{Deserialize, Serialize};
use serde_json::json;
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
        fs::write(path, body)
    }

    pub fn list(&self) -> Vec<ProjectSummary> {
        let mut out = Vec::new();
        let mut seen = HashSet::new();

        if let Ok(entries) = fs::read_dir(&self.projects_dir) {
            let mut dirs: Vec<PathBuf> = entries
                .flatten()
                .map(|e| e.path())
                .filter(|p| {
                    p.is_dir()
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
            if p.is_dir() && seen.insert(custom.clone()) {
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
    if trimmed.is_empty() || !Path::new(trimmed).is_dir() {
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
    let dir = state.projects_dir.join(name);
    if let Err(e) = fs::create_dir_all(&dir) {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        );
    }
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "project": ProjectSummary {
                name: name.to_owned(),
                path: dir.to_string_lossy().into_owned(),
                is_custom: false,
            }
        })),
    )
}
