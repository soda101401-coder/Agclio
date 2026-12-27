use super::*;

#[derive(Deserialize)]
pub struct SearchQuery {
    #[serde(default, alias = "dir")]
    pub path: Option<String>,
    #[serde(alias = "q")]
    pub query: String,
    #[serde(default = "explorer_search_limit")]
    pub limit: usize,
    #[serde(default)]
    pub hidden: Option<u8>,
    #[serde(default)]
    pub files: Option<u8>,
}
fn explorer_search_limit() -> usize { 300 }
fn default_search_limit() -> usize { 100 }

pub async fn file_search(State(state): State<FsState>, Query(q): Query<SearchQuery>) -> Response {
    let project_root = match state.projects_dir.canonicalize() {
        Ok(root) => root,
        Err(error) => return (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    };
    let root = q.path.as_deref().map(PathBuf::from).unwrap_or_else(|| project_root.clone());
    if let Err(error) = crate::services::fs_actions::open_directory(&project_root,&root) {
        return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error.to_string()}))).into_response();
    }
    let needle=q.query.trim().to_lowercase();
    let path_query=needle.contains('/');
    let max_results=q.limit.clamp(1,2000);
    let include_hidden=q.hidden==Some(1);
    let files_only=q.files==Some(1);
    let result=tokio::task::spawn_blocking(move || {
        let mut results=Vec::new();
        let mut stack=vec![root.clone()];
        let mut visited=0usize;
        let mut truncated=false;
        let deadline=std::time::Instant::now()+std::time::Duration::from_secs(8);
        if !needle.is_empty() {
            'walk: while let Some(dir)=stack.pop() {
                let fd=match crate::services::fs_actions::open_directory(&project_root,&dir) {
                    Ok(fd)=>fd,
                    Err(_) if dir!=root=>continue,
                    Err(_)=>break,
                };
                let base=fd_path(&fd);
                let Ok(entries)=fs::read_dir(&base) else {continue};
                for entry in entries.flatten() {
                    if visited>=100_000 || std::time::Instant::now()>=deadline || results.len()>=max_results {
                        truncated=true;
                        break 'walk;
                    }
                    visited+=1;
                    let name=entry.file_name();
                    let Some(label)=name.to_str() else {continue};
                    if !include_hidden && label.starts_with('.') {continue}
                    let entry_path=base.join(&name);
                    let Ok(meta)=fs::symlink_metadata(&entry_path) else {continue};
                    let is_dir=meta.is_dir() && !meta.file_type().is_symlink();
                    let descend=is_dir && !matches!(label,".git"|".gradle"|"node_modules"|"target"|"build");
                    let eligible=!files_only || !is_dir;
                    let match_relative=eligible && path_query;
                    let match_name=eligible && !path_query && label.to_lowercase().contains(&needle);
                    if !descend && !match_name && !match_relative {continue}
                    let display=dir.join(&name);
                    if descend {stack.push(display.clone());}
                    let matched=match_name || (match_relative &&
                        display.strip_prefix(&root).map(|p|p.to_string_lossy().to_lowercase().contains(&needle)).unwrap_or(false));
                    if matched {
                        let mut node = node_from_metadata(&entry_path, &meta);
                        node.path = display.to_string_lossy().into_owned();
                        results.push(node);
                    }
                }
            }
        }
        results.sort_by_cached_key(|node| (!node.is_dir, node.name.to_lowercase()));
        (results,truncated)
    }).await;
    match result {
        Ok((items,truncated))=>Json(json!({"success":true,"items":items,"truncated":truncated})).into_response(),
        Err(_)=>(StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":"search interrupted"}))).into_response(),
    }
}


#[derive(Deserialize)]
pub struct ContentSearchQuery {
    #[serde(alias = "q")]
    query: String,
    #[serde(default, alias = "dir")]
    path: Option<String>,
    #[serde(default = "default_search_limit")]
    limit: usize,
}

pub async fn content_search(State(state): State<FsState>, Query(q): Query<ContentSearchQuery>) -> Response {
    let project_root = match state.projects_dir.canonicalize() {
        Ok(root) => root,
        Err(error) => return (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"error":error.to_string()}))).into_response(),
    };
    let root = q.path.as_deref().map(PathBuf::from).unwrap_or_else(||project_root.clone());
    match tokio::task::spawn_blocking(move || content_search_under(&project_root,&root,&root,&q.query,q.limit)).await {
        Ok(response)=>response,
        Err(_)=>(StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"error":"search interrupted"}))).into_response(),
    }
}

pub(in super::super) fn content_search_under(project_root:&Path,root:&Path,displayed:&Path,query:&str,limit:usize)->Response {
    if let Err(error)=crate::services::fs_actions::open_directory(project_root,root) {
        return (StatusCode::BAD_REQUEST,Json(json!({"error":"invalid shared project directory","detail":error.to_string()}))).into_response();
    }
    if query.trim().is_empty() || query.len()>4096 {
        return (StatusCode::BAD_REQUEST,Json(json!({"error":"invalid search pattern"}))).into_response();
    }
    let pattern=match regex::RegexBuilder::new(query).size_limit(2<<20).build() {
        Ok(pattern)=>pattern,
        Err(error)=>return (StatusCode::BAD_REQUEST,Json(json!({"error":error.to_string()}))).into_response(),
    };
    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct ContentMatch {
        path: String,
        line_number: usize,
        line_text: String,
    }
    let limit=limit.clamp(1,500);
    let (matches,truncated) = {
        let mut matches=Vec::new();
        let mut pending=vec![root.to_owned()];
        let mut visited=0usize;
        let mut budget=64usize<<20;
        let mut bytes=Vec::new();
        let mut truncated=false;
        'walk: while let Some(dir)=pending.pop() {
            let fd=match crate::services::fs_actions::open_directory(project_root,&dir) {
                Ok(fd)=>fd,
                Err(_) if dir!=root=>continue,
                Err(_)=>break,
            };
            let base=fd_path(&fd);
            let Ok(entries)=fs::read_dir(&base) else {continue};
            for entry in entries.flatten() {
                if visited>=20_000 || budget==0 || matches.len()>=limit {
                    truncated=true;
                    break 'walk;
                }
                visited+=1;
                let name=entry.file_name();
                let Some(label)=name.to_str() else {continue};
                if label.starts_with('.') || matches!(label,"node_modules"|"target"|"build") {continue;}
                let entry_path=base.join(&name);
                let Ok(meta)=fs::symlink_metadata(&entry_path) else {continue};
                let display=dir.join(&name);
                let is_dir=meta.is_dir() && !meta.file_type().is_symlink();
                if is_dir {
                    pending.push(display);
                    continue;
                }
                if !meta.is_file() || meta.len()>1<<20 {continue;}
                let Ok(file)=crate::services::fs_stream::open_at(&fd,&name,libc::O_RDONLY|libc::O_NONBLOCK,0) else {continue};
                if !file.metadata().map(|m|m.is_file()).unwrap_or(false){continue;}
                let cap=budget.min((1<<20)+1);
                bytes.clear();
                if file.take(cap as u64).read_to_end(&mut bytes).is_err(){continue;}
                budget=budget.saturating_sub(bytes.len());
                if bytes.len()==cap {truncated=true;continue;}
                if bytes.contains(&0){continue;}
                let Ok(content)=std::str::from_utf8(&bytes) else {continue};
                for (line_number,line) in content.lines().enumerate() {
                    if pattern.is_match(line) {
                        let Ok(rel)=display.strip_prefix(root) else {continue;};
                        matches.push(ContentMatch {
                            path: displayed.join(rel).to_string_lossy().into_owned(),
                            line_number: line_number + 1,
                            line_text: line.trim().to_owned(),
                        });
                        if matches.len()>=limit {truncated=true;break 'walk;}
                    }
                }
            }
        }
        (matches,truncated)
    };
    let mut response=Json(matches).into_response();
    if truncated {response.headers_mut().insert("X-Search-Truncated",axum::http::HeaderValue::from_static("true"));}
    response
}
