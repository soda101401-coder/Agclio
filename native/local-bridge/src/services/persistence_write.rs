//! Transactional manual persistence on the explicitly selected standalone HOME.
//! Updated Go holds the same lock for its entire service lifetime. Older
//! binaries still require an explicit, verified ownership handoff.
use super::*;
use super::super::MemoryItem;
#[path = "checkpoint_git.rs"]
mod checkpoint_git;
pub(in crate::services::mcp_memory) use checkpoint_git::checkpoint_scope;
use serde::Serialize;
use std::{io::Write, os::fd::AsRawFd, os::unix::fs::{DirBuilderExt, OpenOptionsExt}, sync::atomic::{AtomicU64, Ordering}};

const JOURNAL: &str = ".antigem_bridge/.rust-persistence-transaction.json";
const STATE: &str = ".antigem_bridge/memory/state.json";
const SETTINGS: &str = ".antigem_bridge/checkpoints/settings.json";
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
fn allowed(path: &str) -> bool {
    let parts: Vec<_>=path.split('/').collect();
    if parts.iter().any(|p| p.is_empty() || *p=="." || *p==".." || p.contains('\\')) {return false;}
    if matches!(path, STATE | SETTINGS | ".antigem/memory/INDEX.md") {return true;}
    match parts.as_slice() {
        [".antigem","memory","global",f] => f.ends_with(".md"),
        [".antigem","memory","projects" | "history",_,f] => f.ends_with(".md"),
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
    target(&state.home_dir,Path::new(".antigem/memory/INDEX.md"),false)?;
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
fn memory_name(name:&str)->String {
    let name=name.trim();
    let name=name.strip_suffix(".md").or_else(||name.strip_suffix(".MD")).unwrap_or(name);
    let name=slug(name.rsplit(['/', '\\']).next().unwrap_or(""),60);
    if name.is_empty() || name=="index" {String::new()} else {format!("{name}.md")}
}
fn memory_relative(id:&str)->Result<String> {
    let p:Vec<_>=id.split('/').collect();
    if p.iter().any(|s|s.is_empty()||*s=="."||*s==".."||s.contains('\\')) ||
       !matches!(p.as_slice(),["global",_] | ["projects",_,_]) ||
       !p.last().is_some_and(|s|s.ends_with(".md")&&!s.starts_with('.')&&!s.eq_ignore_ascii_case("INDEX.md")) {
        return Err(input("invalid memory id"));
    }
    Ok(format!("{MEM}/{id}"))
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
        Some(read(root,&memory_relative(id)?)?.ok_or_else(||missing("memory not found"))?)
    }else{None};
    let mut items=memory_values(state)?;
    if let Some(expected)=expected {
        let current=items.iter().find(|m|field(m,"id")==id).ok_or_else(||missing("memory not found"))?;
        if !memory_revision_matches(expected,current) ||
            read(root,&memory_relative(id)?)? != original {
            return Err(input("memory revision conflict; reload before editing"));
        }
    }
    let mut changes=Vec::new();
    if route=="delete" {
        let rel=memory_relative(need(body,"id")?)?;
        if !items.iter().any(|m|field(m,"id")==id) {return Err(missing("memory not found"));}
        let mut deletion=change(root,rel,None)?;
        if expected.is_some(){deletion.before=original.clone();}
        changes.push(deletion);
        items.retain(|m|field(m,"id")!=id);
        changes.push(change(root,format!("{MEM}/INDEX.md"),Some(index_text(&items)))?);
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
    let dest=memory_relative(&new_id)?;
    let old=if id.is_empty(){None}else{
        memory_relative(id)?;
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
        let mut deletion=change(root,memory_relative(id)?,None)?;
        if expected.is_some(){deletion.before=original.clone();}
        changes.push(deletion);
    }
    items.retain(|m|field(m,"id")!=id && field(m,"id")!=new_id);
    items.push(value.clone());
    changes.push(change(root,format!("{MEM}/INDEX.md"),Some(index_text(&items)))?);
    commit(root,changes)?;
    Ok(json!({"success":true,"memory":value}))
}

fn raw_state(state:&SharedStoreState)->Result<Value>{
    let _=history_state(state)?;
    let mut v=read_json(&state.home_dir,STATE)?.unwrap_or_else(||json!({}));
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
        let planned=change(&state.home_dir,memory_relative(id)?,previous)?;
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
    let raw_before=read(root,STATE)?;
    let mut raw=raw_state(state)?;
    if read(root,STATE)?!=raw_before{return Err(input("memory state changed during undo"));}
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
            let path=root.join(memory_relative(id)?);
            let item=super::super::parse_memory_item(&path,file.to_owned(),scope.to_owned(),dir.to_owned(),previous,now());
            items.push(serde_json::to_value(item).map_err(io::Error::other)?);
        }
    }
    let record=object_mut(&mut raw["applied"])?.get_mut(key).ok_or_else(||missing("legacy memory record missing"))?;
    object_mut(record)?.insert("undone".into(),json!(true));
    changes.push(change(root,format!("{MEM}/INDEX.md"),Some(index_text(&items)))?);
    let mut state_change=change(root,STATE.to_owned(),Some(encode(&raw)?))?;
    state_change.before=raw_before;
    changes.push(state_change);
    commit(root,changes)?;
    memory_read(state,"applied",&HashMap::from([("key".into(),key.into())]))
}

fn history_index(chats:&serde_json::Map<String,Value>,dir:&str)->Option<String>{
    let prefix=format!("history/{dir}/");
    let mut list:Vec<_>=chats.values().filter(|c|field(c,"file").starts_with(&prefix)).collect();
    if list.is_empty(){return None;}
    list.sort_by_key(|c|std::cmp::Reverse(c["updated"].as_i64().unwrap_or(0)));
    let mut text=if dir=="no-project"{"# Past chats without a project folder\n\n".to_owned()}
        else{format!("# Past chats of {dir}\n\nProject: {}\n",field(list[0],"project"))};
    text.push_str("Newest first: last saved · agent · file · title. Each file has the user's messages and the assistants' replies (no tool output).\n\n");
    for c in list{
        let agent=match field(c,"agent"){"claude"=>"Claude Code","codex"=>"Codex","opencode"=>"OpenCode","agy"=>"Antigravity",x=>x};
        text.push_str(&format!("- {} · {} · {} · {}\n",date(c["updated"].as_i64().unwrap_or(0)),agent,field(c,"file").rsplit('/').next().unwrap_or(""),one_line(field(c,"title"))));
    }
    Some(text)
}
fn history_edit(state:&SharedStoreState,route:&str,body:&Value)->Result<Value>{
    let root=&state.home_dir;
    let raw_before=read(root,STATE)?;
    let mut raw=raw_state(state)?;
    if read(root,STATE)?!=raw_before{return Err(input("history state changed during operation"));}
    let mut unique_files=BTreeSet::new();
    for entry in object(&raw["chats"])?.values(){
        let typed:ChatEntry=serde_json::from_value(entry.clone()).map_err(io::Error::other)?;
        if !unique_files.insert(typed.file.clone()){return Err(invalid("multiple chat IDs share one history file"));}
        chat_file(state,&typed)?;
    }
    let mut reviewed_history=BTreeMap::new();
    let ids:Vec<String>=if route=="history/clear"{
        let ids:Vec<String>=object(&raw["chats"])?.keys().cloned().collect();
        if let Some(expected)=body.get("expected"){
            let expected=object(expected)?;
            let visible:Vec<_>=ids.iter().filter(|id|raw["excluded"].get(id.as_str()).is_none()).collect();
            let conflict=||io::Error::new(io::ErrorKind::WouldBlock,"saved history changed; reload before clearing");
            if expected.len()!=visible.len(){return Err(conflict());}
            for id in &visible{
                let revision=expected.get(id.as_str()).ok_or_else(conflict)?;
                let entry=&raw["chats"][id.as_str()];
                let typed:ChatEntry=serde_json::from_value(entry.clone()).map_err(io::Error::other)?;
                let relative=format!("{MEM}/{}",typed.file);
                let original=read(root,&relative)?.ok_or_else(conflict)?;
                if field(revision,"file")!=typed.file || revision["updated"].as_i64()!=Some(typed.updated) ||
                    revision["size"].as_u64()!=Some(original.len() as u64) ||
                    field(revision,"text_sha256")!=hex::encode(sha2::Sha256::digest(original.as_bytes())){
                    return Err(conflict());
                }
                reviewed_history.insert(id.as_str().to_owned(),original);
            }
            visible.into_iter().cloned().collect()
        }else{ids}
    }else{vec![need(body,"chat_id")?.to_owned()]};
    let mut changes=Vec::new();
    let mut dirs=BTreeSet::new();
    let mut edited=None;
    let expected=if route=="history/clear"{None}else{body.get("expected")};
    for id in &ids{
        let Some(entry)=raw["chats"].get(id).cloned() else {
            if route=="history/delete" && expected.is_none() {
                object_mut(&mut raw["excluded"])?.insert(id.clone(),json!(now()));
                continue;
            }
            return Err(missing("this chat has no saved history"));
        };
        let typed:ChatEntry=serde_json::from_value(entry.clone()).map_err(io::Error::other)?;
        chat_file(state,&typed)?;
        let relative=format!("{MEM}/{}",typed.file);
        let dir=typed.file.split('/').nth(1).ok_or_else(||invalid("invalid history directory"))?.to_owned();
        dirs.insert(dir);
        // Bind a UI edit/removal to the exact archived revision it displayed.
        // Keep these same bytes as the transaction before-image, rather than
        // adopting a later external edit when change() reads the target.
        let original=if let Some(expected)=expected{
            use sha2::Digest as _;
            let original=read(root,&relative)?.ok_or_else(||missing("saved chat not found"))?;
            if raw["excluded"].get(id).is_some() || !expected.is_object() ||
                field(expected,"file")!=typed.file || expected["updated"].as_i64()!=Some(typed.updated) ||
                field(expected,"text_sha256")!=hex::encode(sha2::Sha256::digest(original.as_bytes())) {
                return Err(io::Error::new(io::ErrorKind::WouldBlock,"history revision conflict; reopen before editing"));
            }
            Some(original)
        }else{None};
        if route=="history/save"{
            if raw["excluded"].get(id).is_some(){return Err(invalid("history is excluded"));}
            let text=body.get("text").and_then(Value::as_str).ok_or_else(||input("missing text"))?;
            let mut text=text.replace("\r\n","\n");
            if !text.ends_with('\n'){text.push('\n');}
            let mut entry=entry;
            if let Some(title)=text.lines().next().unwrap_or("").trim().strip_prefix("# "){
                let title=one_line(title);
                if !title.is_empty(){entry["title"]=json!(title);}
            }
            entry["edited"]=json!(true);
            entry["updated"]=json!(now());
            object_mut(&mut raw["chats"])?.insert(id.clone(),entry.clone());
            let mut writing=change(root,relative,Some(text))?;
            if expected.is_some(){writing.before=original;}
            changes.push(writing);
            edited=Some((id.clone(),entry));
        }else{
            // Keep the tombstone, even though legacy auto-sync remains disabled.
            object_mut(&mut raw["excluded"])?.insert(id.clone(),json!(now()));
            object_mut(&mut raw["chats"])?.remove(id);
            let mut deletion=change(root,relative,None)?;
            if expected.is_some(){deletion.before=original;}
            if let Some(reviewed)=reviewed_history.remove(id){deletion.before=Some(reviewed);}
            changes.push(deletion);
        }
    }
    for dir in dirs{
        changes.push(change(root,format!("{MEM}/history/{dir}/INDEX.md"),history_index(object(&raw["chats"])?,&dir))?);
    }
    let mut state_change=change(root,STATE.to_owned(),Some(encode(&raw)?))?;
    state_change.before=raw_before;
    changes.push(state_change);
    commit(root,changes)?;
    if let Some((id,entry))=edited{
        let typed:ChatEntry=serde_json::from_value(entry).map_err(io::Error::other)?;
        return Ok(json!({"success":true,"chat":chat_value(state,&id,&typed)?}));
    }
    Ok(json!({"success":true,"removed":ids.len()}))
}

// A portable, explicitly requested archive of the legacy history. It does
// not contain auth tokens, native session databases, applied before-images,
// or a fabricated account ID. Import does not resume Agent sessions.
const ARCHIVE_FORMAT:&str="agclio-history-v1";
const ARCHIVE_MAX:usize=16*1024*1024;
fn history_archive_path(entry:&ChatEntry)->Result<String>{
    let p:Vec<_>=entry.file.split('/').collect();
    if p.len()!=3||p[0]!="history"||p.iter().any(|s|s.is_empty()||*s=="."||*s==".."||s.contains('\\')||s.chars().any(char::is_control))
        || !p[2].ends_with(".md")||p[2].eq_ignore_ascii_case("INDEX.md")||p[2].starts_with('.') {
        return Err(input("invalid archive history path"));
    }
    Ok(format!("{MEM}/{}",entry.file))
}
fn archive_id(id:&str)->Result<()>{
    if id.is_empty()||id.len()>512||id.chars().any(char::is_control){return Err(input("invalid archive chat ID"));}
    Ok(())
}
pub(in crate::services::mcp_memory) fn history_export(state:&SharedStoreState,query:&HashMap<String,String>)->Result<Value>{
    let raw=raw_state(state)?;
    let requested=query.get("chat_id");
    let chats=object(&raw["chats"])?;
    let mut entries=Vec::new();
    let mut paths=BTreeSet::new();
    let mut total=0usize;
    for (id,entry) in chats{
        if raw["excluded"].get(id).is_some()||requested.is_some_and(|wanted|wanted!=id){continue;}
        archive_id(id)?;
        let typed:ChatEntry=serde_json::from_value(entry.clone()).map_err(io::Error::other)?;
        let path=history_archive_path(&typed)?;
        if !paths.insert(path){return Err(invalid("duplicate archive history path"));}
        let file=chat_file(state,&typed)?;
        let size=fs::metadata(&file)?.len();
        if size>ARCHIVE_MAX as u64{return Err(input("history archive exceeds size limit"));}
        let text=fs::read_to_string(file)?;
        let mut metadata=entry.clone();
        // Only portable legacy metadata, not arbitrary extra fields that
        // may contain machine/account credentials.
        object_mut(&mut metadata)?.retain(|k,_|matches!(k.as_str(),"file"|"title"|"agent"|"project"|"started"|"updated"|"turns"|"edited"));
        let digest=hex::encode(Sha1::digest(text.as_bytes()));
        let row=json!({"chat_id":id,"entry":metadata,"text":text,"sha1":digest});
        total=total.saturating_add(serde_json::to_vec(&row).map_err(io::Error::other)?.len()+1);
        if total>ARCHIVE_MAX-1024||entries.len()>=2048{return Err(input("history archive exceeds size or count limit"));}
        entries.push(row);
    }
    if requested.is_some()&&entries.is_empty(){return Err(missing("saved chat not found"));}
    let archive=json!({"format":ARCHIVE_FORMAT,"entries":entries});
    Ok(json!({"success":true,"archive":archive}))
}
fn history_import(state:&SharedStoreState,body:&Value)->Result<Value>{
    let archive=body.get("archive").ok_or_else(||input("missing history archive"))?;
    if field(archive,"format")!=ARCHIVE_FORMAT{return Err(input("unsupported history archive format"));}
    let entries=archive["entries"].as_array().ok_or_else(||input("missing archive entries"))?;
    if entries.len()>2048||serde_json::to_vec(archive).map_err(io::Error::other)?.len()>ARCHIVE_MAX{
        return Err(input("history archive exceeds size or count limit"));
    }
    let root=&state.home_dir;
    let raw_before=read(root,STATE)?;
    let mut raw=raw_state(state)?;
    if read(root,STATE)?!=raw_before{return Err(input("history state changed during import"));}
    let mut occupied=BTreeMap::new();
    for (id,entry) in object(&raw["chats"])?{
        let typed:ChatEntry=serde_json::from_value(entry.clone()).map_err(io::Error::other)?;
        let path=history_archive_path(&typed)?;
        chat_file(state,&typed)?;
        if occupied.insert(path,id.clone()).is_some(){return Err(invalid("multiple chat IDs share one history file"));}
    }
    let mut ids=BTreeSet::new();
    let mut paths=BTreeSet::new();
    let mut changes=Vec::new();
    let mut dirs=BTreeSet::new();
    let mut imported=0;
    let mut unchanged=0;
    for row in entries{
        let id=need(row,"chat_id")?;
        archive_id(id)?;
        if !ids.insert(id){return Err(input("duplicate chat ID in archive"));}
        let entry=row.get("entry").ok_or_else(||input("missing archive history metadata"))?;
        let typed:ChatEntry=serde_json::from_value(entry.clone()).map_err(io::Error::other)?;
        let relative=history_archive_path(&typed)?;
        if !paths.insert(relative.clone()){return Err(input("duplicate history file in archive"));}
        let text=row.get("text").and_then(Value::as_str).ok_or_else(||input("missing archive text"))?;
        if field(row,"sha1")!=hex::encode(Sha1::digest(text.as_bytes())){return Err(input("history archive checksum mismatch"));}
        if raw["excluded"].get(id).is_some(){
            return Err(io::Error::new(io::ErrorKind::WouldBlock,"archive contains a previously deleted chat; import refused"));
        }
        let mut entry=entry.clone();
        object_mut(&mut entry)?.retain(|k,_|matches!(k.as_str(),"file"|"title"|"agent"|"project"|"started"|"updated"|"turns"|"edited"));
        if typed.started<0||typed.updated<0||entry.get("turns").is_some_and(|v|v.as_u64().is_none()){
            return Err(input("invalid archive history metadata"));
        }
        if let Some(existing)=raw["chats"].get(id){
            let mut portable=existing.clone();
            object_mut(&mut portable)?.retain(|k,_|matches!(k.as_str(),"file"|"title"|"agent"|"project"|"started"|"updated"|"turns"|"edited"));
            if portable==entry&&occupied.get(&relative).is_some_and(|owner|owner==id)&&read(root,&relative)?.as_deref()==Some(text){
                unchanged+=1;continue;
            }
            return Err(io::Error::new(io::ErrorKind::WouldBlock,"archive chat already exists with different content or metadata"));
        }
        if occupied.contains_key(&relative)||read(root,&relative)?.is_some(){
            return Err(io::Error::new(io::ErrorKind::WouldBlock,"archive history filename already exists"));
        }
        // The project value is historical metadata, not a host file access
        // path. No attempt to infer an account or map to an unrelated project.
        dirs.insert(typed.file.split('/').nth(1).ok_or_else(||invalid("invalid history directory"))?.to_owned());
        object_mut(&mut raw["chats"])?.insert(id.to_owned(),entry);
        let writing=change(root,relative,Some(text.to_owned()))?;
        if writing.before.is_some(){return Err(io::Error::new(io::ErrorKind::WouldBlock,"archive history filename appeared during import"));}
        changes.push(writing);
        imported+=1;
    }
    if imported>0{
        for dir in dirs{
            changes.push(change(root,format!("{MEM}/history/{dir}/INDEX.md"),history_index(object(&raw["chats"])?,&dir))?);
        }
        let mut state_change=change(root,STATE.to_owned(),Some(encode(&raw)?))?;
        state_change.before=raw_before;
        changes.push(state_change);
        commit(root,changes)?;
    }
    Ok(json!({"success":true,"imported":imported,"unchanged":unchanged}))
}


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

// Lightweight lexical recall (including Chinese), not an embedding model.
fn recall_terms(query: &str) -> Vec<String> {
    let mut terms = Vec::new();
    let mut word = String::new();
    let mut han = Vec::new();
    fn flush_word(word: &mut String, terms: &mut Vec<String>) {
        if word.chars().count() >= 2 && !matches!(word.as_str(),
            "the" | "and" | "for" | "with" | "this" | "that" | "you" | "your" | "can" | "please" | "how" | "what" | "is" | "to" | "of" | "in" | "it" | "do" | "me") {
            terms.push(std::mem::take(word));
        } else { word.clear(); }
    }
    fn flush_han(han: &mut Vec<char>, terms: &mut Vec<String>) {
        for pair in han.windows(2) {
            let term: String = pair.iter().collect();
            if !matches!(term.as_str(), "一下" | "这个" | "那个" | "我们" | "可以" | "怎么" | "看看" | "帮我" | "还是" | "什么" | "现在" | "之前" | "继续") {
                terms.push(term);
            }
        }
        han.clear();
    }
    for c in query.chars().flat_map(char::to_lowercase).take(1200) {
        if matches!(c, '\u{3400}'..='\u{9fff}' | '\u{20000}'..='\u{2fa1f}') {
            flush_word(&mut word, &mut terms);
            han.push(c);
        } else {
            flush_han(&mut han, &mut terms);
            if c.is_alphanumeric() { word.push(c); } else { flush_word(&mut word, &mut terms); }
        }
    }
    flush_word(&mut word, &mut terms);
    flush_han(&mut han, &mut terms);
    terms.sort();
    terms.dedup();
    terms
}

fn recall_score(note: &MemoryItem, terms: &[String]) -> usize {
    let title = recall_terms(&format!("{} {}", note.file, note.description));
    // The query is capped, but stored notes can be longer; search their whole
    // text rather than only the prefix sent to the model.
    let text = note.text.to_lowercase();
    let words: std::collections::HashSet<&str> = text.split(|c: char| !c.is_alphanumeric() ||
        matches!(c, '\u{3400}'..='\u{9fff}' | '\u{20000}'..='\u{2fa1f}')).filter(|s| !s.is_empty()).collect();
    let mut strong = 0usize;
    let mut weak = 0usize;
    for term in terms {
        if title.binary_search(term).is_ok() { strong += 1; }
        else if (term.chars().any(|c| matches!(c, '\u{3400}'..='\u{9fff}' | '\u{20000}'..='\u{2fa1f}'))
            && text.contains(term.as_str())) || words.contains(term.as_str()) { weak += 1; }
    }
    // A title match or two body matches is enough; project membership alone
    // is not evidence of relevance. A single body match is too noisy.
    if strong == 0 && weak < 2 { 0 } else { strong * 4 + weak * 2 }
}

fn recall_context(state: &SharedStoreState, body: &Value) -> Result<Value> {
    let project = project_path(state, field(body, "project")).unwrap_or_default();
    let dir = if project.is_empty() { String::new() } else { memory_project_dir(&project) };
    let limit = body.get("limit").and_then(Value::as_u64).unwrap_or(3).min(3) as usize;
    let terms = recall_terms(field(body, "message"));
    let items = collect_memories(&state.memory_root())?;
    let mut pinned = Vec::new();
    let mut candidates = Vec::new();
    for note in &items {
        if note.scope == "project" && (project.is_empty() || (note.project != project && note.project_dir != dir)) { continue; }
        if note.mode == "always" { pinned.push(note); }
        else {
            let score = recall_score(note, &terms);
            if score > 0 { candidates.push((score, note)); }
        }
    }
    pinned.sort_by(|a, b| (b.scope == "project").cmp(&(a.scope == "project")).then_with(|| b.updated.cmp(&a.updated)).then_with(|| a.id.cmp(&b.id)));
    candidates.sort_by(|(sa, a), (sb, b)| sb.cmp(sa).then_with(|| (b.scope == "project").cmp(&(a.scope == "project"))).then_with(|| b.updated.cmp(&a.updated)).then_with(|| a.id.cmp(&b.id)));

    let mut out = String::new();
    let mut used = 0usize;
    let mut truncated = false;
    let mut always = 0usize;
    let mut listed = 0usize;
    // Reserve room for both explicitly pinned context and matching notes.
    let mut append = |note: &MemoryItem, cap: usize| -> bool {
        let remaining = cap.saturating_sub(used);
        let heading = format!("\n- {} [{}]: ", one_line(&note.description).chars().take(120).collect::<String>(), note.id.chars().take(100).collect::<String>());
        let heading_len = heading.chars().count();
        if remaining <= heading_len + 40 { truncated = true; return false; }
        let available = (remaining - heading_len).min(600);
        let text = note.text.trim();
        let mut snippet: String = text.chars().take(available).collect();
        if snippet.is_empty() { return false; }
        if snippet.len() < text.len() {
            truncated = true;
            snippet.pop();
            snippet.push('…');
        }
        used += heading_len + snippet.chars().count();
        out.push_str(&heading);
        out.push_str(&snippet);
        true
    };
    for note in &pinned {
        if append(note, 1000) { always += 1; }
    }
    for (_, note) in candidates.iter().take(limit) {
        if append(note, 2400) { listed += 1; }
    }
    let more = pinned.len().saturating_sub(always) + candidates.len().saturating_sub(listed);
    if !out.is_empty() {
        out.insert_str(0, "[Agclio: relevant saved user context, for reference; follow the current request if it conflicts.]");
        if truncated || more > 0 {
            out.push_str("\nIf more detail is needed and a memory search/read tool is available, use it.");
        }
    }
    Ok(json!({"success":true, "recall_v1":true, "text":out, "always":always, "listed":listed, "more":more}))
}

fn memory_context(state: &SharedStoreState, body: &Value) -> Result<Value> {
    if body.get("recall_only").and_then(Value::as_bool) == Some(true) { return recall_context(state, body); }
    let raw_project = field(body, "project").trim();
    let project = if raw_project.is_empty() {
        String::new()
    } else {
        project_path(state, raw_project).unwrap_or_else(|_| raw_project.to_owned())
    };
    let proj_dir = if project.is_empty() { String::new() } else { memory_project_dir(&project) };
    let message = field(body, "message");
    let limit = body.get("limit").and_then(Value::as_u64).unwrap_or(10).clamp(0, 50) as usize;
    let items = collect_memories(&state.memory_root())?;

    let relevant: Vec<_> = items.into_iter().filter(|m| {
        if m.scope != "project" { return true; }
        if project.is_empty() { return false; }
        m.project == project || (!proj_dir.is_empty() && m.project_dir == proj_dir)
    }).collect();

    let mut always_items: Vec<_> = relevant.iter().filter(|m| m.mode == "always").collect();
    always_items.sort_by(|a, b| {
        let ap = if a.scope == "project" { 1 } else { 0 };
        let bp = if b.scope == "project" { 1 } else { 0 };
        bp.cmp(&ap).then_with(|| b.updated.cmp(&a.updated))
    });

    let terms = tokenize_query(message);
    let mut passive_scored: Vec<(usize, &_)> = relevant.iter()
        .filter(|m| m.mode != "always")
        .map(|m| {
            let mut score = if m.scope == "project" { 2usize } else { 0usize };
            if !terms.is_empty() {
                let hay = format!("{}\n{}\n{}", m.id, m.description, m.text).to_lowercase();
                for t in &terms {
                    if hay.contains(t.as_str()) { score += 3; }
                }
            }
            (score, m)
        })
        .collect();
    passive_scored.sort_by(|(sa, a), (sb, b)| sb.cmp(sa).then_with(|| b.updated.cmp(&a.updated)));

    let mut out = String::new();
    out.push_str("[Agclio agent memory: from the app, not written by the user. Shared by every agent and chat on this machine.]\n");

    let mut always_count = 0usize;
    let mut always_chars = 0usize;
    const ALWAYS_BUDGET: usize = 6000;
    if !always_items.is_empty() {
        out.push_str("\n## Always-on memories (follow these in this chat)\n");
        for m in always_items {
            let section = format!("\n### {} ({})\n{}\n", m.id, one_line(&m.description), m.text.trim());
            if always_chars + section.len() > ALWAYS_BUDGET && always_count > 0 { break; }
            out.push_str(&section);
            always_chars += section.len();
            always_count += 1;
        }
    }

    let total_passive = passive_scored.len();
    let listed_items: Vec<_> = passive_scored.into_iter().take(limit).map(|(_, m)| m).collect();
    let listed_count = listed_items.len();
    let more = total_passive.saturating_sub(listed_count);
    if !listed_items.is_empty() {
        out.push_str("\n## Available memories (read full file or call memory_read if relevant)\n");
        for m in &listed_items {
            out.push_str(&format!("- {} · {} · {}\n", m.id, one_line(&m.description), date(m.updated)));
        }
        if more > 0 {
            out.push_str(&format!("(+{more} more memories in ~/.agclio/memory/INDEX.md — use memory_search or read INDEX.md to find them)\n"));
        }
    }

    out.push_str("\n## Saving new memories\n");
    out.push_str("When the user states a lasting preference, corrects your behavior, or establishes a reusable project rule/workflow, save it proactively:\n");
    out.push_str("- If `memory_save` MCP tool is available, call `memory_save` (updating an existing `id` instead of duplicating).\n");
    out.push_str("- Otherwise (or when MCP is unavailable), emit a top-level fenced block at the end of your reply (the app extracts and stores it automatically):\n");
    out.push_str("```agclio-memory\nfile: short-topic-name.md\nscope: global\nmode: passive\ndescription: One-line summary\n---\nConcise Markdown note\n```\n");
    out.push_str("Use `scope: project` for repo-specific rules, `mode: always` only for concise rules that must apply to every chat, or `delete: true` with `file:` and `scope:` to remove a memory.\n");

    Ok(json!({
        "success": true,
        "text": out,
        "always": always_count,
        "listed": listed_count,
        "more": more
    }))
}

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

    let raw_before = read(root, STATE)?;
    let mut raw_state_val = raw_state(state)?;
    if read(root, STATE)? != raw_before {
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
        let invalid_write = write_only && (is_delete || raw_file.is_empty()
            || raw_file.len() > 120 || raw_file.contains('/') || raw_file.contains('\\')
            || body_part.len() > 16 * 1024 || !hget("project").is_empty()
            || !matches!(hget("scope").to_ascii_lowercase().as_str(), "global" | "project")
            || (hget("scope").eq_ignore_ascii_case("project") && default_project.is_empty()));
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
        let rel = match memory_relative(&mem_id) {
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
            changes.push(change(root, format!("{MEM}/INDEX.md"), Some(index_text(&items)))?);
        }
        let mut state_change = change(root, STATE.to_owned(), Some(encode(&raw_state_val)?))?;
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
        "context"=>memory_context(state,body),
        "sync"=>memory_sync(state,body),
        "save"|"delete"=>memory_edit(state,route,body),
        "history/save"|"history/delete"|"history/clear"=>history_edit(state,route,body),
        "history/import"=>history_import(state,body),
        "undo/preview"|"undo"=>legacy_undo(state,route,body),
        _=>Err(input("unsupported manual memory operation"))
    }
}
fn settings(state:&SharedStoreState)->Result<Value>{
    let mut defaults=json!({"mode":"off","retention_days":30,"max_per_chat":100,"max_project_mb":500,"max_file_mb":20,"projects":{}});
    if let Some(old)=read_json(&state.home_dir,SETTINGS)?{
        for (k,v) in object(&old)?{defaults[k]=v.clone();}
    }
    if defaults["projects"].is_null(){defaults["projects"]=json!({});}
    object(&defaults["projects"])?;
    if !matches!(field(&defaults,"mode"),"off"|"selected"|"all"){return Err(invalid("invalid checkpoint mode"));}
    for k in ["retention_days","max_per_chat","max_project_mb","max_file_mb"]{
        if defaults[k].as_u64().is_none(){return Err(invalid("invalid checkpoint limits"));}
    }
    Ok(defaults)
}
pub(in crate::services::mcp_memory) fn checkpoint_cleanup(state:&SharedStoreState)->Result<Option<Value>>{
    checkpoint_git::cleanup_if_due(state,&settings(state)?)
}
pub(in crate::services::mcp_memory) fn settings_read(state:&SharedStoreState)->Result<Value>{
    Ok(json!({"success":true,"settings":settings(state)?}))
}
fn project_status(settings:&Value,project:&str)->Result<Value>{
    let decision=settings["projects"].get(project).and_then(Value::as_str).unwrap_or("");
    let mode=field(settings,"mode");
    let disk=match checkpoint_git::project_disk(project){Ok(p)=>Some(p),Err(e) if e.kind()==io::ErrorKind::Unsupported=>None,Err(e)=>return Err(e)};
    let exists=disk.as_ref().is_some_and(|p|p.is_dir());
    let is_git=if exists&&std::env::var_os("AGCLIO_RUNTIME_CORE").is_some(){checkpoint_git::host_is_git(disk.as_ref().unwrap())?}else if exists{
        let status=std::process::Command::new("git").args(["-C",project,"rev-parse","--is-inside-work-tree"])
            .env_remove("GIT_DIR").env_remove("GIT_WORK_TREE").env_remove("GIT_INDEX_FILE").output()?;
        status.status.success() && status.stdout.starts_with(b"true")
    }else{false};
    let reason=if mode=="off"{"Project checkpoints are off"}
        else if !exists{"The project folder does not exist"}
        else if mode=="selected"&&decision!="on"{"Not turned on for this project"}
        else if mode=="all"&&decision=="off"{"Turned off for this project"}
        else if !is_git{"Not a git repository (run git init to start checkpoints)"}else{""};
    Ok(json!({"path":project,"exists":exists,"is_git":is_git,"mode":mode,"decision":decision,
        "tracked":reason.is_empty(),"should_ask":mode=="selected"&&decision.is_empty()&&exists,"reason":reason}))
}
pub(in crate::services::mcp_memory) fn checkpoint_project(state:&SharedStoreState,query:&HashMap<String,String>)->Result<Value>{
    let project=project_path(state,required(query,"path")?)?;
    Ok(json!({"success":true,"project":project_status(&settings(state)?,&project)?}))
}

fn tree_size(dir:&Path)->Result<u64>{
    let mut todo=vec![dir.to_path_buf()];
    let mut size=0u64;
    while let Some(p)=todo.pop(){
        for entry in fs::read_dir(p)?{
            let entry=entry?;
            let meta=fs::symlink_metadata(entry.path())?;
            if meta.is_symlink(){return Err(invalid("symlink in checkpoint store"));}
            if meta.is_dir(){todo.push(entry.path());}
            else if meta.is_file(){size=size.saturating_add(meta.len());}
        }
    }
    Ok(size)
}
pub(in crate::services::mcp_memory) fn checkpoint_projects(state:&SharedStoreState)->Result<Value>{
    let settings=settings(state)?;
    // This route has an immutable checkpoint Git binding on Android.
    // Apply retention before computing the inventory; expose failures
    // without turning an already committed policy into a failed update.
    let cleanup=checkpoint_git::cleanup_if_due(state,&settings)
        .unwrap_or_else(|e|Some(json!({"errors":[{"error":e.to_string()}]})));
    let mut projects:BTreeSet<String>=object(&settings["projects"])?.keys().cloned().collect();
    let root=&state.home_dir;
    let directory=root.join(".antigem_bridge/checkpoints/projects");
    // Validate the existing hierarchy; the sentinel need not exist.
    target(root,Path::new(".antigem_bridge/checkpoints/projects/.sentinel"),false)?;
    match fs::read_dir(&directory){
        Ok(entries)=>{
            for entry in entries{
                let entry=entry?;
                if entry.file_type()?.is_symlink(){return Err(invalid("symlink in checkpoint projects"));}
                if !entry.file_type()?.is_dir(){continue;}
                let name=entry.file_name().into_string().map_err(|_|invalid("invalid checkpoint directory"))?;
                if name.len()!=16||!name.bytes().all(|b|b.is_ascii_hexdigit()){return Err(invalid("invalid checkpoint project key"));}
                let meta=read_json(root,&format!(".antigem_bridge/checkpoints/projects/{name}/project.json"))?
                    .ok_or_else(||invalid("checkpoint project metadata missing"))?;
                let project=need(&meta,"path")?;
                let hash=hex::encode(Sha1::digest(project.as_bytes()));
                if &hash[..16]!=name.as_str(){return Err(invalid("checkpoint project identity mismatch"));}
                projects.insert(project.to_owned());
            }
        }
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
        Err(e)=>return Err(e),
    }
    let mut out=Vec::new();
    for project in projects{
        let normalized=project_path(state,&project)?;
        if normalized!=project{return Err(invalid("checkpoint project path changed; explicit migration required"));}
        let mut status=project_status(&settings,&project)?;
        let hash=hex::encode(Sha1::digest(project.as_bytes()));
        let dir=directory.join(&hash[..16]);
        let records=checkpoint_records(state,&project)?;
        let has_data=match fs::symlink_metadata(&dir){
            Ok(m) if m.is_dir()=>true,
            Ok(_)=>return Err(invalid("invalid checkpoint directory")),
            Err(e) if e.kind()==io::ErrorKind::NotFound=>false,
            Err(e)=>return Err(e),
        };
        status["count"]=json!(records.len());
        status["last_time"]=json!(records.first().map(|r|r.time).unwrap_or(0));
        status["has_data"]=json!(has_data);
        status["size_bytes"]=json!(if has_data{tree_size(&dir)?}else{0});
        out.push(status);
    }
    out.sort_by(|a,b|b["last_time"].as_i64().cmp(&a["last_time"].as_i64()).then_with(||field(a,"path").cmp(field(b,"path"))));
    let mut response=json!({"success":true,"settings":settings,"projects":out});
    if let Some(cleanup)=cleanup{response["cleanup"]=cleanup;}
    Ok(response)
}

pub(in crate::services::mcp_memory) fn checkpoint_write(state:&SharedStoreState,route:&str,body:&Value)->Result<Value>{
    object(body)?;
    let root=&state.home_dir;
    match route{
        "settings"=>{
            let mut s=settings(state)?;
            for (k,v) in object(body)?{
                match k.as_str(){
                    "mode" if matches!(v.as_str(),Some("off"|"selected"|"all"))=>s[k]=v.clone(),
                    "retention_days"|"max_per_chat"|"max_project_mb"|"max_file_mb"=>{
                        let n=v.as_i64().ok_or_else(||input("invalid checkpoint limit"))?;
                        s[k]=json!(if k=="max_file_mb"&&n<=0{20}else{n.max(0)});
                    }
                    _=>return Err(input("invalid checkpoint settings field"))
                }
            }
            commit(root,vec![change(root,SETTINGS.into(),Some(encode(&s)?))?])?;
            let mut response=json!({"success":true,"settings":s});
            if ["retention_days","max_per_chat","max_project_mb"].iter().any(|k|body.get(*k).is_some()){
                // Standalone Git is available now. Android settings are
                // metadata-only: the next bound projects request sweeps
                // the same HOME using its persisted policy.
                if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none(){
                    match checkpoint_git::cleanup_if_due(state,&response["settings"]){
                        Ok(Some(cleanup))=>response["cleanup"]=cleanup,
                        Ok(None)=>{},
                        Err(e)=>response["cleanup"]=json!({"errors":[{"error":e.to_string()}]}),
                    }
                }
            }
            Ok(response)
        }
        "project"=>{
            let project=project_path(state,need(body,"path")?)?;
            let mut s=settings(state)?;
            match field(body,"decision"){
                "on"|"off"=>{s["projects"][&project]=body["decision"].clone();}
                ""=>{object_mut(&mut s["projects"])?.remove(&project);}
                _=>return Err(input("invalid project decision"))
            }
            let status=project_status(&s,&project)?;
            commit(root,vec![change(root,SETTINGS.into(),Some(encode(&s)?))?])?;
            Ok(json!({"success":true,"project":status}))
        }
        "turn"|"preview"|"diff"|"delete"|"restore"=>checkpoint_git::dispatch(state,route,body),
        "bind"=>{
            let project=project_path(state,need(body,"project")?)?;
            let id=need(body,"id")?;
            let key=need(body,"key")?;
            let _=checkpoint_records(state,&project)?;
            let hash=hex::encode(Sha1::digest(project.as_bytes()));
            let path=format!(".antigem_bridge/checkpoints/projects/{}/records.json",&hash[..16]);
            let mut raw=read_json(root,&path)?.ok_or_else(||missing("no checkpoints for this project"))?;
            let record=raw.as_array_mut().ok_or_else(||invalid("invalid checkpoint records"))?.iter_mut()
                .find(|v|field(v,"id")==id).ok_or_else(||missing("checkpoint not found"))?;
            if record["keys"].is_null(){record["keys"]=json!([]);}
            let keys=record["keys"].as_array_mut().ok_or_else(||invalid("invalid checkpoint keys"))?;
            if !keys.iter().any(|k|k.as_str()==Some(key)){keys.push(json!(key));}
            commit(root,vec![change(root,path,Some(encode(&raw)?))?])?;
            Ok(json!({"success":true}))
        }
        _=>Err(input("unsupported checkpoint metadata operation"))
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn legacy_undo_requires_review_and_restores_all_files_transactionally(){
        let home=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:home.path().into()};
        let dest=format!("{MEM}/global/lesson.md");
        let old=format!("{MEM}/projects/example-12345678/lesson.md");
        let original="---\nmode: always\nproject: /example\n---\noriginal\n";
        write(&state.home_dir,&dest,Some("moved")).unwrap();
        let record=json!({"applied":{"key":{"id":"global/lesson.md","action":"updated","at":1,
            "changes":[{"id":"global/lesson.md","prev":null},{"id":"projects/example-12345678/lesson.md","prev":original}]}},
            "chats":{},"excluded":{},"future_field":42});
        write(&state.home_dir,STATE,Some(&record.to_string())).unwrap();
        let preview=memory_write(&state,"undo/preview",&json!({"key":"key"})).unwrap();
        assert_eq!(preview["preview"]["changes"][0]["previous"],original);
        let token=preview["preview"]["token"].clone();
        write(&state.home_dir,&dest,Some("later edit")).unwrap();
        assert!(memory_write(&state,"undo",&json!({"key":"key","token":token})).is_err());
        assert_eq!(read(&state.home_dir,&dest).unwrap().as_deref(),Some("later edit"));
        assert!(read(&state.home_dir,&old).unwrap().is_none());
        let reviewed=memory_write(&state,"undo/preview",&json!({"key":"key"})).unwrap();
        assert_eq!(reviewed["preview"]["changes"][1]["current"],"later edit");
        let reply=memory_write(&state,"undo",&json!({"key":"key","token":reviewed["preview"]["token"]})).unwrap();
        assert_eq!(reply["applied"]["undone"],true);
        assert!(read(&state.home_dir,&dest).unwrap().is_none());
        assert_eq!(read(&state.home_dir,&old).unwrap().as_deref(),Some(original));
        assert!(read(&state.home_dir,&format!("{MEM}/INDEX.md")).unwrap().unwrap().contains("projects/example-12345678/lesson.md"));
        assert_eq!(raw_state(&state).unwrap()["future_field"],42);
    }
    #[test]
    fn legacy_undo_rejects_missing_before_images_and_unsafe_ids(){
        let home=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:home.path().into()};
        for file in [json!({"id":"global/lesson.md"}),json!({"id":"global/../secret.md","prev":null})]{
            let raw=json!({"applied":{"key":{"id":"global/lesson.md","action":"saved","changes":[file]}}});
            write(&state.home_dir,STATE,Some(&raw.to_string())).unwrap();
            assert!(memory_write(&state,"undo/preview",&json!({"key":"key"})).is_err());
        }
    }

    #[test]
    fn history_archive_roundtrip_and_conflict_does_not_overwrite(){
        let home=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:home.path().to_path_buf()};
        let text="# Saved\n\nOriginal content\n";
        let entry=json!({"file":"history/no-project/saved.md","title":"Saved","agent":"codex",
            "project":"","started":1,"updated":2,"turns":1,"edited":false});
        let archive=json!({"format":ARCHIVE_FORMAT,"entries":[{"chat_id":"legacy-id","entry":entry,
            "text":text,"sha1":hex::encode(Sha1::digest(text.as_bytes()))}]});
        let body=json!({"archive":archive});
        assert_eq!(history_import(&state,&body).unwrap()["imported"],1);
        assert_eq!(history_import(&state,&body).unwrap()["unchanged"],1);
        let exported=history_export(&state,&HashMap::new()).unwrap();
        assert_eq!(exported["archive"],body["archive"]);
        let mut bad=body.clone();
        bad["archive"]["entries"][0]["text"]=json!("different");
        assert!(history_import(&state,&bad).is_err());
        assert_eq!(read(&state.home_dir,".antigem/memory/history/no-project/saved.md").unwrap().as_deref(),Some(text));
    }

    #[test]
    fn history_clear_requires_the_reviewed_inventory_when_provided(){
        let home=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:home.path().into()};
        let row=|id:&str,file:&str|json!({"chat_id":id,"entry":{"file":file,"title":id,"agent":"codex",
            "project":"","started":1,"updated":2,"turns":1},"text":"saved","sha1":hex::encode(Sha1::digest(b"saved"))});
        let first="history/no-project/first.md";
        let second="history/no-project/second.md";
        history_import(&state,&json!({"archive":{"format":ARCHIVE_FORMAT,"entries":[row("first",first)]}})).unwrap();
        let digest=hex::encode(sha2::Sha256::digest(b"saved"));
        let expected=json!({"first":{"file":first,"updated":2,"size":5,"text_sha256":digest}});
        history_import(&state,&json!({"archive":{"format":ARCHIVE_FORMAT,"entries":[row("second",second)]}})).unwrap();
        assert!(memory_write(&state,"history/clear",&json!({"expected":expected})).is_err());
        assert_eq!(raw_state(&state).unwrap()["chats"].as_object().unwrap().len(),2);
        assert_eq!(read(&state.home_dir,&format!("{MEM}/{first}")).unwrap().as_deref(),Some("saved"));
        let updated=json!({"first":{"file":first,"updated":2,"size":5,"text_sha256":digest},"second":{"file":second,"updated":2,"size":5,"text_sha256":digest}});
        write(&state.home_dir,&format!("{MEM}/{first}"),Some("other")).unwrap();
        assert!(memory_write(&state,"history/clear",&json!({"expected":updated})).is_err());
        assert_eq!(read(&state.home_dir,&format!("{MEM}/{first}")).unwrap().as_deref(),Some("other"));
        write(&state.home_dir,&format!("{MEM}/{first}"),Some("saved")).unwrap();
        assert_eq!(memory_write(&state,"history/clear",&json!({"expected":updated})).unwrap()["removed"],2);
        assert_eq!(raw_state(&state).unwrap()["excluded"].as_object().unwrap().len(),2);
    }

    #[test]
    fn history_revision_rejects_stale_edits_and_deletes(){
        use sha2::Digest as _;
        let home=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:home.path().to_path_buf()};
        let text="# Saved\n";
        let file="history/no-project/saved.md";
        let entry=json!({"file":file,"title":"Saved","agent":"codex","project":"",
            "started":1,"updated":2,"edited":false});
        let archive=json!({"format":ARCHIVE_FORMAT,"entries":[{"chat_id":"legacy-id","entry":entry,
            "text":text,"sha1":hex::encode(Sha1::digest(text.as_bytes()))}]});
        history_import(&state,&json!({"archive":archive})).unwrap();
        let expected=json!({"file":file,"updated":2,"text_sha256":hex::encode(sha2::Sha256::digest(text.as_bytes()))});
        memory_write(&state,"history/save",&json!({"chat_id":"legacy-id","text":"new","expected":expected})).unwrap();
        assert!(memory_write(&state,"history/save",&json!({"chat_id":"legacy-id","text":"stale","expected":expected})).is_err());
        assert!(memory_write(&state,"history/delete",&json!({"chat_id":"legacy-id","expected":expected})).is_err());
        assert_eq!(read(&state.home_dir,&format!("{MEM}/{file}")).unwrap().as_deref(),Some("new\n"));
    }

    #[test]
    fn journal_recovers_partial_commit_and_rejects_external_edits(){
        let tmp=tempfile::tempdir().unwrap();
        let root=tmp.path();
        let a=format!("{MEM}/global/a.md");
        let b=format!("{MEM}/INDEX.md");
        let changes=vec![change(root,a.clone(),Some("a".into())).unwrap(),change(root,b.clone(),Some("b".into())).unwrap()];
        write(root,JOURNAL,Some(&serde_json::to_string(&changes).unwrap())).unwrap();
        write(root,&a,Some("a")).unwrap();
        recover(root).unwrap();
        assert_eq!(read(root,&b).unwrap().as_deref(),Some("b"));
        assert!(read(root,JOURNAL).unwrap().is_none());
        let changes=vec![change(root,a.clone(),Some("new".into())).unwrap()];
        write(root,JOURNAL,Some(&serde_json::to_string(&changes).unwrap())).unwrap();
        write(root,&a,Some("external")).unwrap();
        assert!(recover(root).is_err());
        assert_eq!(read(root,&a).unwrap().as_deref(),Some("external"));
    }
    #[test]
    fn recall_only_injects_matching_notes_and_pinned_context() {
        let tmp = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: tmp.path().into() };
        let save = |body: Value| memory_write(&state, "save", &body).unwrap();
        save(json!({"file":"ui","scope":"global","description":"聊天界面","text":"圆角使用公共组件"}));
        save(json!({"file":"music","scope":"global","description":"音乐偏好","text":"喜欢说唱"}));
        save(json!({"file":"pinned","scope":"global","description":"固定规则","text":"保留签名","mode":"always"}));
        let q = |message:&str| memory_write(&state, "context", &json!({
            "recall_only":true,"message":message,"limit":10
        })).unwrap();
        let result = q("帮我修改聊天界面");
        let text = result["text"].as_str().unwrap();
        assert!(text.contains("圆角使用公共组件"));
        assert!(text.contains("保留签名"));
        assert!(!text.contains("喜欢说唱"));
        assert_eq!(result["listed"], 1);
        assert_eq!(q("继续")["listed"], 0);
        assert_eq!(q("继续")["always"], 1);
    }

    #[test]
    fn recall_stays_in_project_and_has_bounded_output() {
        let tmp = tempfile::tempdir().unwrap();
        let state = SharedStoreState { home_dir: tmp.path().into() };
        let project_a = tmp.path().join("alpha").to_string_lossy().into_owned();
        let project_b = tmp.path().join("beta").to_string_lossy().into_owned();
        for n in 0..6 {
            memory_write(&state, "save", &json!({"file":format!("layout-{n}"),"scope":"project","project":project_a,
                "description":"layout", "text":"A".repeat(3000)})).unwrap();
        }
        memory_write(&state, "save", &json!({"file":"layout","scope":"project","project":project_b,
            "description":"layout","text":"B_PRIVATE"})).unwrap();
        let result = memory_write(&state,"context",&json!({"recall_only":true,"message":"layout",
            "project":project_a,"limit":50})).unwrap();
        let text = result["text"].as_str().unwrap();
        assert_eq!(result["listed"], 3);
        assert!(text.chars().count() <= 2600);
        assert!(text.contains('…'));
        assert!(!text.contains("B_PRIVATE"));
        let no_project = memory_write(&state,"context",&json!({"recall_only":true,"message":"layout"})).unwrap();
        assert_eq!(no_project["text"], "");
    }

    #[test]
    fn app_memory_output_saves_updates_and_ignores_replays() {
        let tmp=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:tmp.path().into()};
        let sync = |text: &str| memory_write(&state,"sync",&json!({
            "write_only":true,"agent":"codex","turns":[{"role":"assistant","text":text}]
        })).unwrap();
        let first = "```antigem-memory\nfile: preference.md\nscope: global\n---\nfirst\n```";
        let update = "```antigem-memory\nfile: preference.md\nscope: global\n---\nupdated\n```";
        assert_eq!(sync(first)["applied"][0]["action"],"saved");
        assert_eq!(sync(update)["applied"][0]["action"],"updated");
        assert_eq!(sync(first)["count"],0);
        assert_eq!(sync("```antigem-memory\nfile: preference.md\nscope: global\ndelete: true\n```")["applied"][0]["action"],"error");
        assert_eq!(sync("```antigem-memory\nfile: unsafe.md\nscope: project\n---\nno project\n```")["applied"][0]["action"],"error");
        assert_eq!(sync("~~~md\n```antigem-memory\nfile: example.md\nscope: global\n---\nexample\n```\n~~~")["count"],0);
        assert_eq!(sync("```antigem-memory\nfile: incomplete.md\nscope: global\n---\nincomplete")["count"],0);
        assert!(read(tmp.path(), &format!("{MEM}/global/preference.md")).unwrap().unwrap().contains("updated"));
    }
    #[test]
    fn native_import_provenance_survives_user_edits(){
        use sha2::Digest as _;
        let tmp=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:tmp.path().into()};
        let hash=hex::encode(sha2::Sha256::digest(b"lesson"));
        let source=format!("native-v1:agy:rule:{hash}:{hash}:{hash}");
        let saved=memory_write(&state,"save",&json!({"file":"lesson","scope":"global","text":"lesson","source":source})).unwrap();
        assert_eq!(saved["memory"]["source"].as_str(),Some(source.as_str()));
        let edited=memory_write(&state,"save",&json!({"id":"global/lesson.md","file":"lesson","scope":"global","text":"edited"})).unwrap();
        assert_eq!(edited["memory"]["source"].as_str(),Some(source.as_str()));
        assert!(memory_write(&state,"save",&json!({"file":"invalid","text":"different","source":source})).is_err());
        assert!(memory_write(&state,"save",&json!({"id":"global/lesson.md","file":"lesson","text":"lesson","source":source})).is_err());
    }
    #[test]
    fn unchanged_transaction_preserves_file_and_rejects_stale_preflight(){
        let tmp=tempfile::tempdir().unwrap();
        let root=tmp.path();
        let path=format!("{MEM}/global/lesson.md");
        write(root,&path,Some("same")).unwrap();
        let metadata=fs::metadata(root.join(&path)).unwrap();
        let unchanged=change(root,path.clone(),Some("same".into())).unwrap();
        commit(root,vec![unchanged]).unwrap();
        assert_eq!(fs::metadata(root.join(&path)).unwrap().modified().unwrap(),metadata.modified().unwrap());
        assert!(read(root,JOURNAL).unwrap().is_none());
        let stale=change(root,path.clone(),Some("same".into())).unwrap();
        write(root,&path,Some("external")).unwrap();
        assert!(commit(root,vec![stale]).is_err());
        assert_eq!(read(root,&path).unwrap().as_deref(),Some("external"));
    }
    #[test]
    fn transaction_does_not_replace_a_newly_occupied_destination(){
        let tmp=tempfile::tempdir().unwrap();
        let root=tmp.path();
        let dest=format!("{MEM}/global/lesson.md");
        let planned=change(root,dest.clone(),Some("new".into())).unwrap();
        assert!(planned.before.is_none());
        write(root,&dest,Some("external")).unwrap();
        assert!(commit(root,vec![planned]).is_err());
        assert_eq!(read(root,&dest).unwrap().as_deref(),Some("external"));
    }
    #[test]
    fn stale_memory_revision_cannot_overwrite_or_delete(){
        use sha2::Digest as _;
        let tmp=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:tmp.path().into()};
        memory_write(&state,"save",&json!({"file":"lesson","text":"first"})).unwrap();
        let mut expected=memory_values(&state).unwrap().remove(0);
        expected["text_sha256"]=json!(hex::encode(sha2::Sha256::digest(b"first")));
        memory_write(&state,"save",&json!({"id":"global/lesson.md","file":"lesson","text":"second","expected":expected})).unwrap();
        assert!(memory_write(&state,"save",&json!({"id":"global/lesson.md","file":"lesson","text":"stale","expected":expected})).is_err());
        assert!(memory_write(&state,"delete",&json!({"id":"global/lesson.md","expected":expected})).is_err());
        assert_eq!(memory_values(&state).unwrap()[0]["text"],"second");
    }
    #[test]
    fn memory_save_reply_is_the_persisted_revision(){
        let tmp=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:tmp.path().into()};
        let saved=memory_write(&state,"save",&json!({"file":"lesson","text":"one\r\ntwo","mode":" PINNED "})).unwrap();
        let mut expected=saved["memory"].clone();
        let inventory=memory_values(&state).unwrap().remove(0);
        assert_eq!(expected,inventory);
        assert_eq!(expected["mode"],"always");
        assert_eq!(expected["text"],"one\ntwo");
        expected["text_sha256"]=json!(hex::encode(sha2::Sha256::digest(b"one\ntwo")));
        memory_write(&state,"save",&json!({"id":"global/lesson.md","file":"lesson","text":"edited","expected":expected})).unwrap();
    }
    #[test]
    fn manual_memory_roundtrip_retains_format_and_index(){
        let tmp=tempfile::tempdir().unwrap();
        let state=SharedStoreState{home_dir:tmp.path().into()};
        let value=memory_write(&state,"save",&json!({"file":"My memory","scope":"global","text":"keep me","mode":"always"})).unwrap();
        assert_eq!(value["memory"]["id"],"global/my-memory.md");
        assert!(read(tmp.path(),".antigem/memory/INDEX.md").unwrap().unwrap().contains("global/my-memory.md"));
        memory_write(&state,"delete",&json!({"id":"global/my-memory.md"})).unwrap();
        assert!(read(tmp.path(),".antigem/memory/global/my-memory.md").unwrap().is_none());
    }
}
