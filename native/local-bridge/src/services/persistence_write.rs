//! Transactional manual persistence on the explicitly selected standalone HOME.
//! Updated Go holds the same lock for its entire service lifetime. Older
//! binaries still require an explicit, verified ownership handoff.
use super::*;
use super::super::{MemoryItem, sanitize_memory_namespace};
#[path = "checkpoint_git.rs"]
mod checkpoint_git;
pub(in crate::services::mcp_memory) use checkpoint_git::checkpoint_scope;
use serde::Serialize;
use std::{io::Write, os::fd::AsRawFd, os::unix::fs::{DirBuilderExt, OpenOptionsExt}, sync::atomic::{AtomicU64, Ordering}};

const JOURNAL: &str = ".antigem_bridge/.rust-persistence-transaction.json";
const STATE: &str = ".antigem_bridge/memory/state.json";
const SETTINGS: &str = ".antigem_bridge/checkpoints/settings.json";
#[cfg(test)]
const MEM: &str = ".antigem/memory";
static TEMP: AtomicU64 = AtomicU64::new(0);

fn input(message: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, message) }
fn missing(message: &str) -> io::Error { io::Error::new(io::ErrorKind::NotFound, message) }
fn one_line(s: &str) -> String { s.split_whitespace().collect::<Vec<_>>().join(" ") }
fn now() -> i64 { chrono::Utc::now().timestamp_millis() }
fn date(ms: i64) -> String {
    chrono::DateTime::from_timestamp_millis(ms).map(|d| d.format("%Y-%m-%d").to_string()).unwrap_or_default()
}
fn stamp(ms: i64) -> String {
    chrono::DateTime::from_timestamp_millis(ms).map(|d| d.format("%Y-%m-%dT%H:%M:%SZ").to_string()).unwrap_or_default()
}
fn field<'a>(value: &'a Value, name: &str) -> &'a str { value.get(name).and_then(Value::as_str).unwrap_or("") }
fn need<'a>(value: &'a Value, name: &str) -> Result<&'a str> {
    let s = field(value,name);
    if s.trim().is_empty() { Err(input(&format!("missing {name}"))) } else { Ok(s) }
}
fn object(value: &Value) -> Result<&serde_json::Map<String,Value>> {
    value.as_object().ok_or_else(|| invalid("expected JSON object"))
}
fn object_mut(value: &mut Value) -> Result<&mut serde_json::Map<String,Value>> {
    value.as_object_mut().ok_or_else(|| invalid("expected JSON object"))
}

// Validate every ancestor, including newly created directories. The selected
// HOME is a trusted private directory, not a caller-supplied arbitrary root.
fn target(root: &Path, relative: &Path, create: bool) -> Result<PathBuf> {
    if !fs::symlink_metadata(root)?.is_dir() { return Err(invalid("invalid persistence HOME")); }
    let mut path = root.to_path_buf();
    let mut parts = relative.components().peekable();
    if parts.peek().is_none() { return Err(invalid("empty persistence path")); }
    while let Some(part) = parts.next() {
        let Component::Normal(name) = part else { return Err(invalid("unsafe persistence path")); };
        path.push(name);
        let parent = parts.peek().is_some();
        match fs::symlink_metadata(&path) {
            Ok(meta) if (parent && !meta.is_dir()) || (!parent && !meta.is_file()) =>
                return Err(invalid("persistence path is not a regular file/directory")),
            Ok(_) => {},
            Err(e) if e.kind()==io::ErrorKind::NotFound && parent && create => {
                fs::DirBuilder::new().mode(0o700).create(&path)?;
                fs::File::open(path.parent().unwrap())?.sync_all()?;
            }
            Err(e) if e.kind()==io::ErrorKind::NotFound => {},
            Err(e) => return Err(e),
        }
    }
    Ok(path)
}
fn read(root: &Path, relative: &str) -> Result<Option<String>> {
    let path = target(root,Path::new(relative),false)?;
    match fs::read_to_string(path) {
        Ok(s) => Ok(Some(s)),
        Err(e) if e.kind()==io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}
fn read_json(root: &Path, relative: &str) -> Result<Option<Value>> {
    read(root,relative)?.map(|raw| serde_json::from_str(&raw).map_err(io::Error::other)).transpose()
}
fn encode(value: &Value) -> Result<String> { serde_json::to_string_pretty(value).map_err(io::Error::other) }
fn write(root: &Path, relative: &str, text: Option<&str>) -> Result<()> {
    let path = target(root,Path::new(relative),text.is_some())?;
    let parent = path.parent().ok_or_else(|| invalid("missing parent"))?;
    if let Some(text)=text {
        let tmp = parent.join(format!(".rust-persist-{}-{}-{}.tmp",std::process::id(),now(),TEMP.fetch_add(1,Ordering::Relaxed)));
        let result = (|| {
            let mut f=fs::OpenOptions::new().create_new(true).write(true).mode(0o600).open(&tmp)?;
            f.write_all(text.as_bytes())?;
            f.sync_all()?;
            drop(f);
            fs::rename(&tmp,&path)?;
            fs::File::open(parent)?.sync_all()
        })();
        if result.is_err() { let _=fs::remove_file(tmp); }
        result
    } else {
        match fs::remove_file(&path) {
            Ok(()) => fs::File::open(parent)?.sync_all(),
            Err(e) if e.kind()==io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e),
        }
    }
}

#[derive(Serialize,Deserialize)]
struct Change { path: String, before: Option<String>, after: Option<String> }
fn is_allowed_memory_dir(dir: &str) -> bool {
    dir == "memory"
        || dir.strip_prefix("memory-").is_some_and(|ns| sanitize_memory_namespace(Some(ns)).is_some())
}
fn allowed(path: &str) -> bool {
    let parts: Vec<_>=path.split('/').collect();
    if parts.iter().any(|p| p.is_empty() || *p=="." || *p==".." || p.contains('\\')) {return false;}
    if matches!(path, STATE | SETTINGS | ".antigem/memory/INDEX.md") {return true;}
    match parts.as_slice() {
        [".antigem",mem_dir,"INDEX.md"] if is_allowed_memory_dir(mem_dir) => true,
        [".antigem",mem_dir,f] if is_allowed_memory_dir(mem_dir) => f.ends_with(".md") && !f.starts_with('.'),
        [".antigem",mem_dir,"global",f] if is_allowed_memory_dir(mem_dir) => f.ends_with(".md"),
        [".antigem",mem_dir,"projects" | "history",_,f] if is_allowed_memory_dir(mem_dir) => f.ends_with(".md"),
        [".antigem_bridge",mem_dir,"state.json"] if is_allowed_memory_dir(mem_dir) => true,
        [".antigem_bridge","checkpoints","projects",key,"records.json" | "pending-delete.json"] =>
            key.len()==16 && key.bytes().all(|b| b.is_ascii_hexdigit()),
        _ => false
    }
}
fn change(root: &Path,path: String,after: Option<String>) -> Result<Change> {
    if !allowed(&path) {return Err(invalid("invalid transaction target"));}
    Ok(Change{before:read(root,&path)?,path,after})
}
fn recover(root: &Path) -> Result<()> {
    let Some(raw)=read(root,JOURNAL)? else {return Ok(());};
    let changes: Vec<Change>=serde_json::from_str(&raw).map_err(io::Error::other)?;
    let mut seen=BTreeSet::new();
    // Preflight all paths before applying any. Never overwrite external edits.
    for c in &changes {
        if !allowed(&c.path) || !seen.insert(&c.path) {return Err(invalid("invalid persistence journal"));}
        let current=read(root,&c.path)?;
        if current!=c.before && current!=c.after {return Err(invalid("persistence recovery conflicts with an external edit"));}
    }
    for c in &changes {
        if read(root,&c.path)?!=c.after {write(root,&c.path,c.after.as_deref())?;}
    }
    write(root,JOURNAL,None)
}
fn commit(root:&Path,changes:Vec<Change>)->Result<()> {
    if read(root,JOURNAL)?.is_some() {return Err(invalid("unrecovered persistence transaction"));}
    let mut seen=BTreeSet::new();
    for c in &changes {
        if !allowed(&c.path) || !seen.insert(&c.path) {return Err(invalid("duplicate or invalid transaction target"));}
        if read(root,&c.path)?!=c.before {return Err(invalid("persistence changed during operation"));}
    }
    // An unchanged transaction needs no durable journal or fsync. Keep the
    // same preflight above, including checks for external edits.
    if changes.iter().all(|c| c.before == c.after) { return Ok(()); }
    write(root,JOURNAL,Some(&serde_json::to_string(&changes).map_err(io::Error::other)?))?;
    recover(root)
}
pub(in crate::services::mcp_memory) fn locked<T>(state:&SharedStoreState, action:impl FnOnce()->Result<T>)->Result<T> {
    // Host requests must resolve their immutable guest HOME and hold the
    // environment lease before entering this per-store lock.
    let p=target(&state.home_dir,Path::new(".antigem_bridge/.rust-persistence.lock"),true)?;
    let f=fs::OpenOptions::new().create(true).write(true).mode(0o600)
        .custom_flags(libc::O_NOFOLLOW).open(p)?;
    let started=std::time::Instant::now();
    loop {
        if unsafe {libc::flock(f.as_raw_fd(),libc::LOCK_EX|libc::LOCK_NB)}==0 {break;}
        let error=io::Error::last_os_error();
        if error.kind()!=io::ErrorKind::WouldBlock && error.kind()!=io::ErrorKind::Interrupted {return Err(error);}
        if started.elapsed()>=std::time::Duration::from_secs(3){
            return Err(io::Error::new(io::ErrorKind::WouldBlock,"persistence store is busy or still owned by legacy Go"));
        }
        std::thread::sleep(std::time::Duration::from_millis(25));
    }
    // The scanner must not follow a redirected .antigem ancestor.
    target(&state.home_dir,Path::new(&format!("{}/INDEX.md", state.memory_rel())),false)?;
    recover(&state.home_dir)?;
    action()
    // Closing the file releases the lock even on error.
}
fn slug(s:&str,limit:usize)->String {
    let mut out=String::new();
    let mut n=0;
    let mut dash=false;
    for c in s.trim().to_lowercase().chars() {
        if n>=limit {break;}
        if c.is_alphanumeric() || c=='_' {out.push(c);n+=1;dash=false;}
        else if !dash && !out.is_empty(){out.push('-');n+=1;dash=true;}
    }
    out.trim_matches('-').to_owned()
}
pub(in crate::services::mcp_memory) fn memory_name(name:&str)->String {
    let name=name.trim();
    let name=name.strip_suffix(".md").or_else(||name.strip_suffix(".MD")).unwrap_or(name);
    let name=slug(name.rsplit(['/', '\\']).next().unwrap_or(""),60);
    if name.is_empty() || name=="index" {String::new()} else {format!("{name}.md")}
}
fn memory_relative(state:&SharedStoreState,id:&str)->Result<String> {
    let p:Vec<_>=id.split('/').collect();
    if p.iter().any(|s|s.is_empty()||*s=="."||*s==".."||s.contains('\\')) ||
       !matches!(p.as_slice(),[_] | ["global",_] | ["projects",_,_]) ||
       !p.last().is_some_and(|s|s.ends_with(".md")&&!s.starts_with('.')&&!s.eq_ignore_ascii_case("INDEX.md")) {
        return Err(input("invalid memory id"));
    }
    Ok(format!("{}/{id}", state.memory_rel()))
}
fn index_text(items:&[Value])->String {
    let mut groups:BTreeMap<&str,Vec<&Value>>=BTreeMap::new();
    for m in items {
        let group=if field(m,"scope")=="project"{field(m,"project_dir")}else{"global"};
        groups.entry(group).or_default().push(m);
    }
    let mut text=String::from("# Agclio agent memory\n\nEvery memory, one line each: file · mode · description · last updated. Open a file to read it in full.\n");
    if groups.is_empty(){text.push_str("\nNo memories saved yet.\n");}
    let ordered=groups.remove("global").into_iter().map(|v|("global",v)).chain(groups);
    for (g,mut list) in ordered {
        list.sort_by_key(|m|std::cmp::Reverse(m["updated"].as_i64().unwrap_or(0)));
        let project=field(list[0],"project");
        let title=if g=="global"{"All projects (global/)".to_owned()}
            else if project.is_empty(){format!("Project {g}")}
            else {format!("Project {} ({project})",Path::new(project).file_name().and_then(|s|s.to_str()).unwrap_or(g))};
        text.push_str(&format!("\n## {title}\n"));
        for m in list {
            text.push_str(&format!("- {} · {} · {} · {}\n",field(m,"id"),field(m,"mode"),one_line(field(m,"description")),date(m["updated"].as_i64().unwrap_or(0))));
        }
    }
    text
}
fn memory_values(state:&SharedStoreState)->Result<Vec<Value>> {
    collect_memories(&state.memory_root())?.into_iter().map(|m|serde_json::to_value(m).map_err(io::Error::other)).collect()
}
// A reviewed native import can set provenance only at creation. Old source
// strings remain readable and edits retain their original provenance.
fn native_memory_source<'a>(body:&'a Value,id:&str,text:&str,mode:&str)->Result<&'a str>{
    let Some(value)=body.get("source") else {return Ok("");};
    let source=value.as_str().ok_or_else(||input("invalid memory source"))?;
    if source.is_empty(){return Ok("");}
    let parts:Vec<_>=source.split(':').collect();
    let hash=|s:&str| s.len()==64 && s.bytes().all(|b|b.is_ascii_digit() || (b'a'..=b'f').contains(&b));
    if !id.is_empty() || mode!="passive" || parts.len()!=6 || parts[0]!="native-v1" ||
        !matches!((parts[1],parts[2]),("agy","rule"|"skill"|"instructions")|("claude","auto-memory")|("codex","summary")) ||
        !parts[3..].iter().all(|s|hash(s)) {
        return Err(input("invalid native memory provenance"));
    }
    let normalized=text.replace("\r\n","\n");
    use sha2::Digest as _;
    let digest=hex::encode(sha2::Sha256::digest(normalized.trim().as_bytes()));
    if digest!=parts[5]{return Err(input("native memory excerpt checksum mismatch"));}
    Ok(source)
}
fn memory_revision_matches(expected:&Value,current:&Value)->bool {
    use sha2::Digest as _;
    let fields=["id","file","scope","project","project_dir","mode","description","updated","agent","source"];
    expected.is_object() && fields.iter().all(|key| expected.get(*key).is_some() && expected.get(*key)==current.get(*key)) &&
        field(expected,"text_sha256")==hex::encode(sha2::Sha256::digest(field(current,"text").as_bytes()))
}
fn memory_edit(state:&SharedStoreState,route:&str,body:&Value)->Result<Value> {
    let root=&state.home_dir;
    let id=field(body,"id");
    // Capture the original bytes before the parsed inventory. The transaction
    // must use this before-image, not a later reread after checking revision.
    let expected=body.get("expected");
    let original=if expected.is_some() {
        Some(read(root,&memory_relative(state,id)?)?.ok_or_else(||missing("memory not found"))?)
    }else{None};
    let mut items=memory_values(state)?;
    if let Some(expected)=expected {
        let current=items.iter().find(|m|field(m,"id")==id).ok_or_else(||missing("memory not found"))?;
        if !memory_revision_matches(expected,current) ||
            read(root,&memory_relative(state,id)?)? != original {
            return Err(input("memory revision conflict; reload before editing"));
        }
    }
    let mut changes=Vec::new();
    if route=="delete" {
        let rel=memory_relative(state,need(body,"id")?)?;
        if !items.iter().any(|m|field(m,"id")==id) {return Err(missing("memory not found"));}
        let mut deletion=change(root,rel,None)?;
        if expected.is_some(){deletion.before=original.clone();}
        changes.push(deletion);
        items.retain(|m|field(m,"id")!=id);
        changes.push(change(root,format!("{}/INDEX.md", state.memory_rel()),Some(index_text(&items)))?);
        commit(root,changes)?;
        return Ok(json!({"success":true}));
    }
    let normalized=need(body,"text")?.replace("\r\n","\n");
    let text=normalized.trim();
    let mut file=memory_name(field(body,"file"));
    if file.is_empty() { file=memory_name(field(body,"description")); }
    if file.is_empty() { file=memory_name(text.lines().next().unwrap_or("")); }
    if file.is_empty() {return Err(input("give the memory a name"));}
    let scope=match field(body,"scope") {""|"global"=>"global","project"=>"project",_=>return Err(input("invalid memory scope"))};
    let (project,dir)=if scope=="project"{
        let project=project_path(state,need(body,"project")?)?;
        if project.contains('\n') || project.contains('\r') {return Err(input("invalid project path"));}
        let base=slug(Path::new(&project).file_name().and_then(|s|s.to_str()).unwrap_or(""),40);
        let hash=hex::encode(Sha1::digest(project.as_bytes()));
        let dir=format!("{}-{}",if base.is_empty(){"project"}else{&base},&hash[..8]);
        (project,dir)
    }else{(String::new(),String::new())};
    let new_id=if scope=="project"{format!("projects/{dir}/{file}")}else{format!("global/{file}")};
    let dest=memory_relative(state,&new_id)?;
    let old=if id.is_empty(){None}else{
        memory_relative(state,id)?;
        Some(items.iter().find(|m|field(m,"id")==id).ok_or_else(||missing("memory not found"))?.clone())
    };
    if id!=new_id && read(root,&dest)?.is_some(){return Err(input("a memory with this name already exists"));}
    // The legacy RFC3339 format persists whole seconds; the returned revision
    // must be identical to the next inventory read, including line endings.
    let updated=now().div_euclid(1000)*1000;
    let mut description=one_line(field(body,"description"));
    if description.is_empty(){description=text.lines().find(|s|!s.trim().is_empty()).unwrap_or("").trim().chars().take(120).collect();}
    let mode=match field(body,"mode").trim().to_ascii_lowercase().as_str() {"always"|"pinned"|"default"|"always-on"=>"always",_=>"passive"};
    let imported_source=native_memory_source(body,id,text,mode)?;
    let source=old.as_ref().map(|m|field(m,"source")).unwrap_or(imported_source);
    let value=json!({"id":new_id,"file":file,"scope":scope,"project":project,"project_dir":dir,
        "mode":mode,"description":description,"text":text,"updated":updated,"agent":"user","source":source,"path":root.join(&dest)});
    let mut rendered=String::from("---\n");
    for key in ["description","mode","scope","project","updated","agent","source"] {
        let v=if key=="updated"{stamp(updated)}else{one_line(field(&value,key))};
        if !v.is_empty(){rendered.push_str(&format!("{key}: {v}\n"));}
    }
    rendered.push_str(&format!("---\n{text}\n"));
    let mut writing=change(root,dest,Some(rendered))?;
    if id!=new_id {
        // Creation/rename requires absence throughout the transaction. Do not
        // adopt a destination created between the earlier collision check and change().
        if writing.before.is_some(){return Err(input("memory destination appeared during operation"));}
        writing.before=None;
    }else if expected.is_some(){writing.before=original.clone();}
    changes.push(writing);
    if !id.is_empty() && id!=new_id {
        let mut deletion=change(root,memory_relative(state,id)?,None)?;
        if expected.is_some(){deletion.before=original.clone();}
        changes.push(deletion);
    }
    items.retain(|m|field(m,"id")!=id && field(m,"id")!=new_id);
    items.push(value.clone());
    changes.push(change(root,format!("{}/INDEX.md", state.memory_rel()),Some(index_text(&items)))?);
    commit(root,changes)?;
    Ok(json!({"success":true,"memory":value}))
}

fn raw_state(state:&SharedStoreState)->Result<Value>{
    let _=history_state(state)?;
    let mut v=read_json(&state.home_dir,&state.state_rel())?.unwrap_or_else(||json!({}));
    let o=object_mut(&mut v)?;
    for key in ["applied","chats","excluded"] {
        let x=o.entry(key.to_owned()).or_insert(Value::Null);
        if x.is_null(){*x=json!({});}
        object(x)?;
    }
    Ok(v)
}
// A legacy Go block stores before-images, not after-images. Never infer
// that a current file is still the original result. Require explicit review
// of every current/restored file and bind confirmation to the exact bytes.
fn legacy_undo_plan(state:&SharedStoreState,raw:&Value,key:&str)->Result<(Value,Vec<Change>)>{
    let record=raw["applied"].get(key).ok_or_else(||missing("this memory block was not saved"))?;
    if record["undone"].as_bool()==Some(true){return Err(input("this memory block was already undone"));}
    if !matches!(field(record,"action"),"saved"|"updated"|"deleted"){
        return Err(input("nothing was saved from this block"));
    }
    let files=record["changes"].as_array().filter(|v|!v.is_empty())
        .ok_or_else(||invalid("missing legacy memory before-images"))?;
    let mut seen=BTreeSet::new();
    let mut changes=Vec::new();
    let mut rows=Vec::new();
    let mut total=0usize;
    for file in files.iter().rev(){
        let id=need(file,"id")?;
        if !seen.insert(id){return Err(invalid("duplicate legacy memory target"));}
        let previous=match file.get("prev"){
            Some(Value::Null)=>None,
            Some(Value::String(text))=>Some(text.clone()),
            _=>return Err(invalid("invalid legacy memory before-image")),
        };
        let planned=change(&state.home_dir,memory_relative(state,id)?,previous)?;
        total=total.saturating_add(planned.before.as_ref().map_or(0,String::len))
            .saturating_add(planned.after.as_ref().map_or(0,String::len));
        if total>2*1024*1024{return Err(input("legacy memory preview exceeds 2 MiB; review the memory files manually"));}
        rows.push(json!({"id":id,"current":planned.before,"previous":planned.after}));
        changes.push(planned);
    }
    if !seen.contains(field(record,"id")){return Err(invalid("legacy memory record has no primary target"));}
    let digest=hex::encode(sha2::Sha256::digest(
        serde_json::to_vec(&json!({"key":key,"record":record,"changes":rows})).map_err(io::Error::other)?
    ));
    Ok((json!({"token":digest,"changes":rows}),changes))
}
fn legacy_undo(state:&SharedStoreState,route:&str,body:&Value)->Result<Value>{
    let key=need(body,"key")?;
    let root=&state.home_dir;
    let raw_before=read(root,&state.state_rel())?;
    let mut raw=raw_state(state)?;
    if read(root,&state.state_rel())?!=raw_before{return Err(input("memory state changed during undo"));}
    if route=="undo" && raw["applied"].get(key).is_some_and(|r|r["undone"].as_bool()==Some(true)){
        return memory_read(state,"applied",&HashMap::from([("key".into(),key.into())]));
    }
    let (preview,mut changes)=legacy_undo_plan(state,&raw,key)?;
    if route=="undo/preview"{return Ok(json!({"success":true,"preview":preview}));}
    if need(body,"token")?!=field(&preview,"token"){
        return Err(io::Error::new(io::ErrorKind::WouldBlock,"memory changed after preview; review again"));
    }
    let mut items=memory_values(state)?;
    for row in preview["changes"].as_array().ok_or_else(||invalid("invalid undo preview"))?{
        let id=need(row,"id")?;
        items.retain(|m|field(m,"id")!=id);
        if let Some(previous)=row["previous"].as_str(){
            let parts:Vec<_>=id.split('/').collect();
            let (scope,dir,file)=match parts.as_slice(){
                ["global",file]=>("global","",*file),
                ["projects",dir,file]=>("project",*dir,*file),
                _=>return Err(invalid("invalid undo memory identity")),
            };
            let path=root.join(memory_relative(state,id)?);
            let item=super::super::parse_memory_item(&path,file.to_owned(),scope.to_owned(),dir.to_owned(),previous,now());
            items.push(serde_json::to_value(item).map_err(io::Error::other)?);
        }
    }
    let record=object_mut(&mut raw["applied"])?.get_mut(key).ok_or_else(||missing("legacy memory record missing"))?;
    object_mut(record)?.insert("undone".into(),json!(true));
    changes.push(change(root,format!("{}/INDEX.md", state.memory_rel()),Some(index_text(&items)))?);
    let mut state_change=change(root,state.state_rel(),Some(encode(&raw)?))?;
    state_change.before=raw_before;
    changes.push(state_change);
    commit(root,changes)?;
    memory_read(state,"applied",&HashMap::from([("key".into(),key.into())]))
}

#[path = "persistence_history.rs"]
mod history;
pub(in crate::services::mcp_memory) use history::history_export;
use history::{history_edit, history_import};
#[cfg(test)]
use history::ARCHIVE_FORMAT;

fn tokenize_query(q: &str) -> Vec<String> {
    let lower = q.trim().to_lowercase();
    if lower.is_empty() { return Vec::new(); }
    let mut terms: Vec<String> = lower
        .split(|c: char| c.is_whitespace() || matches!(c, ',' | '，' | '、' | ';' | '；' | '/' | '|' | ':' | '：' | '.' | '。' | '?' | '？' | '!' | '！' | '(' | ')' | '（' | '）' | '[' | ']' | '"' | '\''))
        .map(str::trim)
        .filter(|t| t.chars().count() >= 2)
        .map(str::to_owned)
        .collect();
    terms.sort();
    terms.dedup();
    terms
}

fn memory_project_dir(project: &str) -> String {
    let base = slug(Path::new(project).file_name().and_then(|s| s.to_str()).unwrap_or(""), 40);
    let hash = hex::encode(Sha1::digest(project.as_bytes()));
    format!("{}-{}", if base.is_empty() { "project" } else { &base }, &hash[..8])
}

#[path = "memory_context.rs"]
mod memory_context;
#[path = "memory_managed_blocks.rs"]
mod memory_managed_blocks;

fn extract_memory_blocks(text: &str) -> Vec<String> {
    let normalized = text.replace("\r\n", "\n").replace('\r', "\n");
    let mut blocks = Vec::new();
    let mut in_other_fence = false;
    let mut other_marker = String::new();
    let mut in_mem_fence = false;
    let mut mem_ticks = 0usize;
    let mut current = String::new();

    for line in normalized.split('\n') {
        let trimmed = line.trim();
        if in_mem_fence {
            if trimmed.chars().all(|c| c == '`') && trimmed.len() >= mem_ticks {
                blocks.push(current.trim().to_owned());
                current.clear();
                in_mem_fence = false;
            } else {
                if !current.is_empty() { current.push('\n'); }
                current.push_str(line);
            }
            continue;
        }
        if in_other_fence {
            if trimmed.starts_with(&other_marker) && trimmed.chars().all(|c| c == other_marker.chars().next().unwrap_or('`')) {
                in_other_fence = false;
                other_marker.clear();
            }
            continue;
        }
        if trimmed.starts_with("```") || trimmed.starts_with("~~~") {
            let marker = trimmed.chars().next().unwrap();
            let ticks = trimmed.chars().take_while(|c| *c == marker).count();
            let info = trimmed[ticks..].trim().to_ascii_lowercase();
            if marker == '`' && line.len() - line.trim_start().len() <= 3
                && !line.starts_with('\t') && (info == "antigem-memory" || info == "agclio-memory") {
                in_mem_fence = true;
                mem_ticks = ticks;
                current.clear();
            } else {
                in_other_fence = true;
                other_marker = marker.to_string().repeat(ticks);
            }
        }
    }
    blocks
}

fn memory_sync(state: &SharedStoreState, body: &Value) -> Result<Value> {
    let write_only = body.get("write_only").and_then(Value::as_bool).unwrap_or(false);
    let root = &state.home_dir;
    let agent = one_line(field(body, "agent"));
    let agent = if agent.is_empty() { "agent".to_owned() } else { agent.to_lowercase() };
    let raw_project = field(body, "project").trim();
    let default_project = if raw_project.is_empty() {
        String::new()
    } else {
        project_path(state, raw_project).unwrap_or_else(|_| raw_project.to_owned())
    };
    let turns = body.get("turns").and_then(Value::as_array).cloned().unwrap_or_default();

    let mut raw_blocks = Vec::new();
    for turn in &turns {
        if field(turn, "role").eq_ignore_ascii_case("assistant") {
            let text = field(turn, "text");
            if text.contains("antigem-memory") || text.contains("agclio-memory") {
                raw_blocks.extend(extract_memory_blocks(text));
            }
        }
    }
    if raw_blocks.is_empty() {
        return Ok(json!({"success": true, "applied": [], "count": 0}));
    }

    let raw_before = read(root, &state.state_rel())?;
    let mut raw_state_val = raw_state(state)?;
    if read(root, &state.state_rel())? != raw_before {
        return Err(input("memory state changed during sync"));
    }

    let mut items = memory_values(state)?;
    let mut changes: Vec<Change> = Vec::new();
    let mut touched_paths: BTreeMap<String, Option<String>> = BTreeMap::new();
    let mut applied_records: Vec<Value> = Vec::new();
    let mut state_dirty = false;
    let mut index_dirty = false;

    for block in raw_blocks {
        let trimmed = block.replace('\r', "");
        let trimmed = trimmed.trim();
        if trimmed.is_empty() { continue; }
        let key = hex::encode(Sha1::digest(trimmed.as_bytes()));
        if raw_state_val["applied"].get(&key).is_some() {
            continue;
        }

        let (header_part, body_part) = if let Some((h, b)) = trimmed.split_once("\n---\n") {
            (h, b.trim())
        } else if let Some(h) = trimmed.strip_suffix("\n---") {
            (h, "")
        } else {
            (trimmed, "")
        };

        let mut hdr = HashMap::new();
        for line in header_part.lines() {
            if let Some((k, v)) = line.split_once(':') {
                hdr.insert(k.trim().to_ascii_lowercase(), v.trim().to_owned());
            }
        }
        let hget = |k: &str| hdr.get(k).map(String::as_str).unwrap_or("");
        let is_delete = matches!(hget("delete").to_ascii_lowercase().as_str(), "true" | "yes" | "1");
        let raw_file = if !hget("file").is_empty() { hget("file") } else { hget("name") };
        let mut file = memory_name(raw_file);
        if file.is_empty() { file = memory_name(hget("description")); }
        if file.is_empty() { file = memory_name(body_part.lines().next().unwrap_or("")); }

        let ts = now().div_euclid(1000) * 1000;
        // Model-generated output is a save/update request, never an unrestricted
        // delete or a way to write into a different project.
        let raw_scope = hget("scope").to_ascii_lowercase();
        let invalid_write = write_only && (is_delete || file.is_empty()
            || raw_file.len() > 120 || raw_file.contains('/') || raw_file.contains('\\')
            || body_part.len() > 16 * 1024 || !hget("project").is_empty()
            || !matches!(raw_scope.as_str(), "" | "global" | "project")
            || (raw_scope == "project" && default_project.is_empty()));
        if invalid_write || file.is_empty() || (!is_delete && body_part.is_empty()) {
            let err_msg = if invalid_write { "invalid automatic memory write" } else if file.is_empty() { "missing memory file name" } else { "empty memory content" };
            let rec = json!({
                "key": key, "found": true, "action": "error", "id": "",
                "description": "", "error": err_msg, "undone": false, "at": ts
            });
            object_mut(&mut raw_state_val["applied"])?.insert(key, rec.clone());
            applied_records.push(rec);
            state_dirty = true;
            continue;
        }

        let scope = match hget("scope").to_ascii_lowercase().as_str() {
            "project" => "project",
            _ => "global",
        };
        let (proj, dir) = if scope == "project" {
            let p_raw = if !hget("project").is_empty() { hget("project") } else { default_project.as_str() };
            if p_raw.is_empty() {
                (String::new(), String::new())
            } else {
                let p = project_path(state, p_raw).unwrap_or_else(|_| p_raw.to_owned());
                let d = memory_project_dir(&p);
                (p, d)
            }
        } else {
            (String::new(), String::new())
        };
        let effective_scope = if scope == "project" && !dir.is_empty() { "project" } else { "global" };
        let mem_id = if effective_scope == "project" {
            format!("projects/{dir}/{file}")
        } else {
            format!("global/{file}")
        };
        let rel = match memory_relative(state,&mem_id) {
            Ok(r) => r,
            Err(e) => {
                let rec = json!({
                    "key": key, "found": true, "action": "error", "id": mem_id,
                    "description": "", "error": e.to_string(), "undone": false, "at": ts
                });
                object_mut(&mut raw_state_val["applied"])?.insert(key, rec.clone());
                applied_records.push(rec);
                state_dirty = true;
                continue;
            }
        };

        let before = if let Some(prev) = touched_paths.get(&rel) {
            prev.clone()
        } else {
            read(root, &rel)?
        };

        if write_only && items.iter().any(|m| field(m, "id") == mem_id && !field(m, "source").is_empty()) {
            let rec = json!({"key":key,"found":true,"action":"error","id":mem_id,
                "description":"","error":"cannot replace an imported memory automatically","undone":false,"at":ts});
            object_mut(&mut raw_state_val["applied"])?.insert(key, rec.clone());
            applied_records.push(rec);
            state_dirty = true;
            continue;
        }
        if is_delete {
            touched_paths.insert(rel.clone(), None);
            items.retain(|m| field(m, "id") != mem_id);
            index_dirty = true;
            let rec = json!({
                "key": key, "found": true, "action": "deleted", "id": mem_id,
                "description": one_line(hget("description")), "error": "", "undone": false, "at": ts,
                "changes": [{"id": mem_id, "prev": before}]
            });
            object_mut(&mut raw_state_val["applied"])?.insert(key, rec.clone());
            applied_records.push(rec);
            state_dirty = true;
        } else {
            let mut description = one_line(hget("description"));
            if description.is_empty() {
                description = body_part.lines().find(|s| !s.trim().is_empty()).unwrap_or("").trim().chars().take(120).collect();
            }
            let mode = match hget("mode").to_ascii_lowercase().as_str() {
                "always" | "pinned" | "default" | "always-on" => "always",
                _ => "passive",
            };
            let action = if before.is_some() { "updated" } else { "saved" };
            let value = json!({
                "id": mem_id, "file": file, "scope": effective_scope, "project": proj, "project_dir": dir,
                "mode": mode, "description": description, "text": body_part, "updated": ts,
                "agent": agent, "source": "", "path": root.join(&rel)
            });
            let mut rendered = String::from("---\n");
            for k in ["description", "mode", "scope", "project", "updated", "agent"] {
                let v = if k == "updated" { stamp(ts) } else { one_line(field(&value, k)) };
                if !v.is_empty() { rendered.push_str(&format!("{k}: {v}\n")); }
            }
            rendered.push_str(&format!("---\n{body_part}\n"));

            touched_paths.insert(rel.clone(), Some(rendered));
            items.retain(|m| field(m, "id") != mem_id);
            items.push(value);
            index_dirty = true;
            let rec = json!({
                "key": key, "found": true, "action": action, "id": mem_id,
                "description": description, "error": "", "undone": false, "at": ts,
                "changes": [{"id": mem_id, "prev": before}]
            });
            object_mut(&mut raw_state_val["applied"])?.insert(key, rec.clone());
            applied_records.push(rec);
            state_dirty = true;
        }
    }

    if state_dirty {
        for (rel, after) in touched_paths {
            changes.push(change(root, rel, after)?);
        }
        if index_dirty {
            changes.push(change(root, format!("{}/INDEX.md", state.memory_rel()), Some(index_text(&items)))?);
        }
        let mut state_change = change(root, state.state_rel(), Some(encode(&raw_state_val)?))?;
        state_change.before = raw_before;
        changes.push(state_change);
        commit(root, changes)?;
    }

    Ok(json!({
        "success": true,
        "applied": applied_records,
        "count": applied_records.len()
    }))
}

pub(in crate::services::mcp_memory) fn memory_write(state:&SharedStoreState,route:&str,body:&Value)->Result<Value>{
    object(body)?;
    match route{
        "context"=>memory_context::memory_context(state,body),
        "managed-blocks/global-context/render"=>memory_managed_blocks::handle_global_context_render(body),
        "managed-blocks/index/render"=>memory_managed_blocks::handle_memory_index_render(body),
        "managed-blocks/index/observe"=>memory_managed_blocks::handle_memory_index_observe(body),
        "managed-blocks/excerpt/validate"=>memory_managed_blocks::handle_excerpt_validate(body),
        "sync"=>memory_sync(state,body),
        "save"|"delete"=>memory_edit(state,route,body),
        "history/save"|"history/delete"|"history/clear"=>history_edit(state,route,body),
        "history/import"=>history_import(state,body),
        "undo/preview"|"undo"=>legacy_undo(state,route,body),
        _=>Err(input("unsupported manual memory operation"))
    }
}
#[path = "persistence_checkpoint_settings.rs"]
mod checkpoint_settings;
pub(in crate::services::mcp_memory) use checkpoint_settings::{checkpoint_cleanup, checkpoint_project, checkpoint_projects, checkpoint_write, settings_read};
use checkpoint_settings::{project_status, settings};

#[cfg(test)]
#[path = "persistence_write_tests.rs"]
mod tests;
