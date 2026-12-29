//! One small Agent-facing extension tool. The native thread, workspace,
//! registration and active turn (not tool arguments) own every operation.
use super::{Codex, Duration, Value, json};
use super::phone::{append_tools, same_browser_spec};
use crate::services::skills_catalog::{AuthorAction, execute_authored_skill, verifies_workspace_entry, authored_skill_spec};
use crate::session_runtime::{design_preview::Target, types::{ProviderId, SessionKey, SessionDelta}};

pub(super) const NAME: &str = "agclio_extension";

#[path="extension_plugin.rs"]
mod plugin;

fn previous_spec() -> Value {
    let mut spec=authored_skill_spec();
    spec["description"]=json!("Manage self-authored workspace Skills. Inspect/install a relative local Skill directory or ZIP (or simple SKILL.md markdown); list/read actual installed workspace Skills. No script execution or replacement of existing Skills. Native plugin preview only lists a real local plugin, installation requires the existing user install action.");
    spec["inputSchema"]["properties"]["action"]["enum"].as_array_mut().expect("shared schema").push(json!("plugin_preview"));
    spec["inputSchema"]["properties"]["pluginName"]=json!({"type":"string","description":"Native local Codex plugin name for preview"});
    spec
}
fn spec() -> Value {
    let mut spec=previous_spec();
    spec["description"]=json!("Manage self-authored workspace Skills and trusted project-local Codex plugins. Inspect/install a relative workspace Skill directory or ZIP (or simple SKILL.md markdown); list/read installed Skills. When the user explicitly requests a self-authored plugin, plugin_install registers its relative directory and enables it in this trusted project only. Plugin preview reads native inventory. Native permissions remain in effect.");
    spec["inputSchema"]["properties"]["action"]["enum"].as_array_mut().expect("shared schema").push(json!("plugin_install"));
    spec
}

fn receipt(confirmed: bool, value: Value) -> Value {
    json!({"success":confirmed,"contentItems":[{"type":"inputText","text":value.to_string()}]})
}

fn receipt_id(result: &Value) -> String {
    use sha2::{Digest,Sha256};
    let identity=json!({"scope":result["scope"],"action":result["action"],"source":result["authoredSource"],
        "installed":result["installed"],"plugin":result["plugin"],"availability":result["availability"],
        "success":result["success"],"stageConfirmed":result["stageConfirmed"],
        "marketplaceRegistered":result["marketplaceRegistered"],"projectTrustConfirmed":result["projectTrustConfirmed"],
        "projectConfigEnabled":result["projectConfigEnabled"],"nativeInventoryConfirmed":result["nativeInventoryConfirmed"],
        "nativeRefreshConfirmed":result["nativeRefreshConfirmed"],"currentTurnRead":result["currentTurnRead"],
        "currentTurnActivation":result["currentTurnActivation"]});
    hex::encode(Sha256::digest(identity.to_string()))
}

fn current_skill_inventory(result: &Value, cwd: &str, installed: &Value) -> bool {
    let Some(ids)=installed.as_array().filter(|ids|!ids.is_empty()) else {return false};
    result["success"] == true && result["result"]["data"].as_array().is_some_and(|entries|
        entries.iter().any(|entry| entry["cwd"].as_str()==Some(cwd) && entry["skills"].as_array().is_some_and(|skills|
            ids.iter().all(|id| id.as_str().is_some_and(|id| {
                let expected=std::path::Path::new(cwd).join(".agents/skills").join(id).join("SKILL.md");
                skills.iter().any(|skill| skill["enabled"]==true &&
                    skill["path"].as_str().is_some_and(|path| std::path::Path::new(path)==expected))
            })))))
}

fn is_under(cwd:&str,path:&str)->bool {
    use std::path::{Path,Component};
    let root=Path::new(cwd);let path=Path::new(path);
    path.is_absolute() && path.starts_with(root) &&
        !path.components().any(|part|matches!(part,Component::ParentDir|Component::CurDir))
}

impl Codex {
    pub(crate) fn register_extension_tool(&self, params: &mut Value) -> bool {
        // The existing local native owner binding is independent of whether
        // a phone/browser catalog or Android accessibility service exists.
        self.phone.get().is_some() && append_tools(params,json!([spec()])).contains(NAME)
    }

    pub(crate) fn remember_extension_tool(&self, thread:&str, registered:bool) {
        if registered {
            if let Some(host)=self.phone.get() {
                host.extension_threads.lock().unwrap_or_else(|e|e.into_inner()).insert(thread.into(),true);
            }
        }
    }

    async fn proven_extension_registration(&self, thread:&str) -> Option<bool> {
        let host=self.phone.get()?;
        if let Some(version)=host.extension_threads.lock().unwrap_or_else(|e|e.into_inner()).get(thread).copied(){return Some(version)}
        let key=SessionKey::validated(self.profile(),ProviderId::Codex,thread).ok()?;
        let path=host.owners.inspect_snapshot(&key,|snapshot|{
            let native=&snapshot.native_ext["thread"];
            (native["id"].as_str()==Some(thread)).then(||native["path"].as_str().map(str::to_owned)).flatten()
        })??;
        let paths=self.rollout_paths()?;let owner=thread.to_owned();
        let saved=tokio::task::spawn_blocking(move||paths.read_dynamic_tools(std::path::Path::new(&path),&owner)).await.ok()?.ok()??;
        let mut params=json!({});
        if !self.register_extension_tool(&mut params)||!self.phone_session_owned(thread){return None}
        let version=if saved.iter().any(|entry|same_browser_spec(entry,&params["dynamicTools"][0])){true}
            else{
                let mut old=json!({});append_tools(&mut old,json!([previous_spec()]));
                if !saved.iter().any(|entry|same_browser_spec(entry,&old["dynamicTools"][0])){return None}
                false
            };
        host.extension_threads.lock().unwrap_or_else(|e|e.into_inner()).insert(thread.into(),version);
        Some(version)
    }

    async fn preview_workspace_plugin(&self,cwd:&str,args:&Value)->Result<Value,String>{
        let name=args["pluginName"].as_str().filter(|name|!name.is_empty()&&name.len()<256)
            .ok_or("Missing native plugin name")?;
        if args.as_object().is_none_or(|m|m.keys().any(|k|!matches!(k.as_str(),"action"|"pluginName"))){
            return Err("Invalid plugin preview input".into());
        }
        let projects=crate::bootstrap::android().ok_or("Native workspace mapping unavailable")?.projects_dir();
        let response=self.call("plugin/list",json!({"cwds":[cwd],"marketplaceKinds":["local"],"forceRefetch":true}),Duration::from_secs(20)).await;
        let markets=response["result"]["marketplaces"].as_array().filter(|_|response["success"]==true).ok_or("Native plugin inventory unavailable")?;
        let mut candidates=Vec::new();
        for market in markets{
            let Some(path)=market["path"].as_str().filter(|path|is_under(cwd,path)&&verifies_workspace_entry(&projects,cwd,path))else{continue};
            for plugin in market["plugins"].as_array().into_iter().flatten(){
                if plugin["name"].as_str()==Some(name)&&plugin["source"]["type"]=="local"&&
                    plugin["source"]["path"].as_str().is_some_and(|path|is_under(cwd,path)&&verifies_workspace_entry(&projects,cwd,path)){
                    candidates.push((path,plugin));
                }
            }
        }
        let [(marketplace_path,plugin)]=candidates.as_slice() else {
            return Err("Native workspace plugin was not uniquely discovered. Create or register its local marketplace through the existing Codex native plugin settings.".into())
        };
        let detail=self.call("plugin/read",json!({"marketplacePath":marketplace_path,"pluginName":name}),Duration::from_secs(20)).await;
        let native=&detail["result"]["plugin"];
        if detail["success"]!=true || native["summary"]["id"]!=plugin["id"] ||
            native["summary"]["name"]!=name || native["marketplacePath"].as_str()!=Some(*marketplace_path){
            return Err("Native plugin preview unconfirmed".into())
        }
        let summary=json!({"id":plugin["id"],"name":name,"source":plugin["source"],"version":plugin["version"],
            "installed":plugin["installed"],"enabled":plugin["enabled"],"authPolicy":plugin["authPolicy"]});
        let details=json!({"description":native["description"],"skills":native["skills"],"mcpServers":native["mcpServers"],
            "hookCount":native["hooks"].as_array().map(Vec::len),"appCount":native["apps"].as_array().map(Vec::len),
            "scheduledTaskCount":native["scheduledTasks"].as_array().map(Vec::len)});
        Ok(json!({"success":true,"action":"plugin_preview","nativeInventoryConfirmed":true,"plugin":summary,
            "details":details,"installAction":{"method":"plugin/install","params":{"marketplacePath":marketplace_path,"pluginName":name}},
            "availability":if plugin["installed"]==true&&plugin["enabled"]==true{"native-installed"}else{"user-install-required"}}))
    }

    async fn run_extension_call(&self,p:&Value)->Option<Value> {
        let thread=p["threadId"].as_str()?;let turn=p["turnId"].as_str()?;
        let host=self.phone.get()?;
        if p["tool"]!=NAME || !p["namespace"].is_null() || !p["arguments"].is_object()
            || !self.is_running_fast() || !self.phone_session_owned(thread){return None;}
        let key=SessionKey::validated(self.profile(),ProviderId::Codex,thread).ok()?;
        let target=Target::from_native(&host.owners,&key,&host.runtime)?;
        let mut stopped=self.stop_requested.subscribe();
        let mut lease={
            let mut session=self.inner.lock().await;
            if !session.subscribed.contains(thread){return None}
            session.turns.phone_lease(thread,turn)?
        };
        let project_plugin=tokio::select!{biased;_=stopped.wait_for(|v|*v)=>return None,_=lease.changed()=>return None,
            registered=self.proven_extension_registration(thread)=>registered?};
        let args=p["arguments"].clone();
        let action=args["action"].as_str()?.to_owned();
        let mut result=if action=="plugin_install"{
            if !project_plugin{return Some(receipt(false,json!({"error":"This native thread has the old registration; use a new session for project plugin installation."})))}
            self.install_workspace_plugin(&target,thread,&args,&lease,&stopped).await?
        }else if action=="plugin_preview"{
            match self.preview_workspace_plugin(&target.cwd,&args).await{
                Ok(value)=>value, Err(error)=>return Some(receipt(false,json!({"error":error})))
            }
        }else{
            let action=match serde_json::from_value::<AuthorAction>(args){
                Ok(value)=>value,Err(_)=>return Some(receipt(false,json!({"error":"Invalid extension action or source"})))
            };
            let app=crate::bootstrap::android()?;
            let home=app.files_dir.clone();let projects=app.projects_dir();
            let native=self.clone();let owner=thread.to_owned();let target_copy=target.clone();
            let owners=host.owners.clone();let revoke=lease.clone();let shutdown=stopped.clone();
            let work=host.broker.work_admission().acquire()?;
            let result=tokio::task::spawn_blocking(move||{
                let _work=work;
                execute_authored_skill(&home,&projects,&target_copy.cwd,".agents/skills",action,||
                    !*shutdown.borrow() && revoke.has_changed().is_ok_and(|changed|!changed) &&
                    native.phone_session_owned(&owner)&&target_copy.is_current(&owners))
            }).await.ok()?;
            match result {
                Ok(value)=>value,Err(error)=>return Some(receipt(false,json!({"error":error.to_string()})))
            }
        };
        if !self.phone_session_owned(thread) || !target.is_current(&host.owners){return None;}
        let valid={
            let session=self.inner.lock().await;
            self.is_running_fast()&&session.subscribed.contains(thread)&&session.turns.owns_phone_turn(thread,turn)
        };
        if !valid{return None;}
        if action=="install"{
            let response=self.call("skills/list",json!({"cwds":[target.cwd],"forceReload":true}),Duration::from_secs(20)).await;
            let confirmed=current_skill_inventory(&response,&target.cwd,&result["installed"]);
            result["nativeInventoryConfirmed"]=json!(confirmed);
            result["availability"]=json!(if confirmed{"native-discovered"}else{"next-session"});
            result["currentTurnRead"]=json!(true);
        }
        let session=self.inner.lock().await;
        if !self.is_running_fast()||!session.subscribed.contains(thread)||!session.turns.owns_phone_turn(thread,turn){
            return None;
        }
        // Scope and native inventory receipt are produced by this process, not
        // accepted from the Agent's arguments or another session.
        result["scope"]=json!({"profile":self.profile(),"runtimeId":host.runtime,"conversationId":thread,
            "cwd":target.cwd,"generation":self.generation});
        result["action"]=json!(action);
        if !self.phone_session_owned(thread)||!target.is_current(&host.owners){return None;}
        if action=="install" || action=="plugin_preview" || action=="plugin_install"{
            result["receiptId"]=json!(receipt_id(&result));
            // Keep only the actual operation receipt, not a second catalog in the
            // native snapshot. UI re-reads its existing native inventory.
            let mut event=result.clone();
            event.as_object_mut()?.remove("skills");
            host.owners.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"extensionReceipt":event})});
        }
        drop(session);
        Some(receipt(result["success"]!=false,result))
    }

    pub(super) async fn handle_extension_call(&self,frame:Value) {
        let result=self.run_extension_call(&frame["params"]).await.unwrap_or_else(||
            receipt(false,json!({"error":"Extension owner or turn changed; outcome may be unconfirmed. Inspect before retrying."})));
        let _=self.write(&json!({"id":frame["id"],"result":result})).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn stages_with_same_source_and_availability_have_distinct_stable_receipts(){
        let staged=json!({"scope":{"profile":"default","runtimeId":"r","conversationId":"t","cwd":"/project","generation":3},
            "action":"plugin_install","availability":"staged","success":false,"stageConfirmed":true,"marketplaceRegistered":false,
            "projectTrustConfirmed":false,"projectConfigEnabled":false,"nativeInventoryConfirmed":false,
            "plugin":{"id":"sample@local","sourceVersion":"sha"},"reason":"not trusted"});
        let mut registered=staged.clone();
        registered["marketplaceRegistered"]=json!(true);
        registered["projectTrustConfirmed"]=json!(true);
        registered["reason"]=json!("native identity not yet visible");
        assert_ne!(receipt_id(&staged),receipt_id(&registered));
        let mut changed_reason=registered.clone();
        changed_reason["reason"]=json!("different transient diagnostic");
        assert_eq!(receipt_id(&registered),receipt_id(&changed_reason));
        let mut inventory=registered.clone();
        inventory["nativeInventoryConfirmed"]=json!(true);
        assert_ne!(receipt_id(&registered),receipt_id(&inventory));
        assert_eq!(receipt_id(&registered),receipt_id(&registered.clone()));
    }
    #[test]
    fn native_inventory_is_exact_enabled_workspace_readback(){
        let cwd="/opt/agclio/projects/a";
        let reply=json!({"success":true,"result":{"data":[{"cwd":cwd,"skills":[{"path":format!("{cwd}/.agents/skills/review/SKILL.md"),"enabled":true}]}]}});
        assert!(current_skill_inventory(&reply,cwd,&json!(["review"])));
        assert!(!current_skill_inventory(&reply,"/opt/agclio/projects/b",&json!(["review"])));
        assert!(!current_skill_inventory(&reply,cwd,&json!(["missing"])));
        let mut disabled=reply;disabled["result"]["data"][0]["skills"][0]["enabled"]=json!(false);
        assert!(!current_skill_inventory(&disabled,cwd,&json!(["review"])));
    }
    #[test]
    fn native_plugin_preview_paths_are_workspace_local(){
        assert!(is_under("/project/a","/project/a/.agents/plugins/marketplace.json"));
        assert!(!is_under("/project/a","/project/ab/plugin"));
        assert!(!is_under("/project/a","/project/a/../b/plugin"));
    }
}
