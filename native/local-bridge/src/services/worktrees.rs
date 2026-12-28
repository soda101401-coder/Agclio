//! Native Git worktree registry and safe, scoped mutations. Git itself is the durable directory;
//! session and Team records own leases. A worktree is not a permission sandbox.
use crate::session_runtime::{SessionRuntime,driver::{DriverContext,DriverError},host_requests::HostRequest,types::ProviderId,err_response,transport_context};
use axum::{extract::State,http::HeaderMap,response::{IntoResponse,Response},routing::post,Json,Router};
mod edits;
use serde::{Deserialize,Serialize};use serde_json::{Value,json};use sha2::{Digest,Sha256};use std::path::{Path,PathBuf};
#[derive(Deserialize)]#[serde(rename_all="camelCase")]
struct Request{operation:String,project:String,profile:Option<String>,runtime_id:Option<String>,branch:Option<String>,path:Option<String>,repository_id:Option<String>,expected_head:Option<String>,expected_binding:Option<String>,expected_staged:Option<bool>,expected_untracked:Option<bool>,message:Option<String>,push:Option<bool>,edit_mode:Option<String>,edit_action:Option<String>,hunk_index:Option<usize>,expected_diff:Option<String>,staged_only:Option<bool>}
#[derive(Clone,Debug,Serialize)]#[serde(rename_all="camelCase")]
struct Entry{path:String,branch:String,head:String,is_main:bool,is_current:bool,locked:bool,prunable:bool,detached:bool,worktree_id:String,repository_id:String,leases:u32}
#[derive(Clone)]struct StateData{runtime:SessionRuntime,root:Option<PathBuf>,binding:std::sync::Arc<std::sync::Mutex<Option<String>>>}
fn valid_path(path:&str)->bool{Path::new(path).is_absolute()&&!path.chars().any(char::is_control)}
fn file_path(path:&str)->bool {
 !path.is_empty() && !path.contains('\0') && !Path::new(path).is_absolute() &&
 path.split('/').all(|part| !part.is_empty() && part!="." && part!="..")
}
fn hash(parts:&[&str])->String{let mut h=Sha256::new();for part in parts{h.update(format!("{}:",part.len()));h.update(part.as_bytes());}format!("{:x}",h.finalize())}
fn parse_porcelain(raw:&str,current:&str,repo_id:&str)->Result<Vec<Entry>,DriverError>{
 if !raw.ends_with("\0\0"){return Err(DriverError::internal("Incomplete native worktree listing"));}
 let mut rows=Vec::new();for (index,block) in raw.split("\0\0").filter(|b|!b.is_empty()).enumerate(){
   let mut path=None;let mut head=String::new();let mut branch=String::new();let(mut locked,mut prunable,mut detached,mut bare)=(false,false,false,false);
   for field in block.split('\0'){match field{ "bare"=>bare=true,"detached"=>detached=true,"locked"=>locked=true,"prunable"=>prunable=true,_=>{if let Some(v)=field.strip_prefix("worktree "){path=Some(v.to_owned())}else if let Some(v)=field.strip_prefix("HEAD "){head=v.to_owned()}else if let Some(v)=field.strip_prefix("branch "){branch=v.strip_prefix("refs/heads/").unwrap_or(v).to_owned()}else if field.starts_with("locked "){locked=true}else if field.starts_with("prunable "){prunable=true}}}}
   if bare{continue}let path=path.ok_or_else(||DriverError::internal("Git returned an invalid worktree record"))?;if !Path::new(&path).is_absolute(){return Err(DriverError::internal("Git returned a relative worktree path"));}
   if branch.is_empty(){branch=if detached{format!("detached@{}",head.chars().take(7).collect::<String>())}else{"HEAD".into()};}
   let id=hash(&[repo_id,&path]);let is_current=Path::new(&path)==Path::new(current);rows.push(Entry{path,branch,head,is_main:index==0,is_current,locked,prunable,detached,worktree_id:id,repository_id:repo_id.to_owned(),leases:0});
 }if rows.is_empty(){return Err(DriverError::conflict("Git returned no checked-out worktree"));}Ok(rows)
}
fn sibling(main:&str,branch:&str)->Result<String,DriverError>{let main=Path::new(main);let parent=main.parent().ok_or_else(||DriverError::bad_request("Worktree parent unavailable"))?;let name=main.file_name().and_then(|v|v.to_str()).ok_or_else(||DriverError::bad_request("Invalid repository name"))?;let slug=branch.chars().map(|c|if c.is_ascii_alphanumeric()||matches!(c,'.'|'_'|'-'){c}else{'-'}).take(48).collect::<String>();let suffix=hash(&[branch]);let path=parent.join(format!("{name}-wt-{}-{}",slug.trim_matches('-'),&suffix[..8]));path.to_str().map(str::to_owned).ok_or_else(||DriverError::bad_request("Invalid worktree path"))}
impl StateData{
 async fn git(&self,ctx:&DriverContext,project:&str,op:&str,args:Value)->Result<(bool,String),DriverError>{
  if !valid_path(project){return Err(DriverError::bad_request("Absolute workspace path required"));}
  if let Some(host)=self.runtime.host_requests_handle(){let runtime_id=ctx.runtime_id.clone().ok_or_else(||DriverError::bad_request("Select the owning execution environment"))?;
   let expected=self.binding.lock().unwrap_or_else(|e|e.into_inner()).clone();let reply=host.request(HostRequest{provider:ProviderId::Acp,profile:ctx.profile.clone(),runtime_id:Some(runtime_id.clone()),conversation_id:None,kind:"workspaceGit".into(),intent:json!({"project":project,"operation":op,"args":args,"binding":expected})}).await?;
   if reply["runtimeId"].as_str()!=Some(runtime_id.as_str()){return Err(DriverError::conflict("Workspace execution environment changed"));}
   let binding=reply["binding"].as_str().filter(|s|!s.is_empty()).ok_or_else(||DriverError::internal("Missing workspace execution binding"))?;if expected.as_deref().is_some_and(|v|v!=binding){return Err(DriverError::conflict("Workspace execution binding changed"));}*self.binding.lock().unwrap_or_else(|e|e.into_inner())=Some(binding.to_owned());let code=reply["exitCode"].as_i64().ok_or_else(||DriverError::internal("Missing native Git result"))?;let output=reply["output"].as_str().ok_or_else(||DriverError::internal("Missing native Git output"))?;
   let expected_difference=op=="diff_untracked"&&code==1&&reply["expectedDifference"]==true&&!output.is_empty();
   return Ok((code==0||expected_difference,output.to_owned()))
  }
  let root=self.root.clone().ok_or_else(||DriverError::unavailable("Native projects root unavailable"))?;
  let mut argv=vec!["-c".to_owned(),"core.fsmonitor=false".to_owned(),"-c".to_owned(),"core.hooksPath=/dev/null".to_owned()];argv.extend(git_args(op,&args)?);let refs=argv.iter().map(String::as_str).collect::<Vec<_>>();let target=args["target"].as_str().map(str::to_owned);
  super::git_runtime::standalone_scope(root,async{if let Some(target)=target.as_deref(){super::git::validate_standalone_path(target,op=="add").map_err(DriverError::bad_request)?;}
   let(ok,out,err)=super::git::run_git_output(project,&refs,true).await.map_err(DriverError::internal)?;Ok((ok,if ok{out}else{err}))}).await
 }
 async fn read(&self,ctx:&DriverContext,project:&str,op:&str,args:Value)->Result<String,DriverError>{let(ok,out)=self.git(ctx,project,op,args).await?;if !ok{return Err(DriverError::conflict(format!("Native Git {op} failed: {}",out.chars().take(360).collect::<String>())))}Ok(out)}
 async fn identity(&self,ctx:&DriverContext,project:&str)->Result<(String,String),DriverError>{
  let raw=self.read(ctx,project,"identity",json!({})).await?;let lines=raw.trim_end_matches(['\r','\n']).lines().collect::<Vec<_>>();if lines.len()!=2||!valid_path(lines[0])||!valid_path(lines[1]){return Err(DriverError::conflict("Git did not confirm repository identity"));}
  Ok((lines[0].to_owned(),lines[1].to_owned()))
 }
 async fn probe(&self,ctx:&DriverContext,project:&str)->Result<(String,String,String,Vec<Entry>),DriverError>{
  let(root,common)=self.identity(ctx,project).await?;let repo_id=hash(&[ctx.runtime_id.as_deref().unwrap_or("standalone"),&common]);
  let raw=self.read(ctx,&root,"list",json!({})).await?;let mut rows=parse_porcelain(&raw,&root,&repo_id)?;let head=rows.iter().find(|w|w.is_current).ok_or_else(||DriverError::conflict("Git did not identify current worktree"))?.head.clone();
  let claims=self.runtime.store().workspace_claims(ctx.runtime_id.as_deref()).map_err(|_|DriverError::unavailable("Workspace leases unavailable"))?;
  for row in &mut rows{row.leases=claims.iter().filter(|cwd|cwd.as_deref().is_none_or(|cwd|Path::new(cwd).starts_with(Path::new(&row.path)))).count() as u32; if self.runtime.team_workspace_claimed(ctx.runtime_id.as_deref(),&row.path){row.leases=row.leases.saturating_add(1);}}
  Ok((root,common,head,rows))
 }
}
fn valid_message(s:&str)->bool{!s.trim().is_empty()&&s.len()<=32*1024&&!s.contains('\0')}
fn oid(s:&str)->bool{matches!(s.len(),40|64)&&s.bytes().all(|b|b.is_ascii_hexdigit())}
fn git_args(op:&str,args:&Value)->Result<Vec<String>,DriverError>{let field=|name:&str|args[name].as_str().filter(|s|!s.is_empty()&&!s.chars().any(char::is_control)).ok_or_else(||DriverError::bad_request("Invalid Git argument"));
 let file=||args["file"].as_str().filter(|s|file_path(s)).ok_or_else(||DriverError::bad_request("Invalid repository-relative file"));
 let mut v=match op{
 "identity"=>vec!["rev-parse","--path-format=absolute","--show-toplevel","--git-common-dir"],"list"=>vec!["worktree","list","--porcelain","-z"],
 "check_branch"=>vec!["check-ref-format","--branch",field("branch")?],"branch_exists"=>{let b=field("branch")?;return Ok(vec!["show-ref".into(),"--verify".into(),"--quiet".into(),format!("refs/heads/{b}")])},
 "branch_head"=>{let b=field("branch")?;if b.starts_with('-'){return Err(DriverError::bad_request("Invalid branch"));}return Ok(vec!["rev-parse".into(),"--verify".into(),format!("refs/heads/{b}")])},
 "status"=>vec!["status","--porcelain=v1","-z","--untracked-files=all","--ignored=matching","--ignore-submodules=none"],"contains_head"=>vec!["for-each-ref","--contains=HEAD","--format=%(refname)"],
 "workbench_status"=>vec!["status","--porcelain=v1","-z","-b","--untracked-files=all"],
 "numstat_staged"=>vec!["diff","--no-ext-diff","--no-textconv","--numstat","-z","--cached"],
 "numstat_unstaged"=>vec!["diff","--no-ext-diff","--no-textconv","--numstat","-z"],
 "head"=>vec!["rev-parse","--verify","--quiet","HEAD"],
 "comparison_tracked"=>vec!["diff","--no-ext-diff","--no-textconv","--binary","HEAD","--"],
 "comparison_index"=>vec!["diff","--cached","--no-ext-diff","--no-textconv","--binary","HEAD","--"],
 "comparison_untracked"=>vec!["ls-files","--others","--exclude-standard","-z"],
 "ancestor"=>{let base=field("base")?;if !oid(base){return Err(DriverError::bad_request("Invalid Git revision"));}vec!["merge-base","--is-ancestor",base,"HEAD"]},
 "empty_tree"=>vec!["hash-object","-t","tree","--no-filters","/dev/null"],
 "diff_base"=>{let base=field("base")?;if !oid(base){return Err(DriverError::bad_request("Invalid Git revision"));}vec!["diff","--no-ext-diff","--no-textconv",base,"--",file()?]},
 "untracked_exact"=>vec!["ls-files","--others","--exclude-standard","-z","--",file()?],
 "diff_untracked"=>vec!["diff","--no-index","--no-ext-diff","--no-textconv","--","/dev/null",file()?],
 "entries_exact"=>vec!["ls-files","--cached","--others","-z","--",file()?],
 "restore_worktree"=>vec!["restore","--worktree","--",file()?],
 "restore_staged"=>{let base=field("base")?;if !oid(base){return Err(DriverError::bad_request("Invalid Git revision"));}let mut a=vec!["restore","--source",base,"--staged","--worktree","--",file()?];if let Some(old)=args["oldFile"].as_str(){if !file_path(old){return Err(DriverError::bad_request("Invalid rename source"));}a.push(old);}a},
 "hunk_working"=>vec!["diff","--no-ext-diff","--no-textconv","--no-renames","--full-index","--",file()?],
 "hunk_staged"=>vec!["diff","--cached","--no-ext-diff","--no-textconv","--no-renames","--full-index","--",file()?],
 "conflict_entries"=>vec!["ls-files","--unmerged","-z","--",file()?],
 "conflict_diff"=>vec!["diff","--cc","--no-ext-diff","--no-textconv","--",file()?],
 "apply_hunk"=>{let mut v=vec!["apply","--whitespace=nowarn"];if args["cached"]==true{v.push("--cached");}if args["reverse"]==true{v.push("--reverse");}v},
 "checkout_conflict"=>vec!["checkout",match args["strategy"].as_str(){Some("ours")=>"--ours",Some("theirs")=>"--theirs",_=>return Err(DriverError::bad_request("Unknown conflict strategy"))},"--",file()?],
 "stage_file"=>vec!["add","--",file()?],
 "stage_all"=>vec!["add","-A"],
 "commit_workbench"=>vec!["commit","-m",args["message"].as_str().filter(|v|valid_message(v)).ok_or_else(||DriverError::bad_request("Commit message required"))?],
 "push_workbench"=>vec!["push"],
 "current_branch"=>vec!["rev-parse","--abbrev-ref","HEAD"],
 "push_upstream"=>{let branch=field("branch")?;if branch.starts_with('-'){return Err(DriverError::bad_request("Invalid Git branch"));}vec!["push","-u","--","origin",branch]},
 "remove"=>vec!["worktree","remove","--",field("target")?],"add"=>{let branch=field("branch")?;let target=field("target")?;if args["existing"]==true{vec!["worktree","add","--",target,branch]}else{vec!["worktree","add","-b",branch,"--",target,field("base")?]}},_=>return Err(DriverError::bad_request("Unsupported workspace Git operation"))};
 if matches!(op,"add"|"remove")&&!valid_path(field("target")?){return Err(DriverError::bad_request("Invalid worktree path"));}if matches!(op,"check_branch"|"branch_exists"|"add")&&field("branch")?.starts_with('-'){return Err(DriverError::bad_request("Invalid branch"));}Ok(v.drain(..).map(str::to_owned).collect())}
pub(crate) fn routes<S:Clone+Send+Sync+'static>(runtime:SessionRuntime,root:Option<PathBuf>)->Router<S>{Router::new().route("/api/v2/workspaces/worktrees",post(handle)).with_state(StateData{runtime,root,binding:std::sync::Arc::new(std::sync::Mutex::new(None))})}
async fn handle(State(s):State<StateData>,headers:HeaderMap,Json(req):Json<Request>)->Response{
 let ctx=match transport_context(&headers,req.profile.clone(),req.runtime_id.clone()){Ok(v)=>v,Err(e)=>return err_response(e)};
 let expected=if matches!(req.operation.as_str(),"diff"|"discard"|"commit"|"edit_preview"|"edit_apply"){
    match req.expected_binding.as_ref().filter(|v|!v.is_empty()&&v.len()<=1024&&!v.chars().any(char::is_control)){
       Some(v)=>Some(v.clone()),None=>return err_response(DriverError::conflict("Workspace owner unavailable; refresh before acting"))
    }
 }else{None};
 let mut s=s;s.binding=std::sync::Arc::new(std::sync::Mutex::new(expected));let result=operation(&s,&ctx,req).await;match result{Ok(value)=>Json(value).into_response(),Err(e)=>err_response(e)}
}
async fn verify_head(s:&StateData,ctx:&DriverContext,root:&str,expected:&str)->Result<(),DriverError>{
 let(ok,out)=s.git(ctx,root,"head",json!({})).await?;
 let unborn=oid(expected)&&expected.bytes().all(|b|b==b'0')&&!ok&&out.is_empty();
 if unborn||(ok&&out.trim()==expected){Ok(())}else{Err(DriverError::conflict("Repository HEAD changed; refresh before acting"))}
}
fn current_file_state(status:&super::git::WorkbenchStatus,file:&str)->(bool,bool,bool){
 let staged=status.staged_files.iter().any(|f|f.path==file);
 let unstaged=status.unstaged_files.iter().any(|f|f.path==file);
 let untracked=status.untracked_files.iter().any(|f|f.path==file);
 (staged,unstaged,untracked)
}
async fn operation(s:&StateData,ctx:&DriverContext,req:Request)->Result<Value,DriverError>{
 if !matches!(req.operation.as_str(),"list"|"create"|"remove"|"select"|"inspect"|"diff"|"discard"|"commit"|"edit_preview"|"edit_apply"){return Err(DriverError::bad_request("Unknown worktree operation"));}
 if matches!(req.operation.as_str(),"inspect"|"diff"|"discard"|"commit"|"edit_preview"|"edit_apply")&&s.runtime.host_requests_handle().is_none(){
    return Err(DriverError::unavailable("Guest-private workbench requires the platform Git owner; use the native project Git API"));
 }
 // Parallel native admissions take read leases; Git creation/removal is serialized with the actual native directories.
 let _write=if matches!(req.operation.as_str(),"create"|"remove"|"discard"|"commit"|"edit_apply"){Some(s.runtime.workspace_write_guard().await)}else{None};
 let _read=if matches!(req.operation.as_str(),"inspect"|"diff"|"edit_preview"){Some(s.runtime.workspace_read_guard().await)}else{None};
 let (root,common,head,rows)=s.probe(ctx,&req.project).await?;let repo_id=hash(&[ctx.runtime_id.as_deref().unwrap_or("standalone"),&common]);
 if req.operation=="list"{return Ok(json!({"success":true,"repoRoot":root,"repositoryId":repo_id,"head":head,"worktrees":rows}));}
 if req.repository_id.as_ref().is_some_and(|id|id!=&repo_id){return Err(DriverError::conflict("Repository identity changed"));}
 if req.operation=="inspect"{
   let raw=s.read(ctx,&root,"workbench_status",json!({})).await?;
   let mut status=super::git::decode_status_porcelain(&raw).map_err(DriverError::internal)?;
   for (files,op) in [(&mut status.staged_files,"numstat_staged"),(&mut status.unstaged_files,"numstat_unstaged")] {
     if files.is_empty(){continue;}
     let raw=s.read(ctx,&root,op,json!({})).await?;
     let stats=super::git_workbench::decode_numstat(&raw).map_err(DriverError::internal)?;
     for file in files {(file.additions,file.deletions)=stats.get(&file.path).copied().unwrap_or_default();}
   }
   let (actual_root,actual_common)=s.identity(ctx,&root).await?;
   if actual_root!=root||actual_common!=common{return Err(DriverError::conflict("Repository identity changed"));}
   let owner=s.binding.lock().unwrap_or_else(|e|e.into_inner()).clone().ok_or_else(||DriverError::internal("Workspace owner unavailable"))?;
   verify_head(s,ctx,&root,&head).await?;
   return Ok(json!({"success":true,"repoRoot":root,"repositoryId":repo_id,"head":head,"ownerBinding":owner,"worktrees":rows,
     "status":{"branch":status.branch,"ahead":status.ahead,"behind":status.behind,"stagedFiles":status.staged_files,
       "unstagedFiles":status.unstaged_files,"untrackedFiles":status.untracked_files}}));
 }
 if matches!(req.operation.as_str(),"edit_preview"|"edit_apply"){return edits::run(s,ctx,&req,&root,&common,&head,&repo_id).await;}
 if req.operation=="diff"{
   if req.repository_id.as_deref()!=Some(&repo_id){return Err(DriverError::conflict("Repository selection changed; refresh before preview"));}
   let file=req.path.as_deref().filter(|v|file_path(v)).ok_or_else(||DriverError::bad_request("Invalid repository-relative file"))?;
   // Worktree directory and native common-dir are already captured by probe.
   let (ok,out)=s.git(ctx,&root,"head",json!({})).await?;
   let revision=if ok{out}else if out.is_empty(){s.read(ctx,&root,"empty_tree",json!({})).await?}
       else{return Err(DriverError::conflict("Git HEAD unavailable"));};
   let base=revision.trim();if !oid(base){return Err(DriverError::conflict("Git HEAD or empty tree unavailable"));}
   let mut diff=s.read(ctx,&root,"diff_base",json!({"file":file,"base":base})).await?;
   if diff.is_empty(){
     let listing=s.read(ctx,&root,"untracked_exact",json!({"file":file})).await?;
     if listing.strip_suffix('\0')==Some(file){
       diff=s.read(ctx,&root,"diff_untracked",json!({"file":file})).await?;
     }else if !listing.is_empty(){return Err(DriverError::conflict("Untracked file identity changed"));}
   }
   let (actual_root,actual_common)=s.identity(ctx,&root).await?;
   if actual_root!=root||actual_common!=common{return Err(DriverError::conflict("Repository identity changed"));}
   return Ok(json!({"success":true,"repoRoot":root,"repositoryId":repo_id,"path":file,"diff":diff}));
 }
 if matches!(req.operation.as_str(),"discard"|"commit"){
   if req.repository_id.as_deref()!=Some(&repo_id)||req.expected_head.as_deref()!=Some(&head){
      return Err(DriverError::conflict("Repository selection changed; refresh before acting"));
   }
   verify_head(s,ctx,&root,&head).await?;
   if req.operation=="discard"{
      let file=req.path.as_deref().filter(|v|file_path(v)).ok_or_else(||DriverError::bad_request("Invalid repository-relative file"))?;
      let raw=s.read(ctx,&root,"workbench_status",json!({})).await?;
      let status=super::git::decode_status_porcelain(&raw).map_err(DriverError::internal)?;
      let (staged,unstaged,untracked)=current_file_state(&status,file);
      if !staged&&!unstaged&&!untracked{return Err(DriverError::conflict("File no longer has the selected changes"));}
      if req.expected_staged!=Some(staged)||req.expected_untracked!=Some(untracked){
          return Err(DriverError::conflict("File changes have changed; refresh before discarding"));
      }
      if untracked{
         let listing=s.read(ctx,&root,"untracked_exact",json!({"file":file})).await?;
         if listing.strip_suffix('\0')!=Some(file){return Err(DriverError::conflict("Untracked file identity changed"));}
         s.read(ctx,&root,"discard_untracked",json!({"file":file})).await?;
         if !s.read(ctx,&root,"entries_exact",json!({"file":file})).await?.is_empty(){return Err(DriverError::conflict("Untracked removal not confirmed; refresh before retry"));}
      }else if staged{
         if !oid(&head)||head.bytes().all(|b|b==b'0'){return Err(DriverError::conflict("Initial commit required to restore staged changes"));}
         let old=status.staged_files.iter().find(|f|f.path==file&&f.status=="R").and_then(|f|f.old_path.as_deref());
         if let Some(old)=old{
             let(previous_staged,previous_unstaged,previous_untracked)=current_file_state(&status,old);
             if !file_path(old)||previous_staged||previous_unstaged||previous_untracked{
                 return Err(DriverError::conflict("Rename source has separate changes; refresh before restoring"));
             }
         }
         s.read(ctx,&root,"restore_staged",json!({"file":file,"base":head,"oldFile":old})).await?;
      }else{
         s.read(ctx,&root,"restore_worktree",json!({"file":file})).await?;
      }
      let (actual_root,actual_common)=s.identity(ctx,&root).await?;
      if actual_root!=root||actual_common!=common{return Err(DriverError::conflict("Repository changed; refresh to confirm discard"));}
      verify_head(s,ctx,&root,&head).await?;
      let remaining=s.read(ctx,&root,"workbench_status",json!({})).await?;
      let remaining=super::git::decode_status_porcelain(&remaining).map_err(DriverError::internal)?;
      if current_file_state(&remaining,file)!=(false,false,false){return Err(DriverError::conflict("Discard not confirmed; refresh before retry"));}
      return Ok(json!({"success":true,"repoRoot":root,"repositoryId":repo_id,"discardedPath":file}));
   }
   let message=req.message.as_deref().filter(|v|valid_message(v)).ok_or_else(||DriverError::bad_request("Commit message required"))?;
   let push=req.push.ok_or_else(||DriverError::bad_request("Specify whether to push"))?;
   if !req.staged_only.unwrap_or(false){s.read(ctx,&root,"stage_all",json!({})).await?;}
   verify_head(s,ctx,&root,&head).await?;
   s.read(ctx,&root,"commit_workbench",json!({"message":message})).await?;
   let new_head=s.read(ctx,&root,"head",json!({})).await?;
   let new_head=new_head.trim();
   if !oid(new_head)||new_head==head{return Err(DriverError::conflict("Commit receipt not confirmed; refresh before retry"));}
   let (actual_root,actual_common)=s.identity(ctx,&root).await.map_err(|_|DriverError::conflict(format!("Commit {new_head} created; repository identity receipt unavailable; refresh before retry")))?;
   if actual_root!=root||actual_common!=common{return Err(DriverError::conflict(format!("Commit {new_head} created; repository changed before receipt")));}
   if push{
       verify_head(s,ctx,&root,new_head).await.map_err(|_|DriverError::conflict(format!("Commit {new_head} created; HEAD changed before push; refresh before retry")))?;
       let (ok,error)=s.git(ctx,&root,"push_workbench",json!({})).await.map_err(|_|DriverError::conflict(format!("Commit {new_head} created; push receipt unconfirmed; refresh before retry")))?;
       if !ok{
           if error.to_ascii_lowercase().contains("no upstream"){
               let branch=s.read(ctx,&root,"current_branch",json!({})).await.map_err(|_|DriverError::conflict(format!("Commit {new_head} created; current branch unavailable; push not retried")))?;
               let branch=branch.trim();
               if branch.is_empty()||branch=="HEAD"||branch.starts_with('-')||branch.chars().any(char::is_control){
                    return Err(DriverError::conflict(format!("Commit {new_head} created; push failed: {}",error.chars().take(360).collect::<String>())));
               }
               verify_head(s,ctx,&root,new_head).await.map_err(|_|DriverError::conflict(format!("Commit {new_head} created; HEAD changed before push; refresh before retry")))?;
               let(ok,detail)=s.git(ctx,&root,"push_upstream",json!({"branch":branch})).await.map_err(|_|DriverError::conflict(format!("Commit {new_head} created; push receipt unconfirmed; refresh before retry")))?;
               if !ok{return Err(DriverError::conflict(format!("Commit {new_head} created; push failed: {}",detail.chars().take(360).collect::<String>())));}
           }else{return Err(DriverError::conflict(format!("Commit {new_head} created; push failed: {}",error.chars().take(360).collect::<String>())));}
       }
   }
   return Ok(json!({"success":true,"repoRoot":root,"repositoryId":repo_id,"commit":new_head,"pushed":push}));
 }
 if req.operation=="create"{
  if req.expected_head.as_deref().is_some_and(|expected|expected!=head){return Err(DriverError::conflict("Worktree base changed; refresh before creating"));}
  if !oid(&head)||!head.chars().any(|c|c!='0'){return Err(DriverError::conflict("Create the initial commit before creating a worktree"));}
  let branch=req.branch.as_deref().filter(|v|!v.is_empty()&&!v.starts_with('-')&&!v.chars().any(char::is_control)).ok_or_else(||DriverError::bad_request("Branch required"))?;
  let checked=s.read(ctx,&root,"check_branch",json!({"branch":branch})).await?;if checked.trim()!=branch{return Err(DriverError::bad_request("Invalid branch"));}
  if let Some(row)=rows.iter().find(|w|!w.detached&&w.branch==branch){if row.prunable||!valid_path(&row.path)||req.expected_head.as_deref().is_some_and(|expected|expected!=row.head){return Err(DriverError::conflict("Existing worktree is unavailable or its base changed"));}return Ok(json!({"success":true,"worktree":row,"reused":true}));}
  let parent=rows.iter().find(|w|w.is_main).ok_or_else(||DriverError::conflict("Primary checkout unavailable"))?;let target=sibling(&parent.path,branch)?;
  let(exists,_) = s.git(ctx,&root,"branch_exists",json!({"branch":branch})).await?;
  if exists&&req.expected_head.is_some()&&s.read(ctx,&root,"branch_head",json!({"branch":branch})).await?.trim()!=head{return Err(DriverError::conflict("Existing branch has a different base"));}
  s.read(ctx,&root,"add",json!({"branch":branch,"target":target,"base":head,"existing":exists})).await?;
  let(_,actual,_,after)=s.probe(ctx,&root).await?;if actual!=common{return Err(DriverError::conflict("Repository changed during native worktree creation"));}
  let row=after.iter().find(|w|w.path==target&&w.branch==branch&&!w.detached&&oid(&w.head)&&req.expected_head.as_deref().is_none_or(|expected|expected==w.head)).ok_or_else(||DriverError::internal("Native worktree creation receipt unavailable; refresh before retry"))?;return Ok(json!({"success":true,"worktree":row,"reused":false}));
 }
 let path=req.path.as_deref().filter(|v|valid_path(v)).ok_or_else(||DriverError::bad_request("Worktree path required"))?;let row=rows.iter().find(|w|w.path==path).ok_or_else(||DriverError::conflict("Worktree is no longer registered"))?;
 if row.prunable{return Err(DriverError::conflict("Missing worktree; repair or restore it in Git"));}
 if req.operation=="select"{let(actual_root,actual_common,actual_head,_)=s.probe(ctx,path).await?;if actual_root!=path||actual_common!=common||actual_head!=row.head{return Err(DriverError::conflict("Worktree identity changed"));}return Ok(json!({"success":true,"worktree":row}));}
 if row.is_main||row.is_current||row.locked||row.leases!=0{return Err(DriverError::conflict("Worktree is current, locked or leased by a session/Team"));}
 if req.repository_id.as_deref()!=Some(&repo_id)||req.expected_head.as_deref()!=Some(&row.head){return Err(DriverError::conflict("Worktree selection changed; refresh before removal"));}
 let(actual_root,actual_common,actual_head,_)=s.probe(ctx,path).await?;if actual_root!=path||actual_common!=common||actual_head!=row.head{return Err(DriverError::conflict("Worktree identity changed"));}
 if !s.read(ctx,path,"status",json!({})).await?.is_empty(){return Err(DriverError::conflict("Worktree contains local changes or ignored files"));}
 if row.detached&&s.read(ctx,path,"contains_head",json!({})).await?.trim().is_empty(){return Err(DriverError::conflict("Detached worktree has unreferenced commits; preserve a branch first"));}
 s.read(ctx,&root,"remove",json!({"target":path})).await?;
 let(_,actual,_,after)=s.probe(ctx,&root).await?;if actual!=common||after.iter().any(|w|w.path==path){return Err(DriverError::internal("Native worktree removal not confirmed"));}Ok(json!({"success":true,"removedPath":path}))
}
#[cfg(test)]mod tests{use super::*;#[test]fn strict_porcelain_has_real_identity_and_preserves_spaces(){let raw="worktree /tmp/repo\0HEAD abc\0branch refs/heads/main\0\0worktree /tmp/space here\0HEAD def\0detached\0locked testing\0\0";let rows=parse_porcelain(raw,"/tmp/repo","repo").unwrap();assert!(rows[0].is_main&&rows[0].is_current);assert!(rows[1].locked&&rows[1].detached);assert_eq!(rows[1].path,"/tmp/space here");assert_ne!(rows[0].worktree_id,rows[1].worktree_id);assert!(parse_porcelain("bad\0\0","/tmp/repo","repo").is_err());assert_ne!(sibling("/tmp/repo","foo/bar").unwrap(),sibling("/tmp/repo","foo-bar").unwrap());}}
#[cfg(test)]
mod route_tests {
    use super::*;
    use crate::session_runtime::types::{SessionKey,SessionSnapshot,SessionDelta};
    fn git(path:&Path,args:&[&str])->String{
        let out=std::process::Command::new("git").arg("-C").arg(path).args(args).env("GIT_TERMINAL_PROMPT","0").output().unwrap();
        assert!(out.status.success(),"git {:?}: {}",args,String::from_utf8_lossy(&out.stderr));String::from_utf8(out.stdout).unwrap().trim().to_owned()
    }
    async fn serve(runtime:SessionRuntime,root:PathBuf)->(String,tokio::task::JoinHandle<()>) {
        let router:Router<()> = routes(runtime,Some(root));let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url=format!("http://{}/api/v2/workspaces/worktrees",listener.local_addr().unwrap());let task=tokio::spawn(async move{axum::serve(listener,router).await.unwrap()});(url,task)
    }
    async fn call(http:&reqwest::Client,url:&str,value:Value)->(u16,Value){let reply=http.post(url).json(&value).send().await.unwrap();let code=reply.status().as_u16();(code,reply.json().await.unwrap())}
    #[tokio::test]
    async fn worktree_native_route_creates_reuses_and_protects_real_leases(){
        let temp=tempfile::tempdir().unwrap();let projects=temp.path().join("projects");std::fs::create_dir_all(&projects).unwrap();let repo=projects.join("repo with spaces");std::fs::create_dir(&repo).unwrap();
        git(&repo,&["init","-q"]);git(&repo,&["config","user.name","Workspace Test"]);git(&repo,&["config","user.email","workspace@example.invalid"]);std::fs::write(repo.join("tracked"),"base").unwrap();std::fs::write(repo.join(".gitignore"),"ignored-cache\n").unwrap();git(&repo,&["add","tracked",".gitignore"]);git(&repo,&["commit","-qm","base"]);let head=git(&repo,&["rev-parse","HEAD"]);
        let home=temp.path().join("bridge-home");let runtime=SessionRuntime::builder_with_home(home.clone()).with_workspace_root(projects.clone()).build();let(url,server)=serve(runtime.clone(),projects.clone()).await;
        let http=reqwest::Client::builder().no_proxy().timeout(std::time::Duration::from_secs(20)).build().unwrap();let project=repo.to_str().unwrap();
        let (code,listing)=call(&http,&url,json!({"operation":"list","project":project})).await;assert_eq!(code,200,"{listing}");assert_eq!(listing["worktrees"][0]["head"],head);let repository=listing["repositoryId"].as_str().unwrap().to_owned();
        let create=json!({"operation":"create","project":project,"repositoryId":repository,"branch":"feature/alpha"});let(code,created)=call(&http,&url,create.clone()).await;assert_eq!(code,200,"{created}");assert_eq!(created["reused"],false);let target=created["worktree"]["path"].as_str().unwrap().to_owned();let target_path=Path::new(&target);assert!(target_path.is_dir());assert_eq!(created["worktree"]["head"],head);assert_eq!(git(target_path,&["branch","--show-current"]),"feature/alpha");
        let(code,reused)=call(&http,&url,create).await;assert_eq!(code,200,"{reused}");assert_eq!(reused["reused"],true);assert_eq!(reused["worktree"]["worktreeId"],created["worktree"]["worktreeId"]);
        let(code,selected)=call(&http,&url,json!({"operation":"select","project":project,"path":target,"repositoryId":repository})).await;assert_eq!(code,200,"{selected}");assert_eq!(selected["worktree"]["path"],target);
        let remove=|expected_head:&str|json!({"operation":"remove","project":project,"path":target,"repositoryId":repository,"expectedHead":expected_head});
        assert_eq!(call(&http,&url,remove(&"0".repeat(40))).await.0,409);std::fs::write(target_path.join("dirty"),"keep").unwrap();assert_eq!(call(&http,&url,remove(&head)).await.0,409);assert_eq!(std::fs::read_to_string(target_path.join("dirty")).unwrap(),"keep");std::fs::remove_file(target_path.join("dirty")).unwrap();
        std::fs::write(target_path.join("ignored-cache"),"keep ignored").unwrap();assert_eq!(call(&http,&url,remove(&head)).await.0,409);assert_eq!(std::fs::read_to_string(target_path.join("ignored-cache")).unwrap(),"keep ignored");std::fs::remove_file(target_path.join("ignored-cache")).unwrap();
        git(target_path,&["checkout","--detach"]);std::fs::write(target_path.join("tracked"),"detached local commit").unwrap();git(target_path,&["add","tracked"]);git(target_path,&["commit","-qm","detached commit"]);let detached=git(target_path,&["rev-parse","HEAD"]);assert_eq!(call(&http,&url,remove(&detached)).await.0,409);assert_eq!(git(target_path,&["rev-parse","HEAD"]),detached);git(target_path,&["branch","saved-detached",&detached]);git(target_path,&["checkout","feature/alpha"]);
        git(&repo,&["worktree","lock",&target]);assert_eq!(call(&http,&url,remove(&head)).await.0,409);git(&repo,&["worktree","unlock",&target]);
        std::fs::write(target_path.join("tracked"),"unmerged change").unwrap();git(target_path,&["add","tracked"]);git(target_path,&["commit","-qm","worktree commit"]);let new_head=git(target_path,&["rev-parse","HEAD"]);assert_ne!(head,new_head);
        let key=SessionKey::validated("other-profile",ProviderId::Codex,"actual-native-chat").unwrap();let mut snapshot=SessionSnapshot::empty(key.clone());snapshot.native_ext=json!({"cwd":target});runtime.store().replace_snapshot(snapshot);assert_eq!(call(&http,&url,remove(&new_head)).await.0,409);
        server.abort();let _=server.await;
        let recovered=SessionRuntime::builder_with_home(home).with_workspace_root(projects.clone()).build();let(url,server)=serve(recovered.clone(),projects).await;
        let (code,list)=call(&http,&url,json!({"operation":"list","project":project})).await;assert_eq!(code,200,"{list}");let row=list["worktrees"].as_array().unwrap().iter().find(|row|row["path"]==target).unwrap();assert_eq!(row["head"],new_head);assert_eq!(row["leases"],1);
        assert_eq!(call(&http,&url,remove(&new_head)).await.0,409);recovered.store().apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"archived":true})});
        let(code,removed)=call(&http,&url,remove(&new_head)).await;assert_eq!(code,200,"{removed}");assert!(!target_path.exists());assert_eq!(git(&repo,&["rev-parse","refs/heads/feature/alpha"]),new_head);server.abort();
    }
}

#[cfg(test)]
mod guest_workbench_tests {
    use super::*;
    use crate::session_runtime::host_requests::HostRequests;

    /// Fixture host executes native Git, not predetermined success receipts.
    #[tokio::test]
    async fn guest_owner_inspect_diff_and_link_preview() {
        let temp=tempfile::tempdir().unwrap();
        let repo=temp.path().join("guest-private");
        std::fs::create_dir(&repo).unwrap();
        let run=|args:&[&str]| {
            let out=std::process::Command::new("git").current_dir(&repo).args(args).output().unwrap();
            assert!(out.status.success(),"{}",String::from_utf8_lossy(&out.stderr));
        };
        run(&["init","-q"]);run(&["config","user.name","Fixture"]);run(&["config","user.email","fixture@example.invalid"]);
        std::fs::write(repo.join("tracked"),"base\n").unwrap();run(&["add","tracked"]);run(&["commit","-qm","base"]);
        std::fs::write(repo.join("tracked"),"base\nstaged\n").unwrap();run(&["add","tracked"]);
        std::fs::write(repo.join("tracked"),"base\nstaged\nunstaged\n").unwrap();
        std::fs::create_dir(repo.join("nested")).unwrap();std::fs::create_dir(repo.join("race")).unwrap();
        std::fs::write(repo.join("race/leaf"),"authorized").unwrap();
        std::fs::write(repo.join("nested/file with spaces"),"preview\n").unwrap();
        std::fs::write(repo.join("replace-file"),"original").unwrap();
        std::fs::write(temp.path().join("outside"),"DO_NOT_READ_OUTSIDE\n").unwrap();
        std::fs::create_dir(temp.path().join("outside-dir")).unwrap();
        std::fs::write(temp.path().join("outside-dir/leaf"),"DO_NOT_READ_OUTSIDE").unwrap();
        std::os::unix::fs::symlink("../outside",repo.join("link")).unwrap();
        let secret="c".repeat(64);let broker=HostRequests::new(secret.clone()).unwrap();
        let runtime=SessionRuntime::builder_with_home(temp.path().join("store")).with_host_requests(broker.clone()).build();
        let router:Router<()> = routes(runtime,None).merge(broker.routes());
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base=format!("http://{}",listener.local_addr().unwrap());
        let server=tokio::spawn(async move{axum::serve(listener,router).await.unwrap()});
        let http=reqwest::Client::builder().no_proxy().build().unwrap();
        let worker=tokio::spawn({let http=http.clone();let base=base.clone();async move {
            loop {
                let next=http.post(format!("{base}/api/local/session-host/next")).header("x-agclio-host-control",&secret).send().await.unwrap().json::<Value>().await.unwrap();
                let item=&next["item"];if item.is_null(){continue;}
                let intent=&item["request"]["intent"];assert_eq!(item["request"]["kind"],"workspaceGit");
                let op=intent["operation"].as_str().unwrap();let args=&intent["args"];
                let project=intent["project"].as_str().unwrap();
                if intent["binding"].as_str().is_some_and(|value|value!="fixed-install"){
                    let receipt=json!({"requestId":item["requestId"],"success":false,"error":"Workspace execution binding changed"});
                    http.post(format!("{base}/api/local/session-host/receipt")).header("x-agclio-host-control",&secret).json(&receipt).send().await.unwrap();
                    continue;
                }
                let mut argv=if op=="discard_untracked"{vec![format!("./{}",Path::new(args["file"].as_str().unwrap()).file_name().unwrap().to_str().unwrap())]}else{git_args(op,args).unwrap()};
                let mut command=if matches!(op,"diff_untracked"|"discard_untracked"){
                    let file=Path::new(args["file"].as_str().unwrap());
                    let parent=if file.parent().unwrap().as_os_str().is_empty(){PathBuf::from(project)}else{Path::new(project).join(file.parent().unwrap())};
                    *argv.last_mut().unwrap()=format!("./{}",file.file_name().unwrap().to_str().unwrap());
                    let mut cmd=std::process::Command::new("/bin/sh");
                    cmd.args(["-c","cd -P -- \"$1\" || exit 125; test \"$PWD\" = \"$1\" || exit 125; shift; exec \"$@\"","agclio-untracked"])
                        .arg(parent).arg(if op=="discard_untracked"{"unlink"}else{"git"});cmd
                }else{std::process::Command::new("git")};
                let write=matches!(op,"discard_untracked"|"restore_worktree"|"restore_staged"|"stage_all"|"commit_workbench"|"push_workbench"|"push_upstream"|"apply_hunk"|"checkout_conflict"|"stage_file");
                command.current_dir(project);
                if op!="discard_untracked"{command.args(["--no-optional-locks","--literal-pathspecs"]);if !write{command.args(["-c","core.fsmonitor=false","-c","core.hooksPath=/dev/null"]);}}
                command.args(argv).env("LC_ALL","C");
                let output=if op=="apply_hunk"{
                    use std::io::Write;
                    let mut child=command.stdin(std::process::Stdio::piped()).stdout(std::process::Stdio::piped()).stderr(std::process::Stdio::piped()).spawn().unwrap();
                    child.stdin.take().unwrap().write_all(args["patch"].as_str().unwrap().as_bytes()).unwrap();
                    child.wait_with_output().unwrap()
                }else{command.output().unwrap()};
                let code=output.status.code().unwrap();let stdout=String::from_utf8(output.stdout).unwrap();let stderr=String::from_utf8(output.stderr).unwrap();
                // The guest parent may be replaced after exact ls-files verification.
                if op=="untracked_exact"&&args["file"]=="race/leaf"{
                    let repo=Path::new(project);std::fs::rename(repo.join("race"),repo.join("original-race")).unwrap();
                    std::os::unix::fs::symlink("../outside-dir",repo.join("race")).unwrap();
                }
                if op=="untracked_exact"&&args["file"]=="replace-file"{
                    let target=Path::new(project).join("replace-file");std::fs::remove_file(&target).unwrap();
                    std::fs::create_dir(&target).unwrap();std::fs::write(target.join("must-survive"),"keep").unwrap();
                }
                let expected_difference=op=="diff_untracked"&&code==1&&stderr.is_empty()&&!stdout.is_empty();
                let text=if code==0||expected_difference||(write&&stderr.is_empty()){&stdout}else{&stderr};
                let receipt=json!({"requestId":item["requestId"],"success":true,"result":{"runtimeId":"app:linux:fixture","binding":"fixed-install","exitCode":code,"output":text,"expectedDifference":expected_difference}});
                assert_eq!(http.post(format!("{base}/api/local/session-host/receipt")).header("x-agclio-host-control",&secret).json(&receipt).send().await.unwrap().json::<Value>().await.unwrap()["accepted"],true);
            }
        }});
        let call=|operation:&str,path:Option<&str>,repository_id:Option<&str>| {
            let request=json!({"operation":operation,"project":repo,"runtimeId":"app:linux:fixture","path":path,"repositoryId":repository_id,"expectedBinding":repository_id.map(|_|"fixed-install")});
            http.post(format!("{base}/api/v2/workspaces/worktrees")).json(&request).send()
        };
        async fn ok(response:reqwest::Response)->Value{
            let code=response.status().as_u16();let body=response.json::<Value>().await.unwrap();
            assert_eq!(code,200,"{body}");body
        }
        let status=ok(call("inspect",None,None).await.unwrap()).await;let id=status["repositoryId"].as_str().unwrap();
        assert_eq!(status["status"]["stagedFiles"][0]["additions"],1);assert_eq!(status["status"]["unstagedFiles"][0]["additions"],1);
        let result=ok(call("diff",Some("tracked"),Some(id)).await.unwrap()).await;assert!(result["diff"].as_str().unwrap().contains("+staged"));assert!(result["diff"].as_str().unwrap().contains("+unstaged"));
        let result=ok(call("diff",Some("nested/file with spaces"),Some(id)).await.unwrap()).await;assert!(result["diff"].as_str().unwrap().contains("+preview"));
        let diff=ok(call("diff",Some("link"),Some(id)).await.unwrap()).await;let diff=diff["diff"].as_str().unwrap();assert!(diff.contains("+../outside"));assert!(!diff.contains("DO_NOT_READ_OUTSIDE"));
        let result=call("diff",Some("race/leaf"),Some(id)).await.unwrap();
        assert_eq!(result.status().as_u16(),409);assert!(!result.text().await.unwrap().contains("DO_NOT_READ_OUTSIDE"));
        assert_eq!(call("diff",Some("../outside"),Some(id)).await.unwrap().status().as_u16(),400);
        assert_eq!(call("diff",Some("tracked"),Some("wrong")).await.unwrap().status().as_u16(),409);
        let endpoint=format!("{base}/api/v2/workspaces/worktrees");
        let head=status["head"].as_str().unwrap();
        let binding=status["ownerBinding"].as_str().unwrap();
        assert_eq!(binding,"fixed-install");
        // Scoped hunk action reads the actual staged/working diff, pins identity,
        // and sends only the native selected patch to the host.
        let mut edit=json!({"operation":"edit_preview","project":repo,"runtimeId":"app:linux:fixture","repositoryId":id,
            "expectedBinding":binding,"expectedHead":head,"path":"tracked","editMode":"working"});
        let preview=ok(http.post(&endpoint).json(&edit).send().await.unwrap()).await;
        assert!(preview["diff"].as_str().unwrap().contains("+unstaged"));
        assert!(!preview["diff"].as_str().unwrap().contains("+staged"));
        edit["operation"]=json!("edit_apply");edit["editAction"]=json!("stage");edit["hunkIndex"]=json!(0);
        edit["expectedDiff"]=preview["fingerprint"].clone();
        edit["expectedBinding"]=json!("old-install");
        assert_ne!(http.post(&endpoint).json(&edit).send().await.unwrap().status().as_u16(),200);
        edit["expectedBinding"]=json!(binding);
        edit["expectedHead"]=json!("0000000000000000000000000000000000000000");
        assert_eq!(http.post(&endpoint).json(&edit).send().await.unwrap().status().as_u16(),409);
        edit["expectedHead"]=json!(head);
        edit["expectedDiff"]=json!("old diff");
        assert_eq!(http.post(&endpoint).json(&edit).send().await.unwrap().status().as_u16(),409);
        edit["expectedDiff"]=preview["fingerprint"].clone();
        ok(http.post(&endpoint).json(&edit).send().await.unwrap()).await;
        assert_eq!(http.post(&endpoint).json(&edit).send().await.unwrap().status().as_u16(),409);
        assert_eq!(std::fs::read_to_string(repo.join("tracked")).unwrap(),"base\nstaged\nunstaged\n");
        let mut discard=json!({"operation":"discard","project":repo,"runtimeId":"app:linux:fixture","repositoryId":id,
            "expectedBinding":binding,"expectedHead":head,"path":"nested/file with spaces","expectedStaged":false,"expectedUntracked":true});
        discard["expectedBinding"]=json!("old-install");
        assert_ne!(http.post(&endpoint).json(&discard).send().await.unwrap().status().as_u16(),200);
        assert!(repo.join("nested/file with spaces").is_file());
        discard["expectedBinding"]=json!(binding);discard["expectedStaged"]=json!(true);
        assert_eq!(http.post(&endpoint).json(&discard).send().await.unwrap().status().as_u16(),409);
        assert!(repo.join("nested/file with spaces").is_file());
        discard["expectedStaged"]=json!(false);
        ok(http.post(&endpoint).json(&discard).send().await.unwrap()).await;
        assert!(!repo.join("nested/file with spaces").exists());
        discard["path"]=json!("replace-file");
        assert_eq!(http.post(&endpoint).json(&discard).send().await.unwrap().status().as_u16(),409);
        assert_eq!(std::fs::read_to_string(repo.join("replace-file/must-survive")).unwrap(),"keep");
        discard["path"]=json!("tracked");discard["expectedStaged"]=json!(true);discard["expectedUntracked"]=json!(false);
        ok(http.post(&endpoint).json(&discard).send().await.unwrap()).await;
        assert_eq!(std::fs::read_to_string(repo.join("tracked")).unwrap(),"base\n");
        // Explicit commit retains the native hook; no configured remote is necessary when push=false.
        let hook=repo.join(".git/hooks/pre-commit");
        std::fs::write(&hook,b"#!/bin/sh\nprintf hook > .git/agent-hook-was-run\n").unwrap();
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&hook,std::fs::Permissions::from_mode(0o700)).unwrap();
        std::fs::write(repo.join("commit-file"),"first").unwrap();
        let mut commit=json!({"operation":"commit","project":repo,"runtimeId":"app:linux:fixture","repositoryId":id,
            "expectedBinding":binding,"expectedHead":head,"message":"Explicit local commit","push":false});
        let committed=ok(http.post(&endpoint).json(&commit).send().await.unwrap()).await;
        assert_eq!(committed["pushed"],false);assert!(repo.join(".git/agent-hook-was-run").is_file());
        let first=committed["commit"].as_str().unwrap();
        assert_ne!(first,head);
        // An explicit push uses only a synthetic local bare fixture, never a network remote.
        let bare=temp.path().join("remote-fixture.git");
        let created=std::process::Command::new("git").args(["init","--bare","-q"]).arg(&bare).output().unwrap();assert!(created.status.success());
        run(&["remote","add","origin",bare.to_str().unwrap()]);
        run(&["config","push.default","simple"]);run(&["config","push.autoSetupRemote","false"]);
        std::fs::write(repo.join("commit-file"),"second").unwrap();
        commit["expectedHead"]=json!(first);commit["message"]=json!("Explicit fixture push");commit["push"]=json!(true);
        let pushed=ok(http.post(&endpoint).json(&commit).send().await.unwrap()).await;
        assert_eq!(pushed["pushed"],true);
        let remote=std::process::Command::new("git").arg("--git-dir").arg(&bare).args(["rev-list","--all"]).output().unwrap();
        assert!(remote.status.success());assert!(String::from_utf8(remote.stdout).unwrap().lines().any(|oid|oid==pushed["commit"].as_str().unwrap()));
        // Replaying an old snapshot cannot stage or create another commit.
        assert_eq!(http.post(&endpoint).json(&commit).send().await.unwrap().status().as_u16(),409);
        worker.abort();server.abort();
    }
}

/// Comparison orchestration consumes the same native registry, not a second
/// Git implementation. Each creation carries the caller's confirmed base.
pub(super) async fn comparison_create(runtime: &SessionRuntime, root: Option<PathBuf>,
    ctx: &DriverContext, project: &str, repository_id: &str, base: &str, branch: &str)
    -> Result<String, DriverError> {
    let s=StateData{runtime:runtime.clone(),root,binding:Default::default()};
    let request:Request=serde_json::from_value(json!({"operation":"create","project":project,
        "repositoryId":repository_id,"expectedHead":base,"branch":branch}))
        .map_err(|_|DriverError::internal("Invalid comparison worktree intent"))?;
    let receipt=operation(&s,ctx,request).await?;
    receipt["worktree"]["path"].as_str().map(str::to_owned)
        .ok_or_else(||DriverError::internal("Worktree creation receipt unavailable"))
}

#[derive(Debug, Clone)]
pub(super) struct ComparisonWorktree {
    pub path:String, pub repository_id:String, pub head:String, pub worktree_id:String,
    pub branch:String, pub common:String, pub binding:Option<String>,
    pub tracked_fingerprint:String,pub untracked_names_fingerprint:String,pub untracked_count:usize,
}
/// Caller holds the runtime workspace gate. Every observation re-probes Git
/// and verifies both the registered identity and the original commit ancestry.
pub(super) async fn comparison_observe(runtime:&SessionRuntime, root:Option<PathBuf>,
    ctx:&DriverContext, path:&str, repo:&str, branch:&str, base:&str, initial:bool)
    -> Result<ComparisonWorktree, DriverError> {
    let s=StateData{runtime:runtime.clone(),root,binding:Default::default()};
    let (actual,common,head,rows)=s.probe(ctx,path).await?;
    let row=rows.iter().find(|w|w.is_current).filter(|w|!w.is_main&&!w.detached&&!w.prunable)
        .ok_or_else(||DriverError::conflict("Comparison needs an independent, registered worktree"))?;
    if actual!=path || row.repository_id!=repo || row.branch!=branch || !oid(&head) {
        return Err(DriverError::conflict("Comparison worktree identity changed"));
    }
    if initial {
        if head!=base || !s.read(ctx,path,"status",json!({})).await?.is_empty() {
            return Err(DriverError::conflict("Comparison must start from clean worktrees at the same base"));
        }
    } else {
        let(ok,_)=s.git(ctx,path,"ancestor",json!({"base":base})).await?;
        if !ok{return Err(DriverError::conflict("Comparison worktree no longer descends from its base"));}
    }
    let tracked=s.read(ctx,path,"comparison_tracked",json!({})).await?;
    let index=s.read(ctx,path,"comparison_index",json!({})).await?;
    let untracked=s.read(ctx,path,"comparison_untracked",json!({})).await?;
    verify_head(&s,ctx,path,&head).await?;
    let binding=s.binding.lock().unwrap_or_else(|e|e.into_inner()).clone();
    Ok(ComparisonWorktree{path:actual,repository_id:row.repository_id.clone(),head:head.clone(),
        worktree_id:row.worktree_id.clone(),branch:row.branch.clone(),common,binding,
        tracked_fingerprint:hash(&[&head,&tracked,&index]),untracked_names_fingerprint:hash(&[&untracked]),untracked_count:untracked.split('\0').filter(|p|!p.is_empty()).count()})
}
