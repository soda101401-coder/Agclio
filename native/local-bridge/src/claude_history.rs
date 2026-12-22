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
    let mut words=s.split_whitespace();
    let Some(first)=words.next() else {return String::new()};
    first.chars().chain(words.flat_map(|word|std::iter::once(' ').chain(word.chars()))).take(limit).collect()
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
        let root=config_dir(&req.config_dir)?;
        let cut=if req.agent.is_none(){pending_point(&root,&req.session)?.map(|(_,at)|at)}else{None};
        let entries=read_transcript_cut(open_regular(&path)?,None,req.agent.is_some(),cut.as_deref())?;
        let model_ref=if req.agent.is_none(){native_storage::session_model(&root,&req.session)?}else{String::new()};
        Ok::<_,io::Error>((entries,model_ref))
    }).await {
        Ok(Ok((entries,model_ref)))=>response(StatusCode::OK,json!({"success":true,"entries":entries,"full":true,"readOnly":true,"model_ref":model_ref})),
        _=>fail(StatusCode::CONFLICT,"Claude offline history unavailable or exceeds limits")
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SessionHistory {config_dir:PathBuf,session:String}

async fn read_session(State(_host):State<Host>,Json(req):Json<SessionHistory>)->Response{
    match tokio::task::spawn_blocking(move||{
        let root=config_dir(&req.config_dir)?;
        if !valid_session(&req.session){return Err(invalid("Invalid Claude session id"));}
        // An allocated but unsent conversation legitimately has no JSONL.
        // Locate by UUID rather than the sidebar's filtered summary.
        let entries=if let Some(path)=locate(&root,&req.session)?{
            let cut=pending_point(&root,&req.session)?.map(|(_,at)|at);
            read_transcript_cut(open_regular(&path)?,None,false,cut.as_deref())?
        }else{Vec::new()};
        let model_ref=native_storage::session_model(&root,&req.session)?;
        Ok::<_,io::Error>(json!({"success":true,"entries":entries,"model_ref":model_ref}))
    }).await{
        Ok(Ok(v))=>response(StatusCode::OK,v),
        _=>fail(StatusCode::CONFLICT,"Claude native history unavailable")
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
        read_transcript_cut(h.open()?,Some(h.offset),false,Some(at))?;
    }
    Ok(())
}
fn rewind_path(root:&FsPath,id:&str)->io::Result<PathBuf>{
    if !valid_session(id){return Err(invalid("Invalid Claude rewind session"));}
    let home=root.parent().ok_or_else(||invalid("Claude home missing"))?;
    Ok(home.join(".antigem/claude-rewinds").join(format!("{id}.json")))
}
fn pending_point(root:&FsPath,id:&str)->io::Result<Option<(PathBuf,String)>>{
    let path=rewind_path(root,id)?;
    let Some(bytes)=native_storage::file_bytes(&path)? else{return Ok(None)};
    let v:Value=serde_json::from_slice(&bytes)?;
    let at=v["at"].as_str().filter(|s|s.is_empty()||valid_session(s)).ok_or_else(||invalid("Invalid pending rewind"))?;
    Ok(Some((path,at.to_owned())))
}
fn write_pending(root:&FsPath,id:&str,at:&str)->io::Result<()>{
    let path=rewind_path(root,id)?;
    let dir=path.parent().ok_or_else(||invalid("Missing rewind directory"))?;
    std::fs::create_dir_all(dir)?;
    if std::fs::canonicalize(dir)?!=dir{return Err(invalid("Invalid rewind directory mapping"));}
    let expected=native_storage::revision(native_storage::file_bytes(&path)?.as_deref());
    native_storage::write_revision(&path,&expected,&serde_json::to_vec(&json!({"at":at}))?)?;
    Ok(())
}
pub(super) fn pending_launch(plan:&mut Launch,id:&str)->io::Result<Option<(PathBuf,String)>>{
    let Some(dir)=plan.transcript_dir.as_deref() else{return Ok(None)};
    let root=dir.parent().and_then(FsPath::parent).ok_or_else(||invalid("Missing Claude config mapping"))?;
    let pending=pending_point(root,id)?;
    if let Some((_,at))=&pending {
        if plan.fork_from.is_some()||plan.resume_session_at.is_some(){return Err(invalid("Conflicting pending Claude rewind"));}
        if at.is_empty(){plan.resume=false;}
        else{plan.resume=true;plan.resume_session_at=Some(at.clone());}
    }
    Ok(pending)
}
pub(super) fn backup_first_prompt(plan:&Launch,id:&str,marker:&FsPath)->io::Result<()>{
    let dir=plan.transcript_dir.as_deref().ok_or_else(||invalid("Missing Claude transcript mapping"))?;
    let source=dir.join(format!("{id}.jsonl"));
    let file=match open_regular(&source){Ok(f)=>f,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(()),Err(e)=>return Err(e)};
    drop(file);
    let parent=marker.parent().and_then(FsPath::parent).ok_or_else(||invalid("Missing backup parent"))?;
    let backups=parent.join("claude-rewind-backups");
    std::fs::create_dir_all(&backups)?;
    if std::fs::canonicalize(&backups)?!=backups{return Err(invalid("Invalid rewind backup mapping"));}
    let backup=backups.join(format!("{id}-{}",generation()));
    use std::os::unix::fs::DirBuilderExt;
    std::fs::DirBuilder::new().mode(0o700).create(&backup)?;
    let side=dir.join(id);
    match std::fs::symlink_metadata(&side){
        Ok(meta) if meta.is_dir()=>std::fs::rename(&side,backup.join(id))?,
        Ok(_)=>return Err(invalid("Invalid Claude side directory")),
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
        Err(e)=>return Err(e),
    }
    if let Err(e)=std::fs::rename(&source,backup.join(format!("{id}.jsonl"))){
        if backup.join(id).exists(){let _=std::fs::rename(backup.join(id),&side);}
        return Err(e);
    }
    std::fs::File::open(&backup)?.sync_all()?;
    std::fs::File::open(dir)?.sync_all()?;
    Ok(())
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Mutation{config_dir:PathBuf,session:String,title:Option<String>,before:Option<String>,new_id:Option<String>}
fn owned(root:&FsPath,id:&str)->io::Result<()>{
    if !valid_session(id)||id!=id.to_ascii_lowercase(){return Err(invalid("Invalid Claude session identity"));}
    let marker=root.join("agclio-rust-owned-v1").join(id);
    if !std::fs::symlink_metadata(marker)?.is_dir(){return Err(invalid("Claude session not handed off"));}
    Ok(())
}
pub(super) fn locate(root:&FsPath,id:&str)->io::Result<Option<PathBuf>>{
    let projects=match child_dir(root,"projects"){Ok(p)=>p,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(None),Err(e)=>return Err(e)};
    let mut found=None;
    for (index,entry) in std::fs::read_dir(projects)?.enumerate(){
        if index>=MAX_ENTRIES{return Err(invalid("Claude project scan exceeds limit"));}
        let entry=entry?;
        if !entry.file_type()?.is_dir(){continue;}
        let path=entry.path().join(format!("{id}.jsonl"));
        match open_regular(&path){
            Ok(_)=>{if found.is_some(){return Err(invalid("Duplicate Claude transcript"));}found=Some(path);},
            Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
            Err(e)=>return Err(e),
        }
    }
    Ok(found)
}
fn title_line(id:&str,title:&str)->io::Result<Vec<u8>>{
    let title=title.trim();
    if title.is_empty()||title.len()>4096{return Err(invalid("Invalid Claude title"));}
    let mut bytes=serde_json::to_vec(&json!({"type":"custom-title","customTitle":title,"sessionId":id}))?;
    bytes.push(b'\n');Ok(bytes)
}
fn remove_file(path:&FsPath)->io::Result<()>{
    match std::fs::remove_file(path){Ok(())=>Ok(()),Err(e) if e.kind()==io::ErrorKind::NotFound=>Ok(()),Err(e)=>Err(e)}
}
fn remove_dir(path:&FsPath)->io::Result<()>{
    match std::fs::symlink_metadata(path){
        Ok(meta) if meta.is_dir()=>std::fs::remove_dir_all(path),
        Ok(_)=>Err(invalid("Invalid Claude side directory")),
        Err(e) if e.kind()==io::ErrorKind::NotFound=>Ok(()),
        Err(e)=>Err(e),
    }
}
fn mutate(root:&FsPath,action:&str,req:Mutation,remote:bool)->io::Result<Value>{
    let id=&req.session;
    let source=locate(root,id)?;
    match action{
        "rename"=>{
            let source=source.ok_or_else(||invalid("Claude transcript missing"))?;
            let bytes=title_line(id,req.title.as_deref().unwrap_or(""))?;
            let mut f=std::fs::OpenOptions::new().append(true).custom_flags(libc::O_NOFOLLOW|libc::O_NONBLOCK).open(source)?;
            if !f.metadata()?.is_file(){return Err(invalid("Invalid Claude transcript"));}
            f.write_all(&bytes)?;f.sync_all()?;
        },
        "rewind"=>{
            let source=source.ok_or_else(||invalid("Claude transcript missing"))?;
            let before=req.before.as_deref().filter(|s|valid_session(s)).ok_or_else(||invalid("Invalid rewind prompt"))?;
            let cut=pending_point(root,id)?.map(|(_,at)|at);
            let entries=read_transcript_cut(open_regular(&source)?,None,false,cut.as_deref())?;
            let entry=entries.iter().find(|v|v["uuid"]==before&&v["type"]=="user").ok_or_else(||invalid("Claude prompt not on current history"))?;
            let at=entry["parentUuid"].as_str().or_else(||entry["logicalParentUuid"].as_str()).unwrap_or("");
            if !at.is_empty()&&!valid_session(at){return Err(invalid("Invalid Claude rewind parent"));}
            write_pending(root,id,at)?;
        },
        "fork"=>{
            let source=source.ok_or_else(||invalid("Claude transcript missing"))?;
            let new_id=req.new_id.as_deref().ok_or_else(||invalid("Claude fork identity required"))?;
            if remote { remote_identity(new_id)?; } else { owned(root,new_id)?; }
            if new_id==id||locate(root,new_id)?.is_some(){return Err(invalid("Claude fork destination exists"));}
            let f=open_regular(&source)?;
            let len=f.metadata()?.len();
            if len>MAX_HISTORY{return Err(invalid("Claude fork exceeds history limit"));}
            let mut data=Vec::new();f.take(len).read_to_end(&mut data)?;
            if data.len() as u64!=len{return Err(invalid("Claude transcript changed during fork"));}
            if data.last()!=Some(&b'\n'){data.truncate(data.iter().rposition(|b|*b==b'\n').map_or(0,|i|i+1));}
            let dir=source.parent().ok_or_else(||invalid("Missing Claude project"))?;
            let dst=dir.join(format!("{new_id}.jsonl"));
            let tmp=dir.join(format!(".agclio-fork-{}.tmp",generation()));
            let mut file=std::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&tmp)?;
            let result=(||{
                for line in data.split(|b|*b==b'\n').filter(|l|!l.is_empty()){
                    if line.len()>MAX_FRAME{return Err(invalid("Claude fork record too large"));}
                    let mut v:Value=serde_json::from_slice(line)?;
                    if v.get("sessionId").is_some(){v["sessionId"]=json!(new_id);}
                    serde_json::to_writer(&mut file,&v)?;file.write_all(b"\n")?;
                }
                if let Some(title)=req.title.as_deref().filter(|s|!s.trim().is_empty()){file.write_all(&title_line(new_id,title)?)?;}
                file.sync_all()?;drop(file);
                if let Some((_,at))=pending_point(root,id)?{write_pending(root,new_id,&at)?;}
                native_storage::set_session_model(root,new_id,&native_storage::session_model(root,id)?)?;
                let parent = std::fs::File::open(dir)?;
                let src_name = std::ffi::CString::new(tmp.file_name().unwrap().as_encoded_bytes())?;
                let dst_name = std::ffi::CString::new(dst.file_name().unwrap().as_encoded_bytes())?;
                crate::services::rename_entry(&parent, &src_name, &parent, &dst_name, false)?;
                parent.sync_all()?;
                Ok::<_,io::Error>(())
            })();
            let _=remove_file(&tmp);
            result?;
        },
        "delete"=>{
            if let Some(source)=source{
                remove_dir(&source.with_extension(""))?;
                remove_file(&source)?;
                if let Some(dir)=source.parent(){std::fs::File::open(dir)?.sync_all()?;}
            }
            let home=root.parent().ok_or_else(||invalid("Missing Claude home"))?;
            remove_dir(&home.join(".antigem/claude-attachments").join(id))?;
            remove_file(&rewind_path(root,id)?)?;
            let backups=home.join(".antigem/claude-rewind-backups");
            if backups.exists(){
                if std::fs::canonicalize(&backups)?!=backups{return Err(invalid("Invalid rewind backup mapping"));}
                for item in std::fs::read_dir(&backups)?{
                    let item=item?;
                    if item.file_name().to_string_lossy().starts_with(&format!("{id}-")){remove_dir(&item.path())?;}
                }
            }
            native_storage::set_session_model(root,id,"")?;
            let (mut archive,rev)=archive_read(root)?;
            if archive["sessions"].as_object_mut().ok_or_else(||invalid("Invalid Claude archive"))?.remove(id).is_some(){
                native_storage::write_revision(&root.join("agy_archived.json"),&rev,&serde_json::to_vec_pretty(&archive)?)?;
            }
        },
        _=>return Err(invalid("Unknown Claude history mutation")),
    }
    Ok(json!({"success":true}))
}
fn remote_identity(id:&str)->io::Result<()>{
    if !valid_session(id)||id!=id.to_ascii_lowercase(){return Err(invalid("Invalid Claude session identity"));}
    Ok(())
}
async fn mutation(State(host):State<Host>,Path(action):Path<String>,Json(req):Json<Mutation>)->Response{
    mutation_impl(host,action,req,false).await
}
async fn mutation_impl(host:Host,action:String,req:Mutation,remote:bool)->Response{
    let result=tokio::spawn(async move{
        let root=config_dir(&req.config_dir)?;
        if remote {remote_identity(&req.session)?;} else {owned(&root,&req.session)?;}
        let mut sessions=host.sessions.lock().await;
        if *host.shutdown.borrow() || host.sealed.load(Ordering::Acquire) || host.cleanup_unknown.load(Ordering::Acquire){return Err(invalid("Claude owner unavailable or cleanup unconfirmed"));}
        if remote && action=="fork" && sessions.get(&req.session).is_some_and(|i| !*i.reaped.borrow()) {return Err(invalid("Stop source Claude before forking"));}
        if matches!(action.as_str(),"rewind"|"delete"){
            if let Some(instance)=sessions.get(&req.session){instance.stop().await?;}
        }
        if action=="fork"&&req.new_id.as_ref().is_some_and(|id|sessions.contains_key(id)){return Err(invalid("Claude fork destination already bound"));}
        let id=req.session.clone();
        let forget=matches!(action.as_str(),"rewind"|"delete");
        let out=tokio::task::spawn_blocking(move||mutate(&root,&action,req,remote)).await.map_err(|_|invalid("Claude history mutation stopped"))??;
        if forget{sessions.remove(&id);}
        Ok::<_,io::Error>(out)
    }).await;
    match result{
        Ok(Ok(v))=>response(StatusCode::OK,v),
        Ok(Err(e))=>fail(StatusCode::CONFLICT,&e.to_string()),
        _=>fail(StatusCode::CONFLICT,"Claude history mutation stopped"),
    }
}
async fn remote_list(State(host):State<Host>, axum::Extension(config):axum::Extension<super::remote::Config>) -> Response {
    list(State(host), Json(Location { config_dir: config.config_dir })).await
}

#[derive(Deserialize)]
struct RemoteHistoryQuery { #[serde(default)] full: Option<u8> }
async fn remote_history(State(host):State<Host>, axum::Extension(config):axum::Extension<super::remote::Config>,
    Path(id):Path<String>, Query(query):Query<RemoteHistoryQuery>) -> Response {
    if !valid_session(&id) { return fail(StatusCode::BAD_REQUEST,"Invalid Claude session id"); }
    let instance = host.sessions.lock().await.get(&id).cloned();
    if let Some(instance) = instance {
        return super::history(State(host), Path(id), Query(HistoryQuery {
            generation: instance.generation, full: query.full == Some(1),
        })).await;
    }
    read_session(State(host), Json(SessionHistory { config_dir: config.config_dir, session: id })).await
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RemoteMutation {title:Option<String>,before:Option<String>,new_id:Option<String>,archived:Option<bool>}

async fn remote_mutation(State(host):State<Host>,axum::Extension(config):axum::Extension<super::remote::Config>,
    Path((id,action)):Path<(String,String)>,Json(req):Json<RemoteMutation>)->Response{
    if remote_identity(&id).is_err(){return fail(StatusCode::BAD_REQUEST,"Invalid Claude session identity");}
    if action=="archive" {
        let Some(archived)=req.archived else{return fail(StatusCode::BAD_REQUEST,"Missing archive state");};
        let result=tokio::spawn(async move{
            let _guard=host.sessions.lock().await;
            if *host.shutdown.borrow() || host.sealed.load(Ordering::Acquire) || host.cleanup_unknown.load(Ordering::Acquire){
                return Err(invalid("Claude owner unavailable"));
            }
            tokio::task::spawn_blocking(move||{
                let root=config_dir(&config.config_dir)?;
                let source=locate(&root,&id)?.ok_or_else(||invalid("Claude transcript missing"))?;
                let project=source.parent().and_then(FsPath::file_name).and_then(|v|v.to_str())
                    .ok_or_else(||invalid("Invalid Claude project"))?.to_owned();
                let (_,expected_revision)=archive_read(&root)?;
                archive_write(Archive{config_dir:root,project,session:id,archived,expected_revision})
            }).await.map_err(|_|invalid("Archive update interrupted"))?
        }).await;
        return match result{Ok(Ok(v))=>response(StatusCode::OK,v),_=>fail(StatusCode::CONFLICT,"Claude archive update not confirmed")};
    }
    if !matches!(action.as_str(),"rename"|"rewind"|"fork"|"delete"){
        return fail(StatusCode::NOT_FOUND,"Unsupported Claude history mutation");
    }
    mutation_impl(host,action,Mutation{config_dir:config.config_dir,session:id,
        title:req.title,before:req.before,new_id:req.new_id},true).await
}

pub(crate) async fn list_sessions(host:&Host,dir:PathBuf)->io::Result<(Vec<Value>,String)> {
    let root=config_dir(&dir)?;
    let work=root.clone();
    let (mut rows,revision)=tokio::task::spawn_blocking(move||scan(&work)).await
        .map_err(|_|invalid("Claude history scan stopped"))??;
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
    Ok((rows,revision))
}

pub(crate) async fn read_session_entries(host:&Host,dir:PathBuf,session:String,full:bool)->io::Result<(Vec<Value>,String)> {
    if !valid_session(&session) { return Err(invalid("Invalid Claude session id")); }
    let instance = host.sessions.lock().await.get(&session).cloned();
    if let Some(instance) = instance {
        if let Some(history) = instance.history.clone() {
            let limit = {
                let s = instance.stream.lock().await;
                let live = s.live || !*instance.reaped.borrow();
                if live && !full { Some(history.offset) } else { None }
            };
            let id = session.clone();
            let model_ref = history.dir.parent().and_then(FsPath::parent)
                .and_then(|root| native_storage::session_model(root, &id).ok())
                .unwrap_or_default();
            let entries = tokio::task::spawn_blocking(move || history.read(limit)).await
                .map_err(|_| invalid("Claude transcript read stopped"))??;
            return Ok((entries, model_ref));
        }
    }
    tokio::task::spawn_blocking(move || {
        let root = config_dir(&dir)?;
        let entries = if let Some(path) = locate(&root, &session)? {
            let cut = pending_point(&root, &session)?.map(|(_, at)| at);
            read_transcript_cut(open_regular(&path)?, None, false, cut.as_deref())?
        } else {
            Vec::new()
        };
        let model_ref = native_storage::session_model(&root, &session)?;
        Ok::<_, io::Error>((entries, model_ref))
    }).await.map_err(|_| invalid("Claude history read stopped"))?
}

pub(crate) async fn archive_session(host:&Host,dir:PathBuf,session:String,archived:bool)->io::Result<Value> {
    remote_identity(&session)?;
    let _guard = host.sessions.lock().await;
    if *host.shutdown.borrow() || host.sealed.load(Ordering::Acquire) || host.cleanup_unknown.load(Ordering::Acquire) {
        return Err(invalid("Claude owner unavailable"));
    }
    tokio::task::spawn_blocking(move || {
        let root = config_dir(&dir)?;
        let source = locate(&root, &session)?.ok_or_else(|| invalid("Claude transcript missing"))?;
        let project = source.parent().and_then(FsPath::file_name).and_then(|v| v.to_str())
            .ok_or_else(|| invalid("Invalid Claude project"))?.to_owned();
        let (_, expected_revision) = archive_read(&root)?;
        archive_write(Archive { config_dir: root, project, session, archived, expected_revision })
    }).await.map_err(|_| invalid("Archive update interrupted"))?
}

pub(crate) async fn mutate_session(
    host:&Host,
    dir:PathBuf,
    action:&str,
    session:String,
    title:Option<String>,
    before:Option<String>,
    new_id:Option<String>,
)->io::Result<Value> {
    let root = config_dir(&dir)?;
    remote_identity(&session)?;
    let mut sessions = host.sessions.lock().await;
    if *host.shutdown.borrow() || host.sealed.load(Ordering::Acquire) || host.cleanup_unknown.load(Ordering::Acquire) {
        return Err(invalid("Claude owner unavailable or cleanup unconfirmed"));
    }
    if action == "fork" && sessions.get(&session).is_some_and(|i| !*i.reaped.borrow()) {
        return Err(invalid("Stop source Claude before forking"));
    }
    if matches!(action, "rewind" | "delete") {
        if let Some(instance) = sessions.get(&session) {
            instance.stop().await?;
        }
    }
    if action == "fork" && new_id.as_ref().is_some_and(|id| sessions.contains_key(id)) {
        return Err(invalid("Claude fork destination already bound"));
    }
    let id = session.clone();
    let forget = matches!(action, "rewind" | "delete");
    let action_owned = action.to_owned();
    let req = Mutation { config_dir: root.clone(), session, title, before, new_id };
    let out = tokio::task::spawn_blocking(move || mutate(&root, &action_owned, req, true)).await
        .map_err(|_| invalid("Claude history mutation stopped"))??;
    if forget { sessions.remove(&id); }
    Ok(out)
}

pub(super) fn remote_routes(config:super::remote::Config)->Router<Host> {
    Router::new()
        .route("/api/claude/sessions",get(remote_list))
        .route("/api/claude/sessions/{id}/history",get(remote_history))
        .route("/api/claude/sessions/{id}/mutate/{action}",post(remote_mutation))
        .layer(axum::Extension(config))
}

pub(super) fn routes()->Router<Host> {
    Router::new()
        .route("/api/local/claude/history/list",post(list))
        .route("/api/local/claude/history/read",post(read))
        .route("/api/local/claude/history/session",post(read_session))
        .route("/api/local/claude/history/archive",post(archive))
        .route("/api/local/claude/history/mutate/{action}",post(mutation))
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
