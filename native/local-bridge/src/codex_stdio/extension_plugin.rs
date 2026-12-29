//! Project-local Codex plugin registration. Trust and materialization are
//! observed from the actual native service, never set or simulated here.
use super::*;
use crate::services::skills_catalog::{WorkspacePlugin,stage_workspace_plugin,publish_workspace_marketplace,enable_workspace_plugin,workspace_plugin_source_current};

fn project_layer<'a>(reply:&'a Value,plan:&WorkspacePlugin)->Result<&'a Value,&'static str>{
    if reply["success"]!=true{return Err("Native project trust could not be confirmed")}
    let layers=reply["result"]["layers"].as_array().ok_or("Native project layers unavailable")?;
    let path=std::path::Path::new(&plan.cwd).join(".codex");
    let mut matching=layers.iter().filter(|layer|layer["name"]["type"]=="project" &&
        layer["name"]["dotCodexFolder"].as_str().is_some_and(|value|std::path::Path::new(value)==path));
    let layer=matching.next().ok_or("Native project layer unavailable; plugin remains staged")?;
    if matching.next().is_some()||!layer["disabledReason"].is_null(){return Err("Native project is untrusted or unavailable; plugin remains staged")}
    // A same-name configured plugin in another layer can share the native
    // profile cache. Do not turn a repo-only addition into a global edit.
    if layers.iter().any(|other|!std::ptr::eq(other,layer)&&other["config"]["plugins"].get(plan.id.as_str()).is_some()){
        return Err("Plugin identity is configured in another native scope; project activation not attempted")
    }
    Ok(layer)
}
#[cfg(test)]
fn trusted_project(reply:&Value,plan:&WorkspacePlugin)->Result<(),&'static str>{project_layer(reply,plan).map(|_|())}

fn exact_native_plugin<'a>(reply:&'a Value,plan:&WorkspacePlugin)->Option<&'a Value>{
    if reply["success"]!=true{return None}
    let source=std::path::Path::new(&plan.cwd).join(&plan.source_path);
    let mut matches=Vec::new();
    for market in reply["result"]["marketplaces"].as_array()?{
        for plugin in market["plugins"].as_array().into_iter().flatten(){
            if plugin["id"].as_str()==Some(plan.id.as_str()){
                matches.push((market,plugin));
            }
        }
    }
    let [(market,plugin)]=matches.as_slice() else{return None};
    (market["path"].as_str()==Some(plan.marketplace_path.as_str())&&plugin["name"].as_str()==Some(plan.name.as_str())&&
        plugin["source"]["type"]=="local"&&plugin["source"]["path"].as_str().is_some_and(|path|std::path::Path::new(path)==source))
        .then_some(*plugin)
}

fn refresh_observable(candidate:&Value,version:Option<&str>)->bool{
    candidate["installed"]==false ||
        (candidate["installed"]==true && candidate["localVersion"].as_str().zip(version).is_some_and(|(old,new)|old!=new))
}

fn installed_native_plugin<'a>(reply:&'a Value,plan:&WorkspacePlugin)->Option<&'a Value>{
    let plugin=exact_native_plugin(reply,plan)?;
    if plugin["installed"]!=true||plugin["enabled"]!=true{return None}
    if let Some(version)=plan.version.as_deref(){
        if plugin["localVersion"].as_str()!=Some(version){return None}
    }
    Some(plugin)
}

fn staged(plan:&WorkspacePlugin,reason:&str,trust:bool,registered:bool,enabled:bool)->Value{
    json!({"success":false,"stageConfirmed":true,"marketplaceRegistered":registered,"projectTrustConfirmed":trust,"projectConfigEnabled":enabled,
        "nativeInventoryConfirmed":false,"availability":if enabled{"project-enabled-unconfirmed"}else{"staged"},
        "plugin":plan.receipt(),"reason":reason})
}

impl Codex {
    pub(super) async fn install_workspace_plugin(&self,target:&Target,thread:&str,args:&Value,
        lease:&tokio::sync::watch::Receiver<()>,stopped:&tokio::sync::watch::Receiver<bool>)->Option<Value>{
        let source=match args.as_object().filter(|m|m.keys().all(|k|matches!(k.as_str(),"action"|"sourcePath")))
            .and_then(|m|m.get("sourcePath")).and_then(Value::as_str).filter(|path|!path.is_empty()){
            Some(path)=>path.to_owned(),None=>return Some(json!({"success":false,"error":"Choose a relative self-authored native plugin directory"}))
        };
        let host=self.phone.get()?;
        let projects=crate::bootstrap::android()?.projects_dir();
        let make_guard=||{
            let native=self.clone();let target=target.clone();let owners=host.owners.clone();
            let owner=thread.to_owned();let lease=lease.clone();let stopped=stopped.clone();
            move|| !*stopped.borrow() && lease.has_changed().is_ok_and(|changed|!changed)
                && native.phone_session_owned(&owner)&&target.is_current(&owners)
        };
        let cwd=target.cwd.clone();let paths=projects.clone();let guard=make_guard();
        let work=host.broker.work_admission().acquire()?;
        let plan=match tokio::task::spawn_blocking(move||{
            let _work=work;stage_workspace_plugin(&paths,&cwd,&source,guard)
        }).await.ok()?{
            Ok(plan)=>plan,Err(error)=>return Some(json!({"success":false,"error":error.to_string()}))
        };
        if !make_guard()(){return None}
        let config=self.call("config/read",json!({"cwd":target.cwd,"includeLayers":true}),Duration::from_secs(20)).await;
        let layer=match project_layer(&config,&plan){Ok(layer)=>layer,Err(reason)=>return Some(staged(&plan,reason,false,false,false))};
        let existing_project_key=layer["config"]["plugins"].get(plan.id.as_str()).is_some();
        if !make_guard()(){return None}
        let paths=projects.clone();let guard=make_guard();let work=host.broker.work_admission().acquire()?;
        let (plan,registered)=tokio::task::spawn_blocking(move||{
            let _work=work;let registered=publish_workspace_marketplace(&paths,&plan,true,guard);(plan,registered)
        }).await.ok()?;
        if let Err(error)=registered{return Some(staged(&plan,&error.to_string(),true,false,false))}
        if !make_guard()(){return None}
        let catalog=self.call("plugin/list",json!({"cwds":[target.cwd],"marketplaceKinds":["local"],"forceRefetch":false}),Duration::from_secs(20)).await;
        let Some(candidate)=exact_native_plugin(&catalog,&plan)else{
            return Some(staged(&plan,"Native workspace marketplace/plugin identity not confirmed; inspect existing native plugin settings",true,true,false))
        };
        // A pre-existing cache ID without this project's declared owner may belong to another repo.
        let refresh_observable=refresh_observable(candidate,plan.version.as_deref());
        if candidate["installed"]==true && !existing_project_key {
            return Some(staged(&plan,"Existing native cache identity has no confirmed project owner; plugin remains staged",true,true,false))
        }
        if !make_guard()(){return None}
        let config=self.call("config/read",json!({"cwd":target.cwd,"includeLayers":true}),Duration::from_secs(20)).await;
        if let Err(reason)=project_layer(&config,&plan){return Some(staged(&plan,reason,false,true,false))}
        if !make_guard()(){return None}
        let paths=projects.clone();let guard=make_guard();let work=host.broker.work_admission().acquire()?;
        let (plan,enabled)=tokio::task::spawn_blocking(move||{
            let _work=work;let enabled=enable_workspace_plugin(&paths,&plan,true,guard);(plan,enabled)
        }).await.ok()?;
        if let Err(error)=enabled{return Some(staged(&plan,&error.to_string(),true,true,false))}
        if !make_guard()(){return None}
        // Native trust may change concurrently. Reconfirm it before allowing
        // the native service to refresh this repo-configured extension.
        let config=self.call("config/read",json!({"cwd":target.cwd,"includeLayers":true}),Duration::from_secs(20)).await;
        let layer=match project_layer(&config,&plan){Ok(layer)=>layer,Err(reason)=>return Some(staged(&plan,reason,false,true,true))};
        if layer["config"]["plugins"][plan.id.as_str()]["enabled"]!=true{
            return Some(staged(&plan,"Native project config did not confirm the selected plugin enabled",true,true,true))
        }
        if !make_guard()(){return None}
        let refreshed=self.call("plugin/list",json!({"cwds":[target.cwd],"marketplaceKinds":["local"],"forceRefetch":true}),Duration::from_secs(30)).await;
        if exact_native_plugin(&refreshed,&plan).is_none(){return Some(staged(&plan,"Native plugin refresh unconfirmed; inspect before retrying",true,true,true))}
        let installed=self.call("plugin/installed",json!({"cwds":[target.cwd]}),Duration::from_secs(20)).await;
        let Some(native)=installed_native_plugin(&installed,&plan) else{
            return Some(staged(&plan,"Project configuration enabled; native installed/enabled version not yet confirmed. Inspect before retrying.",true,true,true))
        };
        let native_version=native["localVersion"].clone();
        let paths=projects.clone();let guard=make_guard();let work=host.broker.work_admission().acquire()?;
        let (plan,source_current)=tokio::task::spawn_blocking(move||{
            let _work=work;let current=guard()&&workspace_plugin_source_current(&paths,&plan).unwrap_or(false);(plan,current)
        }).await.ok()?;
        let mut plugin=plan.receipt();plugin["installed"]=json!(true);plugin["enabled"]=json!(true);plugin["localVersion"]=native_version;
        let confirmed=refresh_observable&&source_current;
        let mut result=json!({"success":confirmed,"stageConfirmed":true,"marketplaceRegistered":true,"projectTrustConfirmed":true,"projectConfigEnabled":true,
            "nativeInventoryConfirmed":true,"nativeRefreshConfirmed":confirmed,
            "availability":if confirmed{"native-installed"}else{"native-installed-source-unconfirmed"},
            "currentTurnActivation":"not-confirmed","plugin":plugin});
        if !confirmed{
            result["reason"]=json!(if !source_current{"Plugin source changed during native materialization; inspect before retrying."}
                else{"Native cache already has this manifest version; increment the manifest version for changed plugin source."});
        }
        Some(result)
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    fn fixture()->(tempfile::TempDir,WorkspacePlugin){
        let dir=tempfile::tempdir().unwrap();let projects=dir.path().join("projects");
        let repo=projects.join("one");std::fs::create_dir_all(repo.join("sample/.codex-plugin")).unwrap();
        std::fs::write(repo.join("sample/.codex-plugin/plugin.json"),r#"{"name":"sample","version":"1.0.0"}"#).unwrap();
        let plan=stage_workspace_plugin(&projects,"/opt/agclio/projects/one","sample",||true).unwrap();
        (dir,plan)
    }
    #[test]
    fn exact_native_project_trust_does_not_infer_trust_or_global_scope(){
        let (_dir,plan)=fixture();let cwd=&plan.cwd;
        let trusted=json!({"success":true,"result":{"layers":[{"name":{"type":"project","dotCodexFolder":format!("{cwd}/.codex")},"config":{}}]}});
        assert!(trusted_project(&trusted,&plan).is_ok());
        let mut denied=trusted.clone();denied["result"]["layers"][0]["disabledReason"]=json!("untrusted");
        assert!(trusted_project(&denied,&plan).is_err());
        let mut mismatched=trusted.clone();mismatched["result"]["layers"][0]["name"]["dotCodexFolder"]=json!("/other/.codex");
        assert!(trusted_project(&mismatched,&plan).is_err());
        let mut conflict=trusted;
        conflict["result"]["layers"].as_array_mut().unwrap().push(json!({"name":{"type":"user"},"config":{"plugins":{(plan.id.clone()):{"enabled":true}}}}));
        assert!(trusted_project(&conflict,&plan).is_err());
    }
    #[test]
    fn prior_same_version_is_not_a_new_source_refresh(){
        let previous=json!({"installed":true,"localVersion":"1.0.0"});
        assert!(!refresh_observable(&previous,Some("1.0.0")));
        assert!(refresh_observable(&previous,Some("2.0.0")));
        assert!(!refresh_observable(&previous,None));
        assert!(refresh_observable(&json!({"installed":false}),Some("1.0.0")));
    }
    #[test]
    fn installed_receipt_requires_same_source_identity_version_and_enabled(){
        let (_dir,plan)=fixture();let source=format!("{}/{}",plan.cwd,plan.source_path);
        let mut reply=json!({"success":true,"result":{"marketplaces":[{"path":plan.marketplace_path,"plugins":[{"id":plan.id,"name":plan.name,"source":{"type":"local","path":source},"installed":true,"enabled":true,"localVersion":"1.0.0"}]}]}});
        assert!(installed_native_plugin(&reply,&plan).is_some());
        reply["result"]["marketplaces"][0]["plugins"][0]["localVersion"]=json!("0.9.0");
        assert!(installed_native_plugin(&reply,&plan).is_none());
        reply["result"]["marketplaces"][0]["plugins"][0]["localVersion"]=json!("1.0.0");
        reply["result"]["marketplaces"][0]["plugins"][0]["enabled"]=json!(false);
        assert!(installed_native_plugin(&reply,&plan).is_none());
    }
}
