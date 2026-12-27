use super::*;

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
pub(super) fn history_edit(state:&SharedStoreState,route:&str,body:&Value)->Result<Value>{
    let root=&state.home_dir;
    let raw_before=read(root,&state.state_rel())?;
    let mut raw=raw_state(state)?;
    if read(root,&state.state_rel())?!=raw_before{return Err(input("history state changed during operation"));}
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
                let relative=format!("{}/{}",state.memory_rel(),typed.file);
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
        let relative=format!("{}/{}",state.memory_rel(),typed.file);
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
        changes.push(change(root,format!("{}/history/{dir}/INDEX.md", state.memory_rel()),history_index(object(&raw["chats"])?,&dir))?);
    }
    let mut state_change=change(root,state.state_rel(),Some(encode(&raw)?))?;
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
pub(super) const ARCHIVE_FORMAT:&str="agclio-history-v1";
const ARCHIVE_MAX:usize=16*1024*1024;
fn history_archive_path(state:&SharedStoreState,entry:&ChatEntry)->Result<String>{
    let p:Vec<_>=entry.file.split('/').collect();
    if p.len()!=3||p[0]!="history"||p.iter().any(|s|s.is_empty()||*s=="."||*s==".."||s.contains('\\')||s.chars().any(char::is_control))
        || !p[2].ends_with(".md")||p[2].eq_ignore_ascii_case("INDEX.md")||p[2].starts_with('.') {
        return Err(input("invalid archive history path"));
    }
    Ok(format!("{}/{}",state.memory_rel(),entry.file))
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
        let path=history_archive_path(state,&typed)?;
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
pub(super) fn history_import(state:&SharedStoreState,body:&Value)->Result<Value>{
    let archive=body.get("archive").ok_or_else(||input("missing history archive"))?;
    if field(archive,"format")!=ARCHIVE_FORMAT{return Err(input("unsupported history archive format"));}
    let entries=archive["entries"].as_array().ok_or_else(||input("missing archive entries"))?;
    if entries.len()>2048||serde_json::to_vec(archive).map_err(io::Error::other)?.len()>ARCHIVE_MAX{
        return Err(input("history archive exceeds size or count limit"));
    }
    let root=&state.home_dir;
    let raw_before=read(root,&state.state_rel())?;
    let mut raw=raw_state(state)?;
    if read(root,&state.state_rel())?!=raw_before{return Err(input("history state changed during import"));}
    let mut occupied=BTreeMap::new();
    for (id,entry) in object(&raw["chats"])?{
        let typed:ChatEntry=serde_json::from_value(entry.clone()).map_err(io::Error::other)?;
        let path=history_archive_path(state,&typed)?;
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
        let relative=history_archive_path(state,&typed)?;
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
            changes.push(change(root,format!("{}/history/{dir}/INDEX.md", state.memory_rel()),history_index(object(&raw["chats"])?,&dir))?);
        }
        let mut state_change=change(root,state.state_rel(),Some(encode(&raw)?))?;
        state_change.before=raw_before;
        changes.push(state_change);
        commit(root,changes)?;
    }
    Ok(json!({"success":true,"imported":imported,"unchanged":unchanged}))
}
