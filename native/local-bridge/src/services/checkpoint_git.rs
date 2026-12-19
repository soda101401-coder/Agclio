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
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none(){return action();}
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
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none(){return Ok(PathBuf::from(project));}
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
        let mut env=git_env();
        let mut flags=git_flags();
        if let Some(p)=&g.shadow{env.insert("GIT_DIR".into(),guest_path(h,p)?);}
        if let Some(p)=&g.work{
            env.insert("GIT_WORK_TREE".into(),guest_path(h,p)?);
            flags.extend(["-c","core.bare=false"]);
        }
        if let Some(p)=&g.index{env.insert("GIT_INDEX_FILE".into(),guest_path(h,p)?);}
        let mut mapped=Vec::new();
        // Only this internal absolute argument needs translation. All file
        // pathspecs and tree/ref names are intentionally literal.
        for (i,arg) in args.iter().enumerate(){
            if i>0&&args[i-1]=="--exclude-from"{mapped.push(guest_path(h,Path::new(arg))?);}
            else{mapped.push((*arg).to_owned());}
        }
        let mut argv:Vec<&str>=flags;
        argv.extend(mapped.iter().map(String::as_str));
        let dir=guest_path(h,&g.dir)?;
        h.handle.block_on(h.binding.checkpoint_raw(&dir,&argv,stdin,&env))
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
        if std::env::var_os("AGCLIO_RUNTIME_CORE").is_some(){return host_git(self,args,stdin);}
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
impl<'a> Store<'a>{
    fn open(state:&'a SharedStoreState,project:String,settings:Value,create:bool)->Result<Self>{
        let disk=project_disk(&project)?;
        Self::open_inner(state,project,settings,create,Some(disk))
    }
    // Cleanup and deletion operate only on the selected HOME's shadow
    // repository. They must work even when the recorded project is gone.
    fn open_storage(state:&'a SharedStoreState,project:String,settings:Value)->Result<Self>{
        Self::open_inner(state,project,settings,false,None)
    }
    fn disk(&self)->Result<&Path>{
        self.disk.as_deref().ok_or_else(||input("checkpoint operation requires a bound worktree"))
    }
    fn open_inner(state:&'a SharedStoreState,project:String,settings:Value,create:bool,disk:Option<PathBuf>)->Result<Self>{
        let hash=hex::encode(Sha1::digest(project.as_bytes()));
        let relative=format!(".antigem_bridge/checkpoints/projects/{}",&hash[..16]);
        let dir=state.home_dir.join(&relative);
        // Never snapshot a directory containing its own checkpoint store.
        if disk.as_ref().is_some_and(|d|dir.starts_with(d)||d.starts_with(state.home_dir.join(".antigem_bridge"))){
            return Err(input("project overlaps checkpoint storage"));
        }
        let meta_rel=format!("{relative}/project.json");
        match read_json(&state.home_dir,&meta_rel)?{
            Some(meta) if field(&meta,"path")==project=>{},
            Some(_)=>return Err(invalid("checkpoint project identity mismatch")),
            None if create=>{
                if fs::symlink_metadata(&dir).is_ok(){return Err(invalid("checkpoint project metadata missing"));}
                write(&state.home_dir,&meta_rel,Some(&encode(&json!({"path":project,"created":now()}))?))?;
            }
            None=>return Err(missing("this project has no checkpoints")),
        }
        let records=read_json(&state.home_dir,&format!("{relative}/records.json"))?.unwrap_or_else(||json!([]));
        let records=if records.is_null(){Vec::new()}else{records.as_array().ok_or_else(||invalid("invalid checkpoint records"))?.clone()};
        for record in &records{let _:CheckpointRecord=serde_json::from_value(record.clone()).map_err(io::Error::other)?;}
        let index=target(&state.home_dir,Path::new(&format!("{relative}/index/.sentinel")),true)?;
        let scratch=Scratch::new(index.parent().unwrap())?;
        let shadow=dir.join("git");
        match fs::symlink_metadata(&shadow){
            Ok(m) if m.is_dir()=>{},
            Ok(_)=>return Err(invalid("invalid shadow Git directory")),
            Err(e) if e.kind()==io::ErrorKind::NotFound && !records.is_empty()=>{
                return Err(invalid("checkpoint shadow repository is missing; preserve recorded history"));
            }
            Err(e) if e.kind()==io::ErrorKind::NotFound && create=>{
                fs::DirBuilder::new().mode(0o700).create(&shadow)?;
                let g=Git{scratch:&scratch,dir:shadow.clone(),shadow:None,work:None,index:None};
                g.run(&["init","--bare","--object-format=sha1","-q"],b"")?;
            }
            Err(e)=>return Err(e),
        }
        // Validate known store directories before invoking Git. No external
        // object stores or redirected metadata are accepted.
        for item in ["HEAD","config","objects","refs"]{
            let p=shadow.join(item);let m=fs::symlink_metadata(&p)?;
            if (matches!(item,"objects"|"refs")&&!m.is_dir()) || (matches!(item,"HEAD"|"config")&&!m.is_file()){
                return Err(invalid("invalid shadow Git metadata"));
            }
        }
        for item in ["objects/info/alternates","objects/info/http-alternates"]{
            match fs::symlink_metadata(shadow.join(item)){
                Ok(_)=>return Err(invalid("external checkpoint object store")),
                Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
                Err(e)=>return Err(e),
            }
        }
        let _=tree_size(&shadow)?;
        let store=Self{state,project,disk,relative,dir,shadow,scratch,settings,records};
        if store.git(None,None).run(&["rev-parse","--show-object-format"],b"")? != b"sha1\n"{
            return Err(invalid("unsupported checkpoint object format"));
        }
        store.finish_delete()?;
        Ok(store)
    }
    fn git(&self,work:Option<PathBuf>,index:Option<PathBuf>)->Git<'_>{
        Git{scratch:&self.scratch,dir:work.clone().unwrap_or_else(||self.dir.clone()),
            shadow:Some(self.shadow.clone()),work,index}
    }
    fn snapshot(&self)->Result<Vec<Unit>>{
        let mut queue=std::collections::VecDeque::from([(".".to_owned(),self.disk()?.to_path_buf(),0usize)]);
        let mut units=Vec::new();
        let limit=self.settings["max_file_mb"].as_u64().unwrap_or(20).max(1).saturating_mul(1024*1024);
        while let Some((rel,abs,depth))=queue.pop_front(){
            if units.len()>=64 || depth>4{return Err(invalid("nested checkpoint repository limit exceeded"));}
            if !fs::symlink_metadata(&abs)?.is_dir(){return Err(invalid("checkpoint unit is not a directory"));}
            let index=self.scratch.0.join(format!("index-{}",units.len()));
            let g=self.git(Some(abs.clone()),Some(index));
            g.run(&["read-tree","--empty"],b"")?;
            let exclude=self.scratch.0.join("exclude");
            let mut exclusions=EXCLUDES.to_owned();
            let source=abs.join(".git/info/exclude");
            if fs::symlink_metadata(&source).is_ok_and(|m|m.is_file()){
                // User-owned exclude file is read, never modified.
                exclusions.push('\n');exclusions.push_str(&fs::read_to_string(source)?);
            }
            fs::write(&exclude,exclusions)?;
            let exclude=exclude.to_str().ok_or_else(||invalid("invalid index path"))?;
            let files=g.run(&["ls-files","-z","--others","--exclude-per-directory=.gitignore","--exclude-from",exclude],b"")?;
            let mut add=Vec::new();
            let mut skipped=Vec::new();
            let mut seen=BTreeSet::new();
            for raw in split_z(&files)?{
                if !seen.insert(raw){continue;}
                let name=raw.trim_end_matches('/');
                let full=safe_file(&abs,name)?;
                let meta=fs::symlink_metadata(&full)?;
                if meta.is_dir(){
                    let nested=full.join(".git");
                    if !fs::symlink_metadata(&nested).is_ok_and(|m|m.is_file()||m.is_dir()){
                        return Err(invalid("unexpected directory in checkpoint enumeration"));
                    }
                    let child=if rel=="."{name.to_owned()}else{format!("{rel}/{name}")};
                    queue.push_back((child,full,depth+1));
                    continue;
                }
                if meta.is_file(){
                    if meta.len()>limit || fs::File::open(&full).is_err(){skipped.push(name.to_owned());continue;}
                }else if !meta.file_type().is_symlink(){skipped.push(name.to_owned());continue;}
                add.extend_from_slice(name.as_bytes());add.push(0);
            }
            if !add.is_empty(){g.run(&["update-index","--add","--replace","-z","--stdin"],&add)?;}
            let tree=g.tree(&["write-tree"],b"")?;
            let native=Git{scratch:&self.scratch,dir:abs,shadow:None,work:None,index:None};
            let head=(||->Result<String>{
                let branch=native.run(&["rev-parse","--abbrev-ref","HEAD"],b"")?;
                let sha=native.run(&["rev-parse","--verify","HEAD"],b"")?;
                let branch=std::str::from_utf8(&branch).map_err(io::Error::other)?.trim();
                let sha=std::str::from_utf8(&sha).map_err(io::Error::other)?.trim();
                if branch.is_empty()||sha.len()<10||!sha.bytes().all(|b|b.is_ascii_hexdigit()){
                    return Err(invalid("invalid Git HEAD"));
                }
                Ok(format!("{branch}@{}",&sha[..10]))
            })().unwrap_or_default();
            skipped.sort();
            units.push(Unit{path:rel,tree,head,skipped,skipped_complete:true});
        }
        Ok(units)
    }
    fn find(&self,id:&str)->Result<&Value>{
        self.records.iter().find(|v|field(v,"id")==id).ok_or_else(||missing("checkpoint not found"))
    }
    fn record_units(&self,record:&Value)->Result<Vec<Unit>>{
        let units:Vec<Unit>=serde_json::from_value(record["units"].clone()).map_err(io::Error::other)?;
        let mut paths=BTreeSet::new();
        if units.is_empty(){return Err(invalid("checkpoint has no trees"));}
        for u in &units{
            if u.path!="."{safe_rel(&u.path)?;}
            if !paths.insert(&u.path){return Err(invalid("duplicate checkpoint unit"));}
            oid(&u.tree)?;
        }
        if !paths.iter().any(|p| p.as_str()=="."){return Err(invalid("checkpoint has no root tree"));}
        Ok(units)
    }
    fn summary(record:&Value)->Result<Value>{
        Ok(serde_json::from_value::<CheckpointRecord>(record.clone()).map_err(io::Error::other)?.summary())
    }
    fn append(&mut self,record:Value,units:&[Unit])->Result<()>{
        let id=need(&record,"id")?;
        let mut holder=Vec::new();
        for (i,u) in units.iter().enumerate(){holder.extend_from_slice(format!("040000 tree {}\tu{i:03}\0",oid(&u.tree)?).as_bytes());}
        let g=self.git(None,None);
        let tree=g.tree(&["mktree","-z"],&holder)?;
        let reference=format!("refs/antigem/cp/{id}");
        g.run(&["update-ref",&reference,&tree,ZERO],b"")?;
        // The reference is created before metadata publication. An interrupted
        // transaction may leave an orphan ref, but cannot publish missing trees.
        self.records.push(record);
        let relative=format!("{}/records.json",self.relative);
        commit(&self.state.home_dir,vec![change(&self.state.home_dir,relative,Some(encode(&json!(self.records))?))?])
    }


    /// Verify every surviving record's reachability before any pruning.
    /// The holder tree contains the root and all nested Git unit trees.
    fn validate_live_refs(&self)->Result<()>{
        let git=self.git(None,None);
        if self.records.is_empty(){return Ok(());}
        let mut seen=BTreeSet::new();
        let mut ids=Vec::with_capacity(self.records.len());
        let mut holders=Vec::new();
        for record in &self.records{
            let id=Self::valid_id(need(record,"id")?)?;
            if !seen.insert(id){return Err(invalid("duplicate checkpoint ID"));}
            ids.push(id);
            let units=self.record_units(record)?;
            for (i,u) in units.iter().enumerate(){
                holders.extend_from_slice(format!("040000 tree {}\tu{i:03}\0",oid(&u.tree)?).as_bytes());
            }
            holders.push(0);
        }
        // Git validates each tree's objects in one native process instead of
        // starting a supervised Git command for every historical checkpoint.
        let expected=git.run(&["mktree","-z","--batch"],&holders)?;
        let expected:Vec<_>=std::str::from_utf8(&expected).map_err(io::Error::other)?.lines().collect();
        if expected.len()!=ids.len(){return Err(invalid("invalid checkpoint tree batch"));}
        let refs=git.run(&["for-each-ref","--format=%(refname) %(objectname)","refs/antigem/cp/"],b"")?;
        let mut actual=BTreeMap::new();
        for line in std::str::from_utf8(&refs).map_err(io::Error::other)?.lines(){
            let (reference,object)=line.split_once(' ').ok_or_else(||invalid("invalid checkpoint reference"))?;
            if let Some(id)=reference.strip_prefix("refs/antigem/cp/"){
                actual.insert(id,oid(object)?);
            }
        }
        for (id,tree) in ids.into_iter().zip(expected){
            if actual.get(id).copied()!=Some(oid(tree)?){
                return Err(invalid("checkpoint reference does not match its recorded trees"));
            }
        }
        Ok(())
    }
    fn drop_records(&mut self,ids:&BTreeSet<String>,forget:bool)->Result<usize>{
        self.validate_live_refs()?;
        let mut kept=Vec::new();
        let mut dropped=Vec::new();
        for r in &self.records{
            let id=Self::valid_id(need(r,"id")?)?;
            if ids.contains(id){dropped.push(id.to_owned());}
            else{kept.push(r.clone());}
        }
        let root=&self.state.home_dir;
        let mut changes=Vec::new();
        if !dropped.is_empty(){
            changes.push(change(root,format!("{}/records.json",self.relative),Some(encode(&json!(kept))?))?);
            changes.push(change(root,self.deletion_file(),Some(encode(&json!(dropped))?))?);
        }
        if forget{
            let mut settings=settings(self.state)?;
            object_mut(&mut settings["projects"])?.remove(&self.project);
            changes.push(change(root,SETTINGS.to_owned(),Some(encode(&settings)?))?);
        }
        if !changes.is_empty(){commit(root,changes)?;}
        self.records=kept;
        self.finish_delete()?;
        Ok(dropped.len())
    }
    // Only called under the existing HOME transaction lock, after recovery.
    // Go's last refs and indices are caches, not user-visible checkpoints.
    // Keep unknown refs (including orphan checkpoint refs) intact; they may
    // be the only surviving copy of history after an interrupted migration.
    fn reclaim_caches(&self)->Result<()>{
        self.validate_live_refs()?;
        let git=self.git(None,None);
        let legacy_key=|key:&str|key=="root"||key.strip_prefix('u').is_some_and(|s|
            s.len()==16&&s.bytes().all(|b|b.is_ascii_digit()||(b'a'..=b'f').contains(&b)));
        // Require published Rust history before removing Go's warm caches.
        // A legacy-only store may not yet have a complete migrated inventory.
        let migrated=self.records.iter().any(|r|r["units"].as_array().is_some_and(|units|
            !units.is_empty()&&units.iter().all(|u|u["skipped_complete"].as_bool()==Some(true))));
        if migrated{
            let refs=git.run(&["for-each-ref","--format=%(refname) %(objectname)","refs/antigem/last/"],b"")?;
            for line in std::str::from_utf8(&refs).map_err(io::Error::other)?.lines(){
                let (reference,object)=line.split_once(' ').ok_or_else(||invalid("invalid legacy cache reference"))?;
                if reference.strip_prefix("refs/antigem/last/").is_some_and(legacy_key){
                    git.run(&["update-ref","-d",reference,oid(object)?],b"")?;
                }
            }
        }
        for entry in fs::read_dir(self.dir.join("index"))?{
            let entry=entry?;
            let path=entry.path();
            if path==self.scratch.0{continue;}
            let name=entry.file_name();
            let Some(name)=name.to_str()else{continue;};
            if migrated&&legacy_key(name)&&entry.file_type()?.is_file(){
                fs::remove_file(path)?;
            }else if name.strip_prefix("rust-").is_some_and(valid_nonce)&&entry.file_type()?.is_dir(){
                // Stale scratch indices from an interrupted Rust worker.
                // There cannot be another active worker for this HOME.
                fs::remove_dir_all(path)?;
            }
        }
        git.run(&["-c","pack.threads=1","gc","--quiet","--prune=now"],b"")?;
        Ok(())
    }

    /// Apply age/count retention and preserve the newest survivor under
    /// storage pressure. Freshly published turns and undo copies younger
    /// than a day are protected. Never delete a user's repository.
    fn retain(&mut self,newest:&str)->Result<(usize,bool)>{
        let at=now();
        let retention=self.settings["retention_days"].as_u64().unwrap_or(0);
        let per_chat=self.settings["max_per_chat"].as_u64().unwrap_or(0);
        let max_size=self.settings["max_project_mb"].as_u64().unwrap_or(0).saturating_mul(1024*1024);
        let age_ms=retention.saturating_mul(86_400_000);
        let mut ordered:Vec<&Value>=self.records.iter().collect();
        // Stable newest-first ordering also preserves the newest appended record on timestamp ties.
        ordered.reverse();
        ordered.sort_by_key(|r|std::cmp::Reverse(r["time"].as_i64().unwrap_or(0)));
        let mut counts:BTreeMap<&str,u64>=BTreeMap::new();
        let mut pre=0u64;
        let mut drop_ids=BTreeSet::new();
        for r in ordered{
            let id=Self::valid_id(need(r,"id")?)?;
            let age=at.saturating_sub(r["time"].as_i64().unwrap_or(0)).max(0) as u64;
            let old=retention>0&&age>age_ms;
            if field(r,"kind")=="pre-restore"{
                pre+=1;
                if id!=newest&&age>86_400_000&&(old||pre>20){drop_ids.insert(id.to_owned());}
                continue;
            }
            if field(r,"kind")!="turn"{continue;}
            if id!=newest&&old{drop_ids.insert(id.to_owned());continue;}
            let n=counts.entry(field(r,"chat_id")).or_default();
            *n+=1;
            if id!=newest&&per_chat>0&&*n>per_chat{drop_ids.insert(id.to_owned());}
        }
        let mut removed=if drop_ids.is_empty(){0}else{self.drop_records(&drop_ids,false)?};
        // Age retention may remove even the last expired checkpoint during
        // a sweep. Size retention, like Go, must keep the newest survivor.
        let size_protected=self.records.iter().max_by_key(|r|r["time"].as_i64().unwrap_or(0))
            .map(|r|field(r,"id").to_owned()).unwrap_or_default();
        // Reclaim dangling preview/snapshot objects before sacrificing any
        // retained records for a storage quota.
        let mut size=if max_size>0{tree_size(&self.dir)?}else{0};
        if max_size>0&&size>max_size{
            self.reclaim_caches()?;
            size=tree_size(&self.dir)?;
        }
        for _ in 0..4{
            if max_size==0||size<=max_size{break;}
            let mut candidates:Vec<_>=self.records.iter().filter(|r|{
                field(r,"id")!=newest&&field(r,"id")!=size_protected&&match field(r,"kind"){
                    "turn"=>true,
                    "pre-restore"=>at.saturating_sub(r["time"].as_i64().unwrap_or(0))>86_400_000,
                    _=>false
                }
            }).collect();
            candidates.sort_by_key(|r|r["time"].as_i64().unwrap_or(0));
            let n=(self.records.len()/4).max(1);
            let ids:BTreeSet<String>=candidates.into_iter().take(n).map(|r|field(r,"id").to_owned()).collect();
            if ids.is_empty(){break;}
            removed+=self.drop_records(&ids,false)?;
            size=tree_size(&self.dir)?;
        }
        Ok((removed,max_size>0&&size>max_size))
    }

    fn deletion_file(&self)->String{format!("{}/pending-delete.json",self.relative)}
    fn valid_id(id:&str)->Result<&str>{
        if id.is_empty()||id.len()>128||!id.bytes().all(|b|b.is_ascii_lowercase()||b.is_ascii_digit()||b==b'-'){
            return Err(invalid("invalid checkpoint reference ID"));
        }
        Ok(id)
    }
    fn finish_delete(&self)->Result<()>{
        let root=&self.state.home_dir;
        let relative=self.deletion_file();
        let Some(pending)=read_json(root,&relative)? else{return Ok(());};
        let ids:Vec<String>=serde_json::from_value(pending).map_err(io::Error::other)?;
        let mut seen=BTreeSet::new();
        for id in &ids{
            Self::valid_id(id)?;
            if !seen.insert(id)||self.records.iter().any(|r|field(r,"id")==id){
                return Err(invalid("pending deletion conflicts with live checkpoint"));
            }
        }
        self.validate_live_refs()?;
        let git=self.git(None,None);
        // One idempotent native reference transaction. Pending metadata
        // remains durable until deletion and garbage collection finish.
        if !ids.is_empty(){
            let commands:String=ids.iter().map(|id|format!("delete refs/antigem/cp/{id}\n")).collect();
            git.run(&["update-ref","--stdin"],commands.as_bytes())?;
        }
        // Only reclaim unreachable objects; existing last/index refs and
        // every surviving checkpoint remain rooted. No user repository is used.
        if !ids.is_empty(){git.run(&["-c","pack.threads=1","gc","--quiet","--prune=now"],b"")?;}
        write(root,&relative,None)
    }
    fn delete(&mut self,body:&Value)->Result<Value>{
        let all=body["all"].as_bool().unwrap_or(false);
        let forget=body["forget"].as_bool().unwrap_or(false);
        if forget&&!all{return Err(input("forget requires all checkpoints"));}
        let age=body["older_than_days"].as_i64().unwrap_or(0);
        if age<0{return Err(input("invalid checkpoint age"));}
        let raw_ids:Vec<String>=if body["ids"].is_null(){Vec::new()}
            else{serde_json::from_value(body["ids"].clone()).map_err(io::Error::other)?};
        let requested:BTreeSet<_>=raw_ids.iter().map(|id|Self::valid_id(id)).collect::<Result<_>>()?;
        if !all&&age==0&&requested.is_empty(){return Err(input("select checkpoints to delete"));}
        let before=tree_size(&self.dir)?;
        let threshold=now().saturating_sub(age.saturating_mul(86_400_000));
        let mut ids=BTreeSet::new();
        for r in &self.records{
            let id=Self::valid_id(need(r,"id")?)?;
            if all||requested.contains(id)||(age>0&&r["time"].as_i64().unwrap_or(0)<threshold){
                ids.insert(id.to_owned());
            }
        }
        let dropped=self.drop_records(&ids,forget)?;
        if all{
            // Go's delete-all removes the entire private shadow store.
            // Atomically retire the empty store before recursive removal,
            // so interruption cannot leave a half-deleted active store.
            let retired=retire_store(&self.state.home_dir,&self.dir)?;
            let mut result=json!({"deleted":dropped,"size_before":before,"size_after":0});
            if let Err(e)=fs::remove_dir_all(retired){
                result["cleanup_error"]=json!(e.to_string());
            }
            return Ok(json!({"success":true,"result":result}));
        }
        let after=tree_size(&self.dir)?;
        Ok(json!({"success":true,"result":{"deleted":dropped,"size_before":before,"size_after":after}}))
    }

    fn turn(&mut self,body:&Value,started:Instant,time:i64)->Result<Value>{
        let chat=field(body,"chat_id");
        let agent=field(body,"agent");
        let units=self.snapshot()?;
        let elapsed=started.elapsed().as_millis().min(i64::MAX as u128) as i64;
        let deadline=body["deadline_ms"].as_i64().unwrap_or(0);
        let keys:Vec<_>=std::iter::once(field(body,"key")).filter(|s|!s.is_empty()).collect();
        let record=json!({"id":id()?,"time":time,"kind":"turn","agent":agent,"chat_id":chat,
            "keys":keys,"title":field(body,"title").chars().take(120).collect::<String>(),
            "mid_turn":body["mid_turn"].as_bool().unwrap_or(false),"late":deadline>0&&elapsed>deadline,
            "took_ms":elapsed,"units":units});
        let summary=Self::summary(&record)?;
        let skipped:Vec<String>=units.iter().flat_map(|u|u.skipped.iter().map(|s|shown(&u.path,s))).collect();
        let newest=need(&record,"id")?.to_owned();
        self.append(record,&units)?;
        // The checkpoint is already committed. Cleanup failure is not a
        // failed snapshot and must never lead the caller to retry creation.
        let mut result=json!({"tracked":true,"checkpoint":summary,"skipped":skipped});
        match self.retain(&newest){
            Ok((count,over_limit))=>{
                result["pruned"]=json!(count);
                if over_limit{result["storage_limit_exceeded"]=json!(true);}
            }
            Err(e)=>{result["cleanup_error"]=json!(e.to_string());}
        }
        Ok(json!({"success":true,"result":result}))
    }
    fn preview(&self,record:&Value,current:&[Unit])->Result<Value>{
        let old=self.record_units(record)?;
        let g=self.git(None,None);
        let mut files=Vec::new();
        let mut kept=Vec::new();
        let mut warnings=Vec::new();
        let (mut modified,mut deleted,mut recreated)=(0,0,0);
        for before in &old{
            let Some(after)=current.iter().find(|u|u.path==before.path)else{
                warnings.push(json!({"kind":"repo_gone","text":format!("Repository {} is unavailable and will be left unchanged.",before.path)}));continue;
            };
            if head_changed(&before.head,&after.head){
                warnings.push(json!({"kind":"git_head","text":format!("Git HEAD changed in {}. Branches and staging are not restored.",before.path)}));
            }
            let names=g.run(&["diff-tree","-r","-z","--no-renames","--name-status",&after.tree,&before.tree],b"")?;
            let stats=g.run(&["diff-tree","-r","-z","--no-renames","--numstat",&after.tree,&before.tree],b"")?;
            let mut counts=BTreeMap::new();
            for line in split_z(&stats)?{
                let cols:Vec<_>=line.splitn(3,'\t').collect();
                if cols.len()!=3{return Err(invalid("invalid checkpoint numstat"));}
                counts.insert(cols[2],(cols[0].parse::<u64>().unwrap_or(0),cols[1].parse::<u64>().unwrap_or(0),cols[0]=="-"));
            }
            let names=split_z(&names)?;
            if names.len()%2!=0{return Err(invalid("invalid checkpoint name-status"));}
            let abs=if before.path=="."{self.disk()?.to_path_buf()}else{safe_file(self.disk()?,&before.path)?};
            for pair in names.chunks_exact(2){
                let name=pair[1];
                let path=shown(&before.path,name);
                // Never let a parent tree write into or delete files of a
                // nested repository, even if its boundary changed since the
                // checkpoint. Its own unit is the only valid restore source.
                if old.iter().chain(current.iter()).any(|u|u.path!="."&&u.path!=before.path&&
                    (path==u.path||path.strip_prefix(u.path.as_str()).is_some_and(|s|s.starts_with('/')))&&
                    (before.path=="."||u.path.strip_prefix(before.path.as_str()).is_some_and(|s|s.starts_with('/')))){
                    kept.push(path.clone());
                    warnings.push(json!({"kind":"kept","text":format!("{path} belongs to a nested repository; leave unchanged by the parent checkpoint.")}));
                    continue;
                }
                let full=safe_file(&abs,name)?;
                let present=match fs::symlink_metadata(&full){Ok(_)=>true,Err(e) if e.kind()==io::ErrorKind::NotFound=>false,Err(e)=>return Err(e)};
                let uncertain_legacy_delete=pair[0]=="D"&&!before.skipped_complete&&before.skipped.len()>=200;
                if uncertain_legacy_delete{
                    kept.push(path.clone());
                    warnings.push(json!({"kind":"kept","text":format!("{path} may have been omitted from a truncated legacy skipped-file list; leave unchanged.")}));
                    continue;
                }
                if (pair[0]=="D"&&before.skipped.iter().any(|x|x==name))||(pair[0]=="A"&&present){
                    kept.push(path.clone());warnings.push(json!({"kind":"kept","text":format!("{path} is not safely captured on both sides; leave unchanged.")}));continue;
                }
                let change=match pair[0]{"D"=>{deleted+=1;"deleted"},"A"=>{recreated+=1;"recreated"},"M"|"T"=>{modified+=1;"modified"},_=>return Err(invalid("unsupported checkpoint change"))};
                let (added,removed,binary)=counts.get(name).copied().unwrap_or((0,0,false));
                files.push(json!({"path":path,"change":change,"added":added,"removed":removed,"binary":binary}));
            }
        }
        for u in current{if !old.iter().any(|o|o.path==u.path){warnings.push(json!({"kind":"repo_new","text":format!("New repository {} is left unchanged.",u.path)}));}}
        if record["mid_turn"].as_bool()==Some(true){warnings.push(json!({"kind":"mid_turn","text":"Checkpoint was made during an active turn."}));}
        if record["late"].as_bool()==Some(true){warnings.push(json!({"kind":"late","text":"Checkpoint completed after the requested deadline."}));}
        let skipped:usize=old.iter().map(|u|u.skipped.len()).sum();
        if skipped>0{warnings.push(json!({"kind":"skipped","text":format!("{skipped} files were not captured.")}));}
        let mut later:BTreeMap<(String,String),Value>=BTreeMap::new();let mut later_in_chat=0;
        for r in &self.records{
            if field(r,"kind")!="turn"||r["time"].as_i64().unwrap_or(0)<=record["time"].as_i64().unwrap_or(0){continue;}
            if !field(record,"chat_id").is_empty()&&field(r,"chat_id")==field(record,"chat_id"){
                later_in_chat+=1;continue;
            }
            let item=later.entry((field(r,"agent").into(),field(r,"chat_id").into())).or_insert_with(||json!({"agent":r["agent"],"chat_id":r["chat_id"],"turns":0,"time":0}));
            item["turns"]=json!(item["turns"].as_u64().unwrap_or(0)+1);
            if r["time"].as_i64()>item["time"].as_i64(){item["time"]=r["time"].clone();item["title"]=r["title"].clone();}
        }
        if !later.is_empty(){warnings.push(json!({"kind":"other_chats","text":"Other chats changed this project after the checkpoint."}));}
        warnings.push(json!({"kind":"outside","text":"Only project files are covered; Agent history, branches and external actions are not reverted."}));
        Ok(json!({"checkpoint":Self::summary(record)?,"files":files,"modified":modified,"deleted":deleted,
            "recreated":recreated,"kept":kept,"warnings":warnings,"later_chats":later.into_values().collect::<Vec<_>>(),"later_in_chat":later_in_chat}))
    }

    // Resolve a literal path in a recorded tree, rather than executing a
    // checkout in the user's Git repository. Only regular blobs and links
    // can be restored; gitlinks and directory transitions fail closed.
    fn blob(&self,tree:&str,path:&str)->Result<Option<Blob>>{
        oid(tree)?;safe_rel(path)?;
        let git=self.git(None,None);
        let raw=git.run(&["ls-tree","-z",tree,"--",path],b"")?;
        let rows=split_z(&raw)?;
        if rows.is_empty(){return Ok(None);}
        if rows.len()!=1{return Err(invalid("ambiguous checkpoint tree entry"));}
        let (metadata,name)=rows[0].split_once('\t').ok_or_else(||invalid("invalid tree entry"))?;
        let columns:Vec<_>=metadata.split_whitespace().collect();
        if name!=path||columns.len()!=3||columns[1]!="blob"||!matches!(columns[0],"100644"|"100755"|"120000"){
            return Err(invalid("unsupported checkpoint tree entry"));
        }
        let object=oid(columns[2])?;
        let data=git.run(&["cat-file","blob",object],b"")?;
        Ok(Some(Blob{mode:columns[0].to_owned(),data}))
    }
    fn restore(&mut self,record:&Value,current:&[Unit])->Result<Value>{
        let mut preview=self.preview(record,current)?;
        let old=self.record_units(record)?;
        let changes=preview["files"].as_array().ok_or_else(||invalid("missing preview files"))?;
        // Preflight every path and materialize both sides before publishing
        // an undo point. No worktree writes happen during this stage.
        let mut plans=Vec::new();
        let mut total=0u64;
        for change in changes{
            let path=need(change,"path")?;
            let before=old.iter().filter(|u|u.path=="."||path.strip_prefix(u.path.as_str()).is_some_and(|r|r.starts_with('/')))
                .max_by_key(|u|if u.path=="."{0}else{u.path.len()}).ok_or_else(||invalid("unknown checkpoint unit"))?;
            let after=current.iter().find(|u|u.path==before.path).ok_or_else(||invalid("current checkpoint unit missing"))?;
            let rel=if before.path=="."{path}else{path.strip_prefix(before.path.as_str()).and_then(|r|r.strip_prefix('/')).ok_or_else(||invalid("invalid unit path"))?};
            let root=if before.path=="."{self.disk()?.to_path_buf()}else{safe_file(self.disk()?,&before.path)?};
            if !fs::symlink_metadata(&root)?.is_dir(){return Err(invalid("checkpoint unit changed"));}
            let expected=self.blob(&after.tree,rel)?;
            let desired=self.blob(&before.tree,rel)?;
            match (field(change,"change"),expected.is_some(),desired.is_some()){
                ("modified",true,true)|("deleted",true,false)|("recreated",false,true)=>{},
                _=>return Err(invalid("checkpoint change does not match trees"))
            }
            // Limit memory consumption for a single request. Oversized
            // restores must fail before modifying the project.
            total=total.saturating_add(expected.as_ref().map_or(0,|b|b.data.len() as u64))
                .saturating_add(desired.as_ref().map_or(0,|b|b.data.len() as u64));
            if total>128*1024*1024{return Err(input("restore exceeds 128 MiB preflight limit"));}
            let full=safe_file(&root,rel)?;
            if !matches_disk(&full,expected.as_ref())?{
                return Err(io::Error::new(io::ErrorKind::WouldBlock,format!("{path} changed during restore preflight")));
            }
            plans.push(RestoreFile{root,relative:rel.to_owned(),shown:path.to_owned(),expected,desired});
        }
        let undo=id()?;
        let saved=json!({"id":undo,"time":now(),"kind":"pre-restore","restored_from":need(record,"id")?,
            "title":format!("Before going back to: {}",field(record,"title")),"keys":[],"units":current});
        self.append(saved,current)?;
        let mut errors=Vec::new();
        for plan in &plans{
            if let Err(e)=apply_file(plan){errors.push(format!("{}: {e}",plan.shown));}
        }
        // The old HTTP contract returns errors and the undo ID for a partial
        // restore. Never report a failed file as successfully restored.
        preview["errors"]=json!(errors);
        preview["undo_id"]=json!(undo);
        Ok(json!({"success":true,"result":preview}))
    }

    fn diff(&self,record:&Value,current:&[Unit],file:&str)->Result<Value>{
        safe_rel(file)?;
        let old=self.record_units(record)?;
        let before=old.iter().filter(|u|u.path=="."||file.strip_prefix(u.path.as_str()).is_some_and(|s|s.starts_with('/')))
            .max_by_key(|u|if u.path=="."{0}else{u.path.len()}).ok_or_else(||missing("file not in checkpoint"))?;
        let after=current.iter().find(|u|u.path==before.path).ok_or_else(||missing("repository unavailable"))?;
        let rel=if before.path=="."{file}else{file.strip_prefix(before.path.as_str()).and_then(|s|s.strip_prefix('/')).ok_or_else(||invalid("invalid file path"))?};
        safe_rel(rel)?;
        let data=self.git(None,None).run(&["diff","--no-color","--no-ext-diff","--no-textconv","--no-renames",&after.tree,&before.tree,"--",rel],b"")?;
        let cap=400*1024;let mut text=String::from_utf8_lossy(&data[..data.len().min(cap)]).into_owned();
        if data.len()>cap{text.push_str("\n… (diff cut: too long)\n");}
        Ok(json!({"success":true,"diff":text}))
    }
}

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
    let projects=root.join(".antigem_bridge/checkpoints/projects");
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
    let relative=".antigem_bridge/checkpoints/projects";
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
            let hash=hex::encode(Sha1::digest(project.as_bytes()));
            if &hash[..16]!=name.as_str(){return Err(invalid("checkpoint project identity mismatch"));}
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
        let hash=hex::encode(Sha1::digest(project.as_bytes()));
        let relative=format!(".antigem_bridge/checkpoints/projects/{}/project.json",&hash[..16]);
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
mod tests{
    use super::*;
    #[test]
    fn legacy_head_comparison_preserves_history(){
        assert!(!head_changed("main@main","main@0123456789"));
        assert!(!head_changed("HEAD@HEAD","HEAD@0123456789"));
        assert!(head_changed("main@main","other@0123456789"));
        assert!(head_changed("main@0123456789","main@abcdef0123"));
        assert!(!head_changed("main@0123456789","main@0123456789"));
        assert!(!head_changed("","main@0123456789"));
    }
    #[test]
    fn retired_store_names_are_narrow(){
        assert!(valid_retired_name(".rust-deleted-0123456789abcdef-1234-0123456789abcdef0123456789abcdef"));
        assert!(!valid_retired_name(".rust-deleted-0123456789abcdef"));
        assert!(!valid_retired_name(".rust-deleted-0123456789abcdef-1234-0123456789abcdef0123456789abcdeg"));
    }
    #[test]
    fn snapshot_uses_current_ignore_rules_and_preserves_new_nested_repository(){
        let home=tempfile::tempdir().unwrap();
        let project=tempfile::tempdir().unwrap();
        let p=project.path().canonicalize().unwrap();
        assert!(Command::new("git").args(["init","-q"]).current_dir(&p).status().unwrap().success());
        fs::create_dir(p.join("nested")).unwrap();
        fs::write(p.join("nested/old.txt"),"old").unwrap();
        fs::write(p.join("a.txt"),"first").unwrap();
        let state=SharedStoreState { home_dir: home.path().canonicalize().unwrap(), memory_namespace: None };
        write(&state.home_dir,SETTINGS,Some(r#"{"mode":"all"}"#)).unwrap();
        let first=dispatch(&state,"turn",&json!({"project":p,"key":"first"})).unwrap();
        let id=first["result"]["checkpoint"]["id"].as_str().unwrap();
        let store=Store::open(&state,p.to_str().unwrap().to_owned(),settings(&state).unwrap(),false).unwrap();
        // Go stored an old copy of project excludes inside the shadow.
        fs::write(store.shadow.join("info/exclude"),"a.txt\n").unwrap();
        drop(store);
        fs::write(p.join("a.txt"),"second").unwrap();
        fs::remove_file(p.join("nested/old.txt")).unwrap();
        assert!(Command::new("git").args(["init","-q"]).current_dir(p.join("nested")).status().unwrap().success());
        fs::write(p.join("nested/new.txt"),"new").unwrap();
        let preview=dispatch(&state,"preview",&json!({"project":p,"id":id})).unwrap();
        let files=preview["preview"]["files"].as_array().unwrap();
        assert!(files.iter().any(|f|f["path"]=="a.txt"&&f["change"]=="modified"));
        assert!(!files.iter().any(|f|f["path"].as_str().unwrap().starts_with("nested/")));
        assert!(preview["preview"]["warnings"].as_array().unwrap().iter().any(|w|w["kind"]=="repo_new"));
        let restore=dispatch(&state,"restore",&json!({"project":p,"id":id})).unwrap();
        assert_eq!(restore["result"]["errors"],json!([]));
        assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(),"first");
        assert!(!p.join("nested/old.txt").exists());
        assert_eq!(fs::read_to_string(p.join("nested/new.txt")).unwrap(),"new");
        assert!(p.join("nested/.git").is_dir());
    }
    #[test]
    fn truncated_legacy_skip_list_does_not_delete_unrecorded_files(){
        let home=tempfile::tempdir().unwrap();
        let project=tempfile::tempdir().unwrap();
        let p=project.path().canonicalize().unwrap();
        assert!(Command::new("git").args(["init","-q"]).current_dir(&p).status().unwrap().success());
        fs::write(p.join("known.txt"),"before").unwrap();
        let state=SharedStoreState { home_dir: home.path().canonicalize().unwrap(), memory_namespace: None };
        write(&state.home_dir,SETTINGS,Some(r#"{"mode":"all"}"#)).unwrap();
        let first=dispatch(&state,"turn",&json!({"project":p})).unwrap();
        let id=first["result"]["checkpoint"]["id"].as_str().unwrap();
        let store=Store::open(&state,p.to_str().unwrap().to_owned(),settings(&state).unwrap(),false).unwrap();
        let mut record=store.find(id).unwrap().clone();
        record["units"][0].as_object_mut().unwrap().remove("skipped_complete");
        record["units"][0]["skipped"]=json!((0..200).map(|n|format!("large-{n}")).collect::<Vec<_>>());
        fs::write(p.join("unknown.txt"),"could be a formerly oversized file").unwrap();
        fs::write(p.join("known.txt"),"after").unwrap();
        let current=store.snapshot().unwrap();
        let preview=store.preview(&record,&current).unwrap();
        assert_eq!(preview["deleted"],0);
        assert_eq!(preview["modified"],1);
        assert!(preview["kept"].as_array().unwrap().iter().any(|p|p=="unknown.txt"));
        let current_record=store.find(id).unwrap();
        assert_eq!(store.preview(current_record,&current).unwrap()["deleted"],1);
    }
    #[test]
    fn recreation_uses_no_replace_and_preserves_new_file(){
        let root=tempfile::tempdir().unwrap();
        let plan=RestoreFile{root:root.path().canonicalize().unwrap(),relative:"restored.txt".into(),
            shown:"restored.txt".into(),expected:None,desired:Some(Blob{mode:"100644".into(),data:b"saved".to_vec()})};
        apply_file(&plan).unwrap();
        assert_eq!(fs::read(root.path().join("restored.txt")).unwrap(),b"saved");
        fs::write(root.path().join("restored.txt"),b"new").unwrap();
        assert!(apply_file(&plan).is_err());
        assert_eq!(fs::read(root.path().join("restored.txt")).unwrap(),b"new");
    }
    #[test]
    fn missing_shadow_never_reinitializes_existing_history(){
        let home=tempfile::tempdir().unwrap();
        let project=tempfile::tempdir().unwrap();
        let p=project.path().canonicalize().unwrap();
        assert!(Command::new("git").args(["init","-q"]).current_dir(&p).status().unwrap().success());
        fs::write(p.join("a.txt"),"first").unwrap();
        let state=SharedStoreState { home_dir: home.path().canonicalize().unwrap(), memory_namespace: None };
        write(&state.home_dir,SETTINGS,Some(r#"{"mode":"all"}"#)).unwrap();
        dispatch(&state,"turn",&json!({"project":p,"chat_id":"c"})).unwrap();
        let store=Store::open(&state,p.to_str().unwrap().to_owned(),settings(&state).unwrap(),false).unwrap();
        let shadow=store.shadow.clone();
        let records=store.dir.join("records.json");
        let original=fs::read(&records).unwrap();
        drop(store);
        fs::remove_dir_all(&shadow).unwrap();
        assert!(dispatch(&state,"turn",&json!({"project":p,"chat_id":"c"})).is_err());
        assert!(!shadow.exists());
        assert_eq!(fs::read(records).unwrap(),original);
        assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(),"first");
    }
    #[test]
    fn periodic_retention_can_expire_last_turn_but_keeps_fresh_undo(){
        let home=tempfile::tempdir().unwrap();
        let project=tempfile::tempdir().unwrap();
        let p=project.path().canonicalize().unwrap();
        assert!(Command::new("git").args(["init","-q"]).current_dir(&p).status().unwrap().success());
        fs::write(p.join("a.txt"),"before").unwrap();
        let state=SharedStoreState { home_dir: home.path().canonicalize().unwrap(), memory_namespace: None };
        write(&state.home_dir,SETTINGS,Some(r#"{"mode":"all","retention_days":1}"#)).unwrap();
        let first=dispatch(&state,"turn",&json!({"project":p})).unwrap();
        let id=first["result"]["checkpoint"]["id"].as_str().unwrap();
        let restored=dispatch(&state,"restore",&json!({"project":p,"id":id})).unwrap();
        let undo=restored["result"]["undo_id"].as_str().unwrap();
        let mut store=Store::open_storage(&state,p.to_str().unwrap().to_owned(),settings(&state).unwrap()).unwrap();
        // Make the original turn older than the configured retention.
        store.records.iter_mut().find(|r|field(r,"id")==id).unwrap()["time"]=json!(now()-172_800_000);
        write(&state.home_dir,&format!("{}/records.json",store.relative),Some(&encode(&json!(store.records)).unwrap())).unwrap();
        assert_eq!(store.retain("").unwrap().0,1);
        assert!(store.find(id).is_err());
        assert!(store.find(undo).is_ok());
        // Once the undo expires it is eligible for age retention as well.
        store.records[0]["time"]=json!(now()-172_800_000);
        write(&state.home_dir,&format!("{}/records.json",store.relative),Some(&encode(&json!(store.records)).unwrap())).unwrap();
        assert_eq!(store.retain("").unwrap().0,1);
        assert!(store.records.is_empty());
    }
    #[test]
    fn retention_cleans_missing_projects_without_accessing_worktree(){
        let home=tempfile::tempdir().unwrap();
        let project=tempfile::tempdir().unwrap();
        let p=project.path().canonicalize().unwrap();
        assert!(Command::new("git").args(["init","-q"]).current_dir(&p).status().unwrap().success());
        fs::write(p.join("a.txt"),"first").unwrap();
        let state=SharedStoreState { home_dir: home.path().canonicalize().unwrap(), memory_namespace: None };
        write(&state.home_dir,SETTINGS,Some(r#"{"mode":"all","max_per_chat":0}"#)).unwrap();
        let first=dispatch(&state,"turn",&json!({"project":p,"agent":"codex","chat_id":"c"})).unwrap();
        let first_id=first["result"]["checkpoint"]["id"].as_str().unwrap();
        fs::write(p.join("a.txt"),"second").unwrap();
        let second=dispatch(&state,"turn",&json!({"project":p,"agent":"claude","chat_id":"c"})).unwrap();
        let second_id=second["result"]["checkpoint"]["id"].as_str().unwrap();
        project.close().unwrap();
        let mut policy=settings(&state).unwrap();
        policy["max_per_chat"]=json!(1);
        let cleanup=cleanup_if_due(&state,&policy).unwrap().unwrap();
        assert_eq!(cleanup["errors"],json!([]));
        assert_eq!(cleanup["pruned"],1);
        assert!(cleanup_if_due(&state,&policy).unwrap().is_none());
        // A changed policy triggers another pass without waiting 12 hours.
        policy["retention_days"]=json!(1);
        assert!(cleanup_if_due(&state,&policy).unwrap().is_some());
        let store=Store::open_storage(&state,p.to_str().unwrap().to_owned(),policy).unwrap();
        assert!(store.find(first_id).is_err());
        assert!(store.find(second_id).is_ok());
        assert!(store.disk().is_err());
        drop(store);
        let deleted=dispatch(&state,"delete",&json!({"project":p,"all":true})).unwrap();
        assert_eq!(deleted["result"]["deleted"],1);
        assert!(!p.exists());
    }
    #[test]
    fn standalone_turn_keeps_user_index_and_legacy_ref(){
        let home=tempfile::tempdir().unwrap();
        let project=tempfile::tempdir().unwrap();
        let p=project.path();
        assert!(Command::new("git").args(["init","-q"]).current_dir(p).status().unwrap().success());
        fs::write(p.join("a.txt"),"before\n").unwrap();
        fs::write(p.join(".gitignore"),"ignored.txt\n").unwrap();
        fs::write(p.join("ignored.txt"),"private").unwrap();
        let state=SharedStoreState { home_dir: home.path().canonicalize().unwrap(), memory_namespace: None };
        write(&state.home_dir,SETTINGS,Some(r#"{"mode":"all"}"#)).unwrap();
        let project=p.canonicalize().unwrap();
        let result=dispatch(&state,"turn",&json!({"project":project,"agent":"codex","chat_id":"c","key":"k"})).unwrap();
        assert_eq!(result["result"]["tracked"],true);
        assert!(!p.join(".git/index").exists());
        let id=result["result"]["checkpoint"]["id"].as_str().unwrap();
        fs::write(p.join("a.txt"),"after\n").unwrap();
        let preview=dispatch(&state,"preview",&json!({"project":project,"id":id})).unwrap();
        assert_eq!(preview["preview"]["modified"],1);
        let diff=dispatch(&state,"diff",&json!({"project":project,"id":id,"path":"a.txt"})).unwrap();
        assert!(diff["diff"].as_str().unwrap().contains("+before"));
        assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(),"after\n");
        let restore=dispatch(&state,"restore",&json!({"project":project,"id":id})).unwrap();
        assert_eq!(restore["result"]["errors"],json!([]));
        assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(),"before
");
        let undo=restore["result"]["undo_id"].as_str().unwrap();
        let undo_result=dispatch(&state,"restore",&json!({"project":project,"id":undo})).unwrap();
        assert_eq!(undo_result["result"]["errors"],json!([]));
        let undo_of_undo=undo_result["result"]["undo_id"].as_str().unwrap();
        assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(),"after
");
        assert_eq!(fs::read_to_string(p.join("ignored.txt")).unwrap(),"private");
        assert!(!p.join(".git/index").exists());
        let second=dispatch(&state,"turn",&json!({"project":project,"agent":"codex","chat_id":"c","key":"k2"})).unwrap();
        let second_id=second["result"]["checkpoint"]["id"].as_str().unwrap();
        let deleted=dispatch(&state,"delete",&json!({"project":project,"ids":[id]})).unwrap();
        assert_eq!(deleted["result"]["deleted"],1);
        assert!(dispatch(&state,"preview",&json!({"project":project,"id":id})).is_err());
        assert!(dispatch(&state,"preview",&json!({"project":project,"id":second_id})).is_ok());
        assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(),"after\n");
        // The per-chat cap keeps the new checkpoint without rejecting turns.
        write(&state.home_dir,SETTINGS,Some(r#"{"mode":"all","max_per_chat":1}"#)).unwrap();
        let latest=dispatch(&state,"turn",&json!({"project":project,"agent":"codex","chat_id":"c","key":"k3"})).unwrap();
        assert_eq!(latest["result"]["pruned"],1);
        assert!(dispatch(&state,"preview",&json!({"project":project,"id":second_id})).is_err());
        assert!(dispatch(&state,"preview",&json!({"project":project,"id":undo})).is_ok());
        assert!(dispatch(&state,"preview",&json!({"project":project,"id":undo_of_undo})).is_ok());
        // Simulate a Go incremental index and its extra reachability root.
        let store=Store::open(&state,project.to_str().unwrap().to_owned(),settings(&state).unwrap(),false).unwrap();
        let latest_id=latest["result"]["checkpoint"]["id"].as_str().unwrap();
        let tree=store.record_units(store.find(latest_id).unwrap()).unwrap()[0].tree.clone();
        store.git(None,None).run(&["update-ref","refs/antigem/last/root",&tree],b"").unwrap();
        let legacy_index=store.dir.join("index/root");
        fs::write(&legacy_index,b"legacy index").unwrap();
        let dir=store.dir.clone();
        let stale=dir.join("index/rust-1234-0123456789abcdef0123456789abcdef");
        fs::create_dir(&stale).unwrap();
        let unknown=dir.join("index/unrecognized");
        fs::write(&unknown,b"preserve").unwrap();
        store.git(None,None).run(&["update-ref","refs/antigem/cp/orphan",&tree],b"").unwrap();
        store.reclaim_caches().unwrap();
        assert!(!legacy_index.exists());
        assert!(!stale.exists());
        assert!(unknown.exists());
        assert!(store.scratch.0.exists());
        assert!(store.git(None,None).run(&["rev-parse","--verify","refs/antigem/last/root"],b"").is_err());
        assert!(store.git(None,None).run(&["rev-parse","--verify","refs/antigem/cp/orphan"],b"").is_ok());
        store.validate_live_refs().unwrap();
        drop(store);
        let all=dispatch(&state,"delete",&json!({"project":project,"all":true})).unwrap();
        // Each restore creates an undo checkpoint, including the restore of
        // the original undo. Both remain alongside the latest chat checkpoint.
        assert_eq!(all["result"]["deleted"],3);
        assert!(!legacy_index.exists());
        assert!(!dir.exists());
        assert_eq!(all["result"]["size_after"],0);
        assert!(Store::open(&state,project.to_str().unwrap().to_owned(),settings(&state).unwrap(),false).is_err());
        let fresh=dispatch(&state,"turn",&json!({"project":project,"agent":"codex","chat_id":"c","key":"fresh"})).unwrap();
        assert_eq!(fresh["result"]["tracked"],true);
        assert_eq!(fs::read_to_string(p.join("a.txt")).unwrap(),"after\n");
    }
}
