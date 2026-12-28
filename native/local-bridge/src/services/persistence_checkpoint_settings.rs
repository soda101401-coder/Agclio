use super::*;

pub(super) fn settings(state:&SharedStoreState)->Result<Value>{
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
pub(super) fn project_status(settings:&Value,project:&str)->Result<Value>{
    let decision=settings["projects"].get(project).and_then(Value::as_str).unwrap_or("");
    let mode=field(settings,"mode");
    let disk=match checkpoint_git::project_disk(project){Ok(p)=>Some(p),Err(e) if e.kind()==io::ErrorKind::Unsupported=>None,Err(e)=>return Err(e)};
    let exists=disk.as_ref().is_some_and(|p|p.is_dir());
    let is_git=if exists&&crate::bootstrap::runtime_core().is_some(){checkpoint_git::host_is_git(disk.as_ref().unwrap())?}else if exists{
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

pub(super) fn tree_size(dir:&Path)->Result<u64>{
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
    let directory=root.join(CHECKPOINT_PROJECTS);
    // Validate the existing hierarchy; the sentinel need not exist.
    target(root,Path::new(&format!("{CHECKPOINT_PROJECTS}/.sentinel")),false)?;
    match fs::read_dir(&directory){
        Ok(entries)=>{
            for entry in entries{
                let entry=entry?;
                if entry.file_type()?.is_symlink(){return Err(invalid("symlink in checkpoint projects"));}
                if !entry.file_type()?.is_dir(){continue;}
                let name=entry.file_name().into_string().map_err(|_|invalid("invalid checkpoint directory"))?;
                if name.len()!=16||!name.bytes().all(|b|b.is_ascii_hexdigit()){return Err(invalid("invalid checkpoint project key"));}
                let meta=read_json(root,&format!("{CHECKPOINT_PROJECTS}/{name}/project.json"))?
                    .ok_or_else(||invalid("checkpoint project metadata missing"))?;
                let project=need(&meta,"path")?;
                if checkpoint_project_key(project)!=name{return Err(invalid("checkpoint project identity mismatch"));}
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
        let dir=root.join(checkpoint_relative(&project));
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
                if crate::bootstrap::runtime_core().is_none(){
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
            let relative=checkpoint_relative(&project);
            checkpoint_directory_exists(root,Path::new(&relative),&project)?;
            let path=format!("{relative}/records.json");
            let snapshot=store_file(root,Path::new(&path))?.ok_or_else(||missing("no checkpoints for this project"))?;
            // Validate the same bytes we will update, retaining unknown fields and duplicate-key errors.
            let _:Option<Vec<CheckpointRecord>>=serde_json::from_slice(&snapshot).map_err(io::Error::other)?;
            let mut raw:Value=serde_json::from_slice(&snapshot).map_err(io::Error::other)?;
            let record=raw.as_array_mut().ok_or_else(||invalid("invalid checkpoint records"))?.iter_mut()
                .find(|v|field(v,"id")==id).ok_or_else(||missing("checkpoint not found"))?;
            if record["keys"].is_null(){record["keys"]=json!([]);}
            let keys=record["keys"].as_array_mut().ok_or_else(||invalid("invalid checkpoint keys"))?;
            if !keys.iter().any(|k|k.as_str()==Some(key)){keys.push(json!(key));}
            let before=String::from_utf8(snapshot).map_err(io::Error::other)?;
            commit(root,vec![Change{path,before:Some(before),after:Some(encode(&raw)?)}])?;
            Ok(json!({"success":true}))
        }
        _=>Err(input("unsupported checkpoint metadata operation"))
    }
}
