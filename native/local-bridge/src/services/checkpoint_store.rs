use super::*;
use super::super::checkpoint_settings::tree_size;

impl<'a> Store<'a>{
    pub(super) fn open(state:&'a SharedStoreState,project:String,settings:Value,create:bool)->Result<Self>{
        let disk=project_disk(&project)?;
        Self::open_inner(state,project,settings,create,Some(disk))
    }
    // Cleanup and deletion operate only on the selected HOME's shadow
    // repository. They must work even when the recorded project is gone.
    pub(super) fn open_storage(state:&'a SharedStoreState,project:String,settings:Value)->Result<Self>{
        Self::open_inner(state,project,settings,false,None)
    }
    pub(super) fn disk(&self)->Result<&Path>{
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
    pub(super) fn git(&self,work:Option<PathBuf>,index:Option<PathBuf>)->Git<'_>{
        Git{scratch:&self.scratch,dir:work.clone().unwrap_or_else(||self.dir.clone()),
            shadow:Some(self.shadow.clone()),work,index}
    }
    pub(super) fn snapshot(&self)->Result<Vec<Unit>>{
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
    pub(super) fn find(&self,id:&str)->Result<&Value>{
        self.records.iter().find(|v|field(v,"id")==id).ok_or_else(||missing("checkpoint not found"))
    }
    pub(super) fn record_units(&self,record:&Value)->Result<Vec<Unit>>{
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
    pub(super) fn validate_live_refs(&self)->Result<()>{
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
    pub(super) fn reclaim_caches(&self)->Result<()>{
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
    pub(super) fn retain(&mut self,newest:&str)->Result<(usize,bool)>{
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
    pub(super) fn delete(&mut self,body:&Value)->Result<Value>{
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

    pub(super) fn turn(&mut self,body:&Value,started:Instant,time:i64)->Result<Value>{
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
    pub(super) fn preview(&self,record:&Value,current:&[Unit])->Result<Value>{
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
    pub(super) fn restore(&mut self,record:&Value,current:&[Unit])->Result<Value>{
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

    pub(super) fn diff(&self,record:&Value,current:&[Unit],file:&str)->Result<Value>{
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
