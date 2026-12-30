//! Go-compatible shadow Git checkpoints. Android host execution uses an
//! explicitly bound runtime Git, HOME and shared project tree.
use super::*;
use std::{io::Read, process::{Command, Stdio}, os::unix::process::CommandExt, time::{Duration,Instant}};


// The HTTP handler captures the immutable binding before spawn_blocking.
// Never consult a mutable global Git plan or the Android host PATH here.
use crate::services::git_runtime::Binding;
use std::{cell::RefCell,sync::Arc};
struct HostCheckpoint{binding:Arc<Binding>,home:PathBuf,shared:PathBuf,termux:bool,handle:tokio::runtime::Handle}
thread_local!{static HOST:RefCell<Option<HostCheckpoint>>=const{RefCell::new(None)};}
pub(in crate::services::mcp_memory) fn checkpoint_scope<T>(
    state:&SharedStoreState,binding:Option<Arc<Binding>>,environment:Option<&str>,identity:Option<&str>,
    action:impl FnOnce()->Result<T>)->Result<T>{
    if crate::bootstrap::runtime_core().is_none(){return action();}
    let Some(binding)=binding else{return action();};
    if !binding.persistence_matches(environment.unwrap_or(""),identity.unwrap_or("")){
        return Err(io::Error::new(io::ErrorKind::WouldBlock,"checkpoint Git binding does not match selected HOME"));
    }
    let shared=binding.shared_root().canonicalize()?;
    let home=state.home_dir.canonicalize()?;
    HOST.with(|slot|{
        if slot.borrow().is_some(){return Err(invalid("nested checkpoint binding"));}
        struct Clear<'a>(&'a RefCell<Option<HostCheckpoint>>);
        impl Drop for Clear<'_>{fn drop(&mut self){self.0.replace(None);}}
        slot.replace(Some(HostCheckpoint{binding,home,shared,termux:environment==Some("termux"),handle:tokio::runtime::Handle::current()}));
        let _clear=Clear(slot);
        action()
    })
}
fn direct_path(root:&Path,relative:&Path)->Result<PathBuf>{
    let mut path=root.to_path_buf();
    for component in relative.components(){
        let Component::Normal(part)=component else{return Err(input("invalid checkpoint mapping"));};
        path.push(part);
        match fs::symlink_metadata(&path){
            Ok(m) if m.is_symlink()=>return Err(input("redirected checkpoint path")),
            Ok(_)=>{},
            Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
            Err(e)=>return Err(e)
        }
    }
    Ok(path)
}
pub(super) fn project_disk(project:&str)->Result<PathBuf>{
    if crate::bootstrap::runtime_core().is_none(){return Ok(PathBuf::from(project));}
    HOST.with(|slot|{
        let h=slot.borrow();let h=h.as_ref().ok_or_else(||input("checkpoint Git binding required"))?;
        let prefix=if h.termux{h.shared.as_path()}else{Path::new("/opt/agclio/projects")};
        let relative=Path::new(project).strip_prefix(prefix)
            .map_err(|_|io::Error::new(io::ErrorKind::Unsupported,"checkpoint project is outside the shared workspace"))?;
        if relative.as_os_str().is_empty(){return Err(input("select a project, not the shared workspace root"));}
        direct_path(&h.shared,relative)
    })
}
fn guest_path(h:&HostCheckpoint,path:&Path)->Result<String>{
    if h.termux{
        let root=if path.starts_with(&h.home){&h.home}else if path.starts_with(&h.shared){&h.shared}else{return Err(input("checkpoint path outside bound HOME/workspace"));};
        direct_path(root,path.strip_prefix(root).map_err(io::Error::other)?)?;
        return path.to_str().map(str::to_owned).ok_or_else(||input("invalid native Git path"));
    }
    let (root,guest)=if path.starts_with(&h.home){(&h.home,"/root")}
        else if path.starts_with(&h.shared){(&h.shared,"/opt/agclio/projects")}
        else{return Err(input("checkpoint path outside bound HOME/workspace"));};
    let relative=path.strip_prefix(root).map_err(io::Error::other)?;
    direct_path(root,relative)?;
    Path::new(guest).join(relative).to_str().map(str::to_owned).ok_or_else(||input("invalid guest path"))
}
fn git_flags()->Vec<&'static str>{
    vec!["--literal-pathspecs","-c","core.autocrlf=false","-c","core.safecrlf=false",
        "-c","core.fsmonitor=false","-c","core.untrackedCache=false","-c","core.hooksPath=/dev/null",
        "-c","core.attributesFile=/dev/null","-c","gc.auto=0","-c","maintenance.auto=false",
        "-c","core.quotePath=false","-c","core.filemode=true","-c","core.symlinks=true"]
}
fn git_env()->BTreeMap<String,String>{
    [("GIT_CONFIG_NOSYSTEM","1"),("GIT_CONFIG_GLOBAL","/dev/null"),("GIT_TERMINAL_PROMPT","0"),
        ("GIT_OPTIONAL_LOCKS","0"),("LC_ALL","C"),("GIT_ATTR_NOSYSTEM","1"),("GIT_NO_REPLACE_OBJECTS","1")]
        .into_iter().map(|(k,v)|(k.to_owned(),v.to_owned())).collect()
}
pub(super) fn host_is_git(project:&Path)->Result<bool>{
    HOST.with(|slot|{
        let h=slot.borrow();let h=h.as_ref().ok_or_else(||input("checkpoint Git binding required"))?;
        // No repository marker is a real negative. A failed command on a
        // repository is an error rather than a fabricated false state.
        let mut parent=Some(project);
        let mut marker=false;
        while let Some(p)=parent.filter(|p|p.starts_with(&h.shared)){
            if fs::symlink_metadata(p.join(".git")).is_ok(){marker=true;break;}
            parent=p.parent();
        }
        if !marker{return Ok(false);}
        let guest=guest_path(h,project)?;
        let data=h.handle.block_on(h.binding.checkpoint_raw(&guest,&["rev-parse","--is-inside-work-tree"],b"",&git_env()))?;
        Ok(data==b"true\n")
    })
}
fn host_git(g:&Git<'_>,args:&[&str],stdin:&[u8])->Result<Vec<u8>>{
    HOST.with(|slot|{
        let h=slot.borrow();let h=h.as_ref().ok_or_else(||input("checkpoint Git binding required"))?;
        // Enumeration deliberately stays on the original runtime: Git's
        // nested-repository detection resolves .git files whose absolute
        // paths can name the guest mount. Repository HEAD and discovery must
        // use that same owner. Keep gc with the full guest Git distribution
        // until the native package supplies Git's child-program invocation.
        // Other private shadow writes/queries use direct host paths.
        let native=h.binding.has_native_checkpoint() &&
            (g.shadow.is_some() && args.first()!=Some(&"ls-files") && !args.contains(&"gc") ||
                args.first()==Some(&"init"));
        let path=|p:&Path| -> Result<String> {
            // Reuse validation even when no translation is needed.
            let translated=guest_path(h,p)?;
            if native {p.to_str().map(str::to_owned).ok_or_else(||input("invalid native Git path"))}
            else {Ok(translated)}
        };
        let mut env=git_env();
        let mut flags=git_flags();
        if let Some(p)=&g.shadow{env.insert("GIT_DIR".into(),path(p)?);}
        if let Some(p)=&g.work{
            env.insert("GIT_WORK_TREE".into(),path(p)?);
            flags.extend(["-c","core.bare=false"]);
        }
        if let Some(p)=&g.index{env.insert("GIT_INDEX_FILE".into(),path(p)?);}
        let mut mapped=Vec::new();
        // Only this internal absolute argument needs translation. All file
        // pathspecs and tree/ref names are intentionally literal.
        for (i,arg) in args.iter().enumerate(){
            if i>0&&args[i-1]=="--exclude-from"{mapped.push(path(Path::new(arg))?);}
            else{mapped.push((*arg).to_owned());}
        }
        let mut argv:Vec<&str>=flags;
        argv.extend(mapped.iter().map(String::as_str));
        if native && args.first()==Some(&"init"){argv.push("--template=");}
        let dir=path(&g.dir)?;
        if native {h.handle.block_on(h.binding.checkpoint_native_raw(&dir,&argv,stdin,&env))}
        else {h.handle.block_on(h.binding.checkpoint_raw(&dir,&argv,stdin,&env))}
    })
}

const EXCLUDES:&str="node_modules/\n.gradle/\n.cxx/\n__pycache__/\n.venv/\nvenv/\n.next/\n.nuxt/\n.turbo/\n.DS_Store\n.idea/\n";
const OUTPUT_LIMIT:u64=32*1024*1024;
const ZERO:&str="0000000000000000000000000000000000000000";
fn oid(s:&str)->Result<&str>{
    if s.len()!=40 || !s.bytes().all(|b|b.is_ascii_hexdigit()){return Err(invalid("invalid checkpoint tree ID"));}
    Ok(s)
}
fn id()->Result<String>{
    let mut bytes=[0u8;16];
    fs::File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    Ok(format!("{:x}-{}",now(),hex::encode(bytes)))
}
fn safe_rel(s:&str)->Result<&Path>{
    if s.is_empty() || s.split('/').any(|p|p.is_empty()||p=="."||p==".."||p.eq_ignore_ascii_case(".git")) || s.contains('\\'){
        return Err(invalid("unsafe checkpoint file path"));
    }
    Ok(Path::new(s))
}
fn safe_file(root:&Path,rel:&str)->Result<PathBuf>{
    let relative=safe_rel(rel)?;
    let mut p=root.to_path_buf();
    let mut parts=relative.components().peekable();
    while let Some(c)=parts.next(){
        let Component::Normal(n)=c else{return Err(invalid("unsafe checkpoint path"));};
        p.push(n);
        if parts.peek().is_some(){
            match fs::symlink_metadata(&p){
                Ok(m) if m.is_dir()=>{},
                Ok(_)=>return Err(invalid("unsafe checkpoint parent directory")),
                Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
                Err(e)=>return Err(e),
            }
        }
    }
    Ok(p)
}
struct Scratch(PathBuf);
impl Scratch{
    fn new(parent:&Path)->Result<Self>{
        let p=parent.join(format!("rust-{}",id()?));
        fs::DirBuilder::new().mode(0o700).create(&p)?;
        Ok(Self(p))
    }
}
impl Drop for Scratch{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
struct Git<'a>{scratch:&'a Scratch,dir:PathBuf,shadow:Option<PathBuf>,work:Option<PathBuf>,index:Option<PathBuf>}
impl<'a> Git<'a>{
    fn run(&self,args:&[&str],stdin:&[u8])->Result<Vec<u8>>{
        if crate::bootstrap::runtime_core().is_some(){return host_git(self,args,stdin);}
        let work=&self.scratch.0;
        let input=work.join("stdin");
        let output=work.join("stdout");
        let errors=work.join("stderr");
        fs::write(&input,stdin)?;
        let mut cmd=Command::new("git");
        cmd.current_dir(&self.dir);
        for (key,_) in std::env::vars_os(){if key.to_string_lossy().starts_with("GIT_"){cmd.env_remove(key);}}
        cmd.env("GIT_CONFIG_NOSYSTEM","1").env("GIT_CONFIG_GLOBAL","/dev/null")
            .env("GIT_TERMINAL_PROMPT","0").env("GIT_OPTIONAL_LOCKS","0").env("LC_ALL","C")
            .env("GIT_ATTR_NOSYSTEM","1").env("GIT_NO_REPLACE_OBJECTS","1");
        cmd.args(["--literal-pathspecs","-c","core.autocrlf=false","-c","core.safecrlf=false",
            "-c","core.fsmonitor=false","-c","core.untrackedCache=false","-c","core.hooksPath=/dev/null",
            "-c","core.attributesFile=/dev/null","-c","gc.auto=0","-c","maintenance.auto=false",
            "-c","core.quotePath=false","-c","core.filemode=true","-c","core.symlinks=true"]);
        if let Some(p)=&self.shadow{cmd.env("GIT_DIR",p);}
        if let Some(p)=&self.work{cmd.env("GIT_WORK_TREE",p).args(["-c","core.bare=false"]);}
        if let Some(p)=&self.index{cmd.env("GIT_INDEX_FILE",p);}
        cmd.args(args).stdin(Stdio::from(fs::File::open(input)?))
            .stdout(Stdio::from(fs::File::create(&output)?)).stderr(Stdio::from(fs::File::create(&errors)?));
        cmd.process_group(0);
        let mut child=cmd.spawn()?;
        let started=Instant::now();
        let status=loop{
            match child.try_wait(){
                Ok(Some(s))=>break s,
                Ok(None)=>{},
                Err(e)=>{let _=child.kill();let _=child.wait();return Err(e);}
            }
            if started.elapsed()>Duration::from_secs(120) || fs::metadata(&output).map(|m|m.len()>OUTPUT_LIMIT).unwrap_or(true)
                || fs::metadata(&errors).map(|m|m.len()>OUTPUT_LIMIT).unwrap_or(true){
                unsafe{libc::kill(-(child.id() as i32),libc::SIGKILL);}
                let _=child.wait();
                return Err(io::Error::other("checkpoint Git command exceeded time or output limit"));
            }
            std::thread::sleep(Duration::from_millis(15));
        };
        if !status.success(){
            let mut bytes=Vec::new();
            fs::File::open(errors)?.take(600).read_to_end(&mut bytes)?;
            return Err(io::Error::other(format!("checkpoint Git failed: {}",String::from_utf8_lossy(&bytes))));
        }
        if fs::metadata(&output)?.len()>OUTPUT_LIMIT{return Err(invalid("checkpoint Git output too large"));}
        fs::read(output)
    }
    fn tree(&self,args:&[&str],stdin:&[u8])->Result<String>{
        let raw=self.run(args,stdin)?;
        let s=std::str::from_utf8(&raw).map_err(io::Error::other)?.trim();
        Ok(oid(s)?.to_owned())
    }
}
// Older Go records used rev-parse --abbrev-ref HEAD HEAD, which
// can return the branch twice. Preserve those records, but do not
// pretend their second field identifies a commit.
fn head_changed(before:&str,after:&str)->bool{
    if before.is_empty()||after.is_empty(){return false;}
    let (Some((old_branch,old_sha)),Some((new_branch,new_sha)))=(before.rsplit_once('@'),after.rsplit_once('@'))else{return before!=after;};
    if old_branch!=new_branch{return true;}
    if old_sha==old_branch.chars().take(10).collect::<String>(){return false;}
    old_sha!=new_sha
}
fn split_z(raw:&[u8])->Result<Vec<&str>>{
    raw.split(|b|*b==0).filter(|v|!v.is_empty()).map(|v|std::str::from_utf8(v).map_err(io::Error::other)).collect()
}
#[derive(Serialize,Deserialize,Clone)]
struct Unit{
    path:String,tree:String,
    #[serde(default)] head:String,
    #[serde(default,deserialize_with="null_default")] skipped:Vec<String>,
    // Go capped this list at 200. Missing means the historical list may
    // have been truncated; new Rust snapshots retain every skipped path.
    #[serde(default)] skipped_complete:bool,
}
struct Store<'a>{
    state:&'a SharedStoreState,project:String,disk:Option<PathBuf>,relative:String,dir:PathBuf,shadow:PathBuf,
    scratch:Scratch,settings:Value,records:Vec<Value>,
}
#[path = "checkpoint_store.rs"]
mod store;


struct Blob{mode:String,data:Vec<u8>}
struct RestoreFile{root:PathBuf,relative:String,shown:String,expected:Option<Blob>,desired:Option<Blob>}
fn matches_disk(path:&Path,wanted:Option<&Blob>)->Result<bool>{
    use std::os::unix::{ffi::OsStrExt,fs::PermissionsExt};
    let meta=match fs::symlink_metadata(path){
        Ok(m)=>m,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(wanted.is_none()),Err(e)=>return Err(e),
    };
    let Some(blob)=wanted else{return Ok(false);};
    if blob.mode=="120000"{
        return Ok(meta.file_type().is_symlink()&&fs::read_link(path)?.as_os_str().as_bytes()==blob.data.as_slice());
    }
    if !meta.is_file()||meta.len()!=blob.data.len() as u64{return Ok(false);}
    let exec=meta.permissions().mode()&0o100!=0;
    if exec!=(blob.mode=="100755"){return Ok(false);}
    let mut bytes=Vec::with_capacity(blob.data.len());
    fs::OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW).open(path)?
        .take(blob.data.len() as u64+1).read_to_end(&mut bytes)?;
    Ok(bytes==blob.data)
}
fn ensure_parents(root:&Path,relative:&str)->Result<()>{
    if !fs::symlink_metadata(root)?.is_dir(){return Err(invalid("restore root changed"));}
    let path=safe_rel(relative)?;
    let mut cur=root.to_path_buf();
    if let Some(parent)=path.parent(){
        for c in parent.components(){
            let Component::Normal(part)=c else{return Err(invalid("invalid restore parent"));};
            cur.push(part);
            match fs::symlink_metadata(&cur){
                Ok(m) if m.is_dir()=>{},
                Ok(_)=>return Err(invalid("restore parent is not a directory")),
                Err(e) if e.kind()==io::ErrorKind::NotFound=>{
                    fs::DirBuilder::new().mode(0o700).create(&cur)?;
                    fs::File::open(cur.parent().unwrap())?.sync_all()?;
                }
                Err(e)=>return Err(e),
            }
        }
    }
    Ok(())
}
fn apply_file(plan:&RestoreFile)->Result<()>{
    use std::os::unix::{ffi::OsStrExt,fs::PermissionsExt};
    if !fs::symlink_metadata(&plan.root)?.is_dir(){return Err(invalid("restore unit changed"));}
    let full=safe_file(&plan.root,&plan.relative)?;
    if !matches_disk(&full,plan.expected.as_ref())?{
        return Err(io::Error::new(io::ErrorKind::WouldBlock,"file changed after undo snapshot; left unchanged"));
    }
    let parent=full.parent().ok_or_else(||invalid("missing restore parent"))?;
    let Some(blob)=&plan.desired else{
        fs::remove_file(&full)?;
        fs::File::open(parent)?.sync_all()?;
        return Ok(());
    };
    ensure_parents(&plan.root,&plan.relative)?;
    let temp=parent.join(format!(".agclio-restore-{}",id()?));
    let result=(||{
        if blob.mode=="120000"{
            std::os::unix::fs::symlink(std::ffi::OsStr::from_bytes(&blob.data),&temp)?;
        }else{
            let permissions=if plan.expected.as_ref().is_some_and(|b|b.mode!="120000"){
                fs::symlink_metadata(&full)?.permissions().mode()&0o666
            }else{0o600};
            let mode=permissions|if blob.mode=="100755"{0o100}else{0};
            let mut f=fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&temp)?;
            f.write_all(&blob.data)?;
            f.set_permissions(fs::Permissions::from_mode(mode))?;
            f.sync_all()?;
        }
        // Recheck immediately before replacement. This does not replace
        // coordination with external tools that write the same worktree.
        if safe_file(&plan.root,&plan.relative)?!=full||!matches_disk(&full,plan.expected.as_ref())?{
            return Err(io::Error::new(io::ErrorKind::WouldBlock,"file changed before replacement; left unchanged"));
        }
        // Use the same descriptor-anchored, no-replace rename as the
        // public file manager. Android shared storage may reject hard links
        // even when an atomic rename is supported.
        let dir=crate::services::fs_actions::open_directory(&plan.root,parent)?;
        let src=std::ffi::CString::new(temp.file_name().unwrap().as_bytes()).map_err(io::Error::other)?;
        let dst=std::ffi::CString::new(full.file_name().unwrap().as_bytes()).map_err(io::Error::other)?;
        crate::services::fs_actions::rename_entry(&dir,&src,&dir,&dst,plan.expected.is_some())?;
        dir.sync_all()
    })();
    if result.is_err(){let _=fs::remove_file(&temp);}
    result
}

fn shown(unit:&str,file:&str)->String{if unit=="."{file.to_owned()}else{format!("{unit}/{file}")}}
const RETIRED_PREFIX:&str=".rust-deleted-";
fn valid_nonce(nonce:&str)->bool{
    let Some((time,random))=nonce.split_once('-')else{return false;};
    let hex=|s:&str|!s.is_empty()&&s.bytes().all(|b|b.is_ascii_hexdigit());
    time.len()<=16&&hex(time)&&random.len()==32&&hex(random)
}
fn valid_retired_name(name:&str)->bool{
    let Some(rest)=name.strip_prefix(RETIRED_PREFIX)else{return false;};
    let Some((key,nonce))=rest.split_once('-')else{return false;};
    key.len()==16&&key.bytes().all(|b|b.is_ascii_hexdigit())&&valid_nonce(nonce)
}
fn retire_store(root:&Path,dir:&Path)->Result<PathBuf>{
    let projects=root.join(CHECKPOINT_PROJECTS);
    let parent=projects.parent().unwrap();
    let key=dir.file_name().and_then(|s|s.to_str()).ok_or_else(||invalid("invalid checkpoint directory"))?;
    if dir.parent()!=Some(projects.as_path())||key.len()!=16||!key.bytes().all(|b|b.is_ascii_hexdigit()){
        return Err(invalid("invalid checkpoint directory"));
    }
    let retired=parent.join(format!("{RETIRED_PREFIX}{key}-{}",id()?));
    if fs::symlink_metadata(&retired).is_ok(){return Err(invalid("checkpoint retirement collision"));}
    fs::rename(dir,&retired)?;
    fs::File::open(&projects)?.sync_all()?;
    fs::File::open(parent)?.sync_all()?;
    Ok(retired)
}
fn cleanup_retired(root:&Path,errors:&mut Vec<Value>)->Result<()>{
    target(root,Path::new(".antigem_bridge/checkpoints/.sentinel"),false)?;
    let entries=match fs::read_dir(root.join(".antigem_bridge/checkpoints")){
        Ok(entries)=>entries,
        Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(()),
        Err(e)=>return Err(e),
    };
    for entry in entries{
        let entry=entry?;
        let name=entry.file_name().to_string_lossy().into_owned();
        if !valid_retired_name(&name){continue;}
        let result=if entry.file_type()?.is_dir(){fs::remove_dir_all(entry.path())}
            else{Err(invalid("invalid retired checkpoint directory"))};
        if let Err(e)=result{errors.push(json!({"retired":name,"error":e.to_string()}));}
    }
    Ok(())
}
/// Run retention for every existing shadow store in this HOME, under the
/// caller's existing persistence scope and transaction lock. Each project
/// reports its own failure so a damaged store cannot block other projects.
pub(super) fn cleanup_projects(state:&SharedStoreState,settings:&Value)->Result<Value>{
    let root=&state.home_dir;
    let mut errors=Vec::new();
    cleanup_retired(root,&mut errors)?;
    let relative=CHECKPOINT_PROJECTS;
    target(root,Path::new(&format!("{relative}/.sentinel")),false)?;
    let entries=match fs::read_dir(root.join(relative)){
        Ok(entries)=>entries,
        Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(json!({"pruned":0,"errors":errors})),
        Err(e)=>return Err(e),
    };
    let mut pruned=0usize;
    for entry in entries{
        let entry=entry?;
        let name=entry.file_name().to_string_lossy().into_owned();
        let result=(||->Result<usize>{
            if !entry.file_type()?.is_dir()||name.len()!=16||!name.bytes().all(|b|b.is_ascii_hexdigit()){
                return Err(invalid("invalid checkpoint project directory"));
            }
            let meta=read_json(root,&format!("{relative}/{name}/project.json"))?
                .ok_or_else(||invalid("checkpoint project metadata missing"))?;
            let project=need(&meta,"path")?.to_owned();
            if checkpoint_project_key(&project)!=name{return Err(invalid("checkpoint project identity mismatch"));}
            let mut store=Store::open_storage(state,project,settings.clone())?;
            // Even without size limits or expired records, previews and
            // interrupted snapshots leave unreachable objects behind.
            store.reclaim_caches()?;
            // No newly published turn needs protection in a periodic sweep.
            store.retain("").map(|(removed,_)|removed)
        })();
        match result{
            Ok(n)=>pruned=pruned.saturating_add(n),
            Err(e)=>errors.push(json!({"project_key":name,"error":e.to_string()})),
        }
    }
    Ok(json!({"pruned":pruned,"errors":errors}))
}
// A maintenance marker is advisory only: settings and records remain the
// source of truth. Write it after the sweep so an interruption is retryable.
// The caller already holds the selected HOME's persistence lock.
pub(super) fn cleanup_if_due(state:&SharedStoreState,settings:&Value)->Result<Option<Value>>{
    const MARKER:&str=".antigem_bridge/checkpoints/rust-cleanup.json";
    let policy=json!({
        "retention_days":settings["retention_days"],
        "max_per_chat":settings["max_per_chat"],
        "max_project_mb":settings["max_project_mb"]
    });
    let at=now();
    if let Some(previous)=read_json(&state.home_dir,MARKER)?{
        let failed=previous["result"]["errors"].as_array().is_none_or(|v|!v.is_empty());
        let interval=if failed{600_000}else{43_200_000};
        let elapsed=at.saturating_sub(previous["time"].as_i64().unwrap_or(0));
        if previous["policy"]==policy&&elapsed>=0&&elapsed<interval{
            return Ok(if failed{Some(previous["result"].clone())}else{None});
        }
    }
    let result=cleanup_projects(state,settings)?;
    write(&state.home_dir,MARKER,Some(&encode(&json!({"time":at,"policy":policy,"result":result}))?))?;
    Ok(Some(result))
}
pub(super) fn dispatch(state:&SharedStoreState,route:&str,body:&Value)->Result<Value>{
    let started=Instant::now();let time=now();
    let project=project_path(state,need(body,"project")?)?;
    let settings=settings(state)?;
    if route=="turn"{
        let status=project_status(&settings,&project)?;
        if status["tracked"].as_bool()!=Some(true){return Ok(json!({"success":true,"result":{"tracked":false,"reason":status["reason"]}}));}
        return Store::open(state,project,settings,true)?.turn(body,started,time);
    }
    if route=="delete"{
        // A project with no store can still have a saved tracking decision.
        let relative=format!("{}/project.json",checkpoint_relative(&project));
        if read_json(&state.home_dir,&relative)?.is_none(){
            let dir=state.home_dir.join(&relative).parent().unwrap().to_path_buf();
            if fs::symlink_metadata(dir).is_ok(){return Err(invalid("checkpoint project metadata missing"));}
            if body["forget"].as_bool()==Some(true){
                if body["all"].as_bool()!=Some(true){return Err(input("forget requires all checkpoints"));}
                let mut settings=settings;
                object_mut(&mut settings["projects"])?.remove(&project);
                commit(&state.home_dir,vec![change(&state.home_dir,SETTINGS.to_owned(),Some(encode(&settings)?))?])?;
            }
            return Ok(json!({"success":true,"result":{"deleted":0,"size_before":0,"size_after":0}}));
        }
        return Store::open_storage(state,project,settings)?.delete(body);
    }
    let mut store=Store::open(state,project,settings,false)?;
    let record=store.find(need(body,"id")?)?.clone();
    let current=store.snapshot()?;
    match route{
        "restore"=>store.restore(&record,&current),
        "preview"=>Ok(json!({"success":true,"preview":store.preview(&record,&current)?})),
        "diff"=>store.diff(&record,&current,need(body,"path")?),
        _=>Err(input("unsupported checkpoint operation")),
    }
}
#[cfg(test)]
#[path = "checkpoint_git_tests.rs"]
mod tests;
