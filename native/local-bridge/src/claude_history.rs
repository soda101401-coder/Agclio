//! Offline native Claude history, with the existing Go archive metadata format.
//! Paths originate in a trusted Android config mapping; no guest path guessing.
use super::*;
use sha2::{Digest,Sha256};
use std::io::{Read,Seek,SeekFrom,Write};
use std::os::unix::fs::OpenOptionsExt;

const MAX_ENTRIES:usize=4096;
const MAX_META:u64=2*1024*1024;
const HEAD:usize=256*1024;
const TAIL:usize=512*1024;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Location { config_dir:PathBuf }
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ReadHistory { config_dir:PathBuf, project:String, session:String, agent:Option<String> }
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Archive { config_dir:PathBuf, project:String, session:String, archived:bool, expected_revision:String }

fn config_dir(path:&FsPath)->io::Result<PathBuf> {
    if !path.is_absolute() {return Err(invalid("Invalid Claude configuration mapping"));}
    let path=std::fs::canonicalize(path)?;
    if !path.is_dir(){return Err(invalid("Claude configuration directory missing"));}
    Ok(path)
}
fn child_dir(parent:&FsPath,name:&str)->io::Result<PathBuf> {
    if name.is_empty()||name=="."||name==".."||name.contains('/')||name.contains('\\')||name.contains('\0') {
        return Err(invalid("Invalid Claude history directory"));
    }
    let p=parent.join(name);
    if !std::fs::symlink_metadata(&p)?.file_type().is_dir() {
        return Err(invalid("Claude history directory is not a real directory"));
    }
    Ok(p)
}
fn open_regular(path:&FsPath)->io::Result<std::fs::File> {
    let file=std::fs::OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW|libc::O_NONBLOCK).open(path)?;
    if !file.metadata()?.is_file(){return Err(invalid("Claude history is not a regular file"));}
    Ok(file)
}
fn bounded(path:&FsPath)->io::Result<Vec<u8>> {
    let mut bytes=Vec::new();
    open_regular(path)?.take(MAX_META+1).read_to_end(&mut bytes)?;
    if bytes.len() as u64>MAX_META {return Err(invalid("Claude metadata exceeds limit"));}
    Ok(bytes)
}
fn archive_read(root:&FsPath)->io::Result<(Value,String)> {
    let bytes=match bounded(&root.join("agy_archived.json")) {
        Ok(v)=>v,
        Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok((json!({"sessions":{}}),"missing".into())),
        Err(e)=>return Err(e),
    };
    let v:Value=serde_json::from_slice(&bytes)?;
    if !v["sessions"].is_object() {return Err(invalid("Invalid existing Claude archive metadata"));}
    Ok((v,hex::encode(Sha256::digest(&bytes))))
}
fn millis(t:SystemTime)->u64 {
    t.duration_since(UNIX_EPOCH).unwrap_or_default().as_millis().min(u64::MAX as u128) as u64
}
fn agent_id(id:&str)->bool {
    id.strip_prefix("agent-").is_some_and(|v|!v.is_empty()&&v.len()<=64&&v.bytes().all(|c|c.is_ascii_alphanumeric()||c==b'_'||c==b'-'))
}
fn prompt(v:&Value)->String {
    let content=&v["message"]["content"];
    let s=content.as_str().or_else(||content.as_array().and_then(|a|a.iter().find_map(|b|
        (b["type"]=="text").then(||b["text"].as_str()).flatten()))).unwrap_or("");
    clean(s,120)
}
fn clean(value:&str,limit:usize)->String {
    // Do not expose hidden context blocks in sidebar titles. A truncated
    // opening block is suppressed rather than leaking its body.
    let mut s=value.to_owned();
    for tag in ["antigem-expansion","attached-files","system-reminder","ide_selection","ide_opened_file","local-command-stdout","local-command-stderr","command-message","command-args"] {
        let prefix=format!("<{tag}");
        let close=format!("</{tag}>");
        while let Some(i)=s.find(&prefix) {
            let end=s[i..].find(&close).map_or(s.len(),|e|i+e+close.len());
            s.replace_range(i..end,"");
        }
    }
    s.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(limit).collect()
}
fn summarize(path:&FsPath,id:&str,sidechain:bool)->io::Result<Option<Value>> {
    let mut file=open_regular(path)?;
    let meta=file.metadata()?;
    let size=meta.len();
    let modified=millis(meta.modified()?);
    let mut head=Vec::new();
    (&mut file).take(HEAD as u64).read_to_end(&mut head)?;
    let mut tail=Vec::new();
    if size>HEAD as u64 {
        let start=size.saturating_sub(TAIL as u64).max(HEAD as u64);
        file.seek(SeekFrom::Start(start))?;
        (&mut file).take(TAIL as u64).read_to_end(&mut tail)?;
        if let Some(i)=tail.iter().position(|b|*b==b'\n') {tail.drain(..=i);} else {tail.clear();}
    }
    let (mut first,mut last,mut custom,mut ai,mut cwd)=(String::new(),String::new(),String::new(),String::new(),String::new());
    let mut created=None;
    for bytes in [&head,&tail] {
        for line in bytes.split(|b|*b==b'\n') {
            let Ok(v)=serde_json::from_slice::<Value>(line) else {continue};
            if !sidechain && v["isSidechain"]==true {continue;}
            if cwd.is_empty(){cwd=v["cwd"].as_str().unwrap_or("").to_owned();}
            if created.is_none() {
                created=v["timestamp"].as_str().and_then(|s|chrono::DateTime::parse_from_rfc3339(s).ok()).map(|t|t.timestamp_millis());
            }
            match v["type"].as_str() {
                Some("user") if v["isMeta"]!=true=>{
                    let p=prompt(&v);
                    if !p.is_empty(){if first.is_empty(){first=p.clone();}last=p;}
                }
                Some("last-prompt")=>{let p=clean(v["lastPrompt"].as_str().unwrap_or(""),120);if !p.is_empty(){last=p;}}
                Some("custom-title")=>custom=clean(v["customTitle"].as_str().unwrap_or(""),80),
                Some("ai-title")=>ai=clean(v["aiTitle"].as_str().unwrap_or(""),80),
                _=>{}
            }
        }
    }
    if !sidechain && first.is_empty()&&last.is_empty(){return Ok(None);}
    let title=[custom,ai,first,last.clone()].into_iter().find(|s|!s.is_empty()).unwrap_or_default();
    Ok(Some(json!({"id":id,"title":title.chars().take(80).collect::<String>(),"last_prompt":last,"cwd":cwd,
        "created_at":created.unwrap_or(modified as i64),"updated_at":modified,"size_bytes":size,
        "live":false,"busy":false,"archived":false,"subagent":sidechain})))
}
fn scan(root:&FsPath)->io::Result<(Vec<Value>,String)> {
    let (archive,revision)=archive_read(root)?;
    let projects=match child_dir(root,"projects") {
        Ok(p)=>p,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok((Vec::new(),revision)),Err(e)=>return Err(e)
    };
    let mut output=Vec::new();
    let mut visited=0usize;
    let mut identities=BTreeSet::new();
    for project in std::fs::read_dir(projects)? {
        let project=project?;
        visited+=1;if visited>MAX_ENTRIES {return Err(invalid("Claude history scan limit exceeded"));}
        if !project.file_type()?.is_dir(){continue;}
        let project_name=project.file_name().to_string_lossy().into_owned();
        for item in std::fs::read_dir(project.path())? {
            let item=item?;
            visited+=1;if visited>MAX_ENTRIES{return Err(invalid("Claude history scan limit exceeded"));}
            if !item.file_type()?.is_file(){continue;}
            let filename=item.file_name().to_string_lossy().into_owned();
            let Some(id)=filename.strip_suffix(".jsonl").filter(|s|valid_session(s)) else {continue};
            let Some(mut summary)=summarize(&item.path(),id,false)? else {continue};
            if !identities.insert(id.to_ascii_lowercase()) {return Err(invalid("Duplicate Claude session identity across projects"));}
            summary["project"]=json!(project_name);
            summary["archived"]=json!(archive["sessions"].get(id).is_some());
            output.push(summary);
            let session_dir=match child_dir(&project.path(),id) {
                Ok(p)=>p,Err(e) if e.kind()==io::ErrorKind::NotFound=>continue,Err(e)=>return Err(e)
            };
            let agents=match child_dir(&session_dir,"subagents") {
                Ok(p)=>p,Err(e) if e.kind()==io::ErrorKind::NotFound=>continue,Err(e)=>return Err(e)
            };
            for a in std::fs::read_dir(agents)? {
                let a=a?;
                visited+=1;if visited>MAX_ENTRIES{return Err(invalid("Claude history scan limit exceeded"));}
                if !a.file_type()?.is_file(){continue;}
                let filename=a.file_name().to_string_lossy().into_owned();
                let Some(agent)=filename.strip_suffix(".jsonl").filter(|s|agent_id(s)) else {continue};
                let Some(mut summary)=summarize(&a.path(),agent,true)? else {continue};
                let meta=match bounded(&a.path().with_extension("meta.json")) {
                    Ok(bytes)=>serde_json::from_slice::<Value>(&bytes)?,
                    Err(e) if e.kind()==io::ErrorKind::NotFound=>json!({}),
                    Err(e)=>return Err(e),
                };
                let parent=meta["parentAgentId"].as_str().filter(|v|agent_id(&format!("agent-{v}")))
                    .map(|v|format!("agent-{v}")).unwrap_or_else(||id.into());
                summary["parent_id"]=json!(parent);
                summary["root_session_id"]=json!(id);
                summary["project"]=json!(project_name);
                summary["agent_type"]=json!(meta["agentType"].as_str().unwrap_or(""));
                summary["finished"]=meta["finished"].clone();
                summary["live_known"]=json!(false);
                if let Some(d)=meta["description"].as_str(){let d=clean(d,80);if !d.is_empty(){summary["title"]=json!(d);}}
                output.push(summary);
            }
        }
    }
    output.sort_by(|a,b|b["updated_at"].as_u64().cmp(&a["updated_at"].as_u64()).then_with(||a["id"].as_str().cmp(&b["id"].as_str())));
    Ok((output,revision))
}
async fn list(State(host):State<Host>,Json(req):Json<Location>)->Response {
    let root=match config_dir(&req.config_dir){Ok(v)=>v,Err(_)=>return fail(StatusCode::CONFLICT,"Invalid Claude configuration mapping")};
    let work=root.clone();
    let (mut rows,revision)=match tokio::task::spawn_blocking(move||scan(&work)).await {
        Ok(Ok(v))=>v,_=>return fail(StatusCode::CONFLICT,"Claude history scan failed or exceeded limits")
    };
    let sessions=host.sessions.lock().await;
    for row in &mut rows {
        if row["subagent"]==true {continue;}
        if let (Some(id),Some(project))=(row["id"].as_str(),row["project"].as_str()) {
            if let Some(instance)=sessions.get(id).filter(|i|i.history.as_ref().is_some_and(|h|h.dir==root.join("projects").join(project))) {
                let s=instance.stream.lock().await;
                row["live"]=json!(s.live);
                row["busy"]=json!(s.pending_turns()>0);
            }
        }
    }
    response(StatusCode::OK,json!({"success":true,"sessions":rows,"archiveRevision":revision}))
}
fn history_path(req:&ReadHistory)->io::Result<PathBuf> {
    if !valid_session(&req.session){return Err(invalid("Invalid Claude session id"));}
    let project=child_dir(&child_dir(&config_dir(&req.config_dir)?,"projects")?,&req.project)?;
    if let Some(agent)=&req.agent {
        if !agent_id(agent){return Err(invalid("Invalid Claude subagent id"));}
        let agents=child_dir(&child_dir(&project,&req.session)?,"subagents")?;
        Ok(agents.join(format!("{agent}.jsonl")))
    } else {Ok(project.join(format!("{}.jsonl",req.session)))}
}
async fn read(State(_host):State<Host>,Json(req):Json<ReadHistory>)->Response {
    match tokio::task::spawn_blocking(move||{
        let path=history_path(&req)?;
        read_transcript(open_regular(&path)?,None,req.agent.is_some())
    }).await {
        Ok(Ok(entries))=>response(StatusCode::OK,json!({"success":true,"entries":entries,"full":true,"readOnly":true})),
        _=>fail(StatusCode::CONFLICT,"Claude offline history unavailable or exceeds limits")
    }
}
fn archive_write(req:Archive)->io::Result<Value> {
    let root=config_dir(&req.config_dir)?;
    let path=root.join("agy_archived.json");
    let _source=open_regular(&history_path(&ReadHistory{config_dir:root.clone(),project:req.project,session:req.session.clone(),agent:None})?)?;
    let (mut archive,revision)=archive_read(&root)?;
    if revision!=req.expected_revision{return Err(invalid("Claude archive revision changed"));}
    let sessions=archive["sessions"].as_object_mut().ok_or_else(||invalid("Invalid archive object"))?;
    if req.archived {sessions.entry(req.session).or_insert(json!(millis(SystemTime::now())));}
    else {sessions.remove(&req.session);}
    let mut bytes=serde_json::to_vec_pretty(&archive)?;
    bytes.push(b'\n');
    if bytes.len() as u64>MAX_META{return Err(invalid("Claude archive too large"));}
    let tmp=root.join(format!(".agclio-archive-{}.tmp",generation()));
    let mut f=std::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&tmp)?;
    let result=(||{
        f.write_all(&bytes)?;f.sync_all()?;drop(f);
        if archive_read(&root)?.1!=revision{return Err(invalid("Claude archive changed during save"));}
        std::fs::rename(&tmp,&path)?;
        std::fs::File::open(&root)?.sync_all()?;
        Ok(json!({"success":true,"archiveRevision":hex::encode(Sha256::digest(&bytes))}))
    })();
    if result.is_err(){let _=std::fs::remove_file(&tmp);}
    result
}
async fn archive(State(host):State<Host>,Json(req):Json<Archive>)->Response {
    if *host.shutdown.borrow(){return fail(StatusCode::CONFLICT,"Bridge stopping");}
    // Serialize against other Rust bind/archive operations. External ownership
    // must still be handed off before Android enables production mutations.
    let result=tokio::spawn(async move{
        let _guard=host.sessions.lock().await;
        tokio::task::spawn_blocking(move||archive_write(req)).await.map_err(|_|invalid("Archive write stopped"))?
    }).await;
    match result {
        Ok(Ok(v))=>response(StatusCode::OK,v),_=>fail(StatusCode::CONFLICT,"Claude archive update failed or revision changed")
    }
}

pub(super) fn validate_resume(plan:&Launch,id:&str)->io::Result<()> {
    let dir=plan.transcript_dir.as_deref().ok_or_else(||invalid("Claude fork/checkpoint requires native transcript mapping"))?;
    let source=plan.fork_from.as_deref().unwrap_or(id);
    let h=Transcript::bind(dir,source,true)?;
    if let Some(at)=plan.resume_session_at.as_deref() {
        // Only accept a message in the current main conversation chain.
        let entries=h.read(Some(h.offset))?;
        if !entries.iter().any(|v|v["uuid"]==at) {return Err(invalid("Claude checkpoint is not on the current conversation chain"));}
    }
    Ok(())
}
pub(super) fn routes()->Router<Host> {
    Router::new()
        .route("/api/local/claude/history/list",post(list))
        .route("/api/local/claude/history/read",post(read))
        .route("/api/local/claude/history/archive",post(archive))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn sidebar_hides_app_context() {
        assert_eq!(clean("hello <attached-files>secret</attached-files> world",80),"hello world");
        assert_eq!(clean("hello <antigem-expansion command=\"x\">private",80),"hello");
    }
    #[test]
    fn child_identity_is_read_only_and_path_safe() {
        assert!(agent_id("agent-ab12"));
        assert!(!agent_id("agent-../x"));
    }
}
