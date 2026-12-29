//! One short native naming request for a freshly created conversation whose
//! provider does not already generate a title. Native titles and manual names
//! stay authoritative; this never starts or appends a normal chat turn.
use super::{SessionRuntime, driver::{DriverContext,ProviderDriver}, store::SessionStore,
    sync::native_title_description, types::{SessionDelta,SessionKey,SessionSnapshot}};
use serde_json::{Value,json};
use std::{sync::Arc,time::Duration};

pub(super) fn actual_title(snapshot:&SessionSnapshot)->Option<&str> {
    [snapshot.canonical_meta.title.as_deref(), snapshot.native_ext["title"].as_str(),
        snapshot.native_ext["sessionInfo"]["title"].as_str(),snapshot.native_ext["thread"]["name"].as_str()]
        .into_iter().flatten().map(str::trim).find(|t|!t.is_empty())
}

fn is_new(snapshot:&SessionSnapshot)->bool {
    snapshot.native_ext["automaticTitle"]["state"]=="new" && actual_title(snapshot).is_none()
}

fn unclaimed(snapshot:&SessionSnapshot)->bool {
    snapshot.native_ext["automaticTitle"]["state"]=="attempted" && actual_title(snapshot).is_none()
}

pub(super) fn arm_creation(runtime:&SessionRuntime,driver:&dyn ProviderDriver,snapshot:SessionSnapshot)->SessionSnapshot {
    if !driver.supports_automatic_title() || !snapshot.messages.is_empty() || actual_title(&snapshot).is_some() {
        return snapshot;
    }
    let key=&snapshot.key;
    let _=runtime.store.apply_delta_if(key,SessionDelta::NativeExtPatched{
        patch:json!({"automaticTitle":{"state":"new"}})
    },|current| current.is_some_and(|s|s.native_ext["automaticTitle"].is_null() && s.messages.is_empty() && actual_title(s).is_none()));
    runtime.store.snapshot(key).unwrap_or(snapshot)
}

/// Original user input before memory, tool, or attachment expansion; not an old title.
pub(super) fn description_for_new_session(store:&SessionStore,key:&SessionKey,input:&Value)->Option<String> {
    let eligible=store.inspect_snapshot(key,|s|is_new(s) && !s.messages.iter().any(|m|m.role=="user"&&!m.text.trim().is_empty()))==Some(true);
    if !eligible {return None;}
    native_title_description(input.as_str().or_else(||input["text"].as_str())?)
}

fn reserve(store:&SessionStore,key:&SessionKey)->bool {
    store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"automaticTitle":{"state":"attempted"}})},
        |current|current.is_some_and(is_new)).is_some()
}

/// Called after a genuine accepted first send. The persisted attempt is
/// reserved once before spawning; all native generation is off the send path.
pub(super) fn after_accepted(runtime:&SessionRuntime,ctx:&DriverContext,key:&SessionKey,
    driver:Arc<dyn ProviderDriver>,description:String) {
    let Ok(lease)=runtime.command_lease()else{return;};
    if !reserve(&runtime.store,key){return;}
    let runtime=runtime.clone();let ctx=ctx.clone();let key=key.clone();
    tokio::spawn(async move {
        let _active=lease;
        if !runtime.store.inspect_snapshot(&key,unclaimed).unwrap_or(false) {return;}
        let Some(request)=driver.automatic_title(&ctx,&key,&description) else{return;};
        // If native generation fails, keep the immediate display seed and the
        // attempted receipt. No polling, retry, or substitute paid model.
        let Ok(Ok(Some(generated)))=tokio::time::timeout(Duration::from_secs(35),request).await else{return;};
        let title=generated.trim();
        if title.is_empty() || title.chars().count()>48 || title.chars().any(char::is_control) {return;}
        // Only the short native rename is serialized with a user rename. The
        // model request itself never holds the main session lock.
        let Ok(_guard)=tokio::time::timeout(Duration::from_secs(2),runtime.lock_session(&key)).await else{return;};
        if !runtime.store.inspect_snapshot(&key,unclaimed).unwrap_or(false) {return;}
        if driver.rename_session(&ctx,&key,title.to_owned()).await.is_err(){return;}
        if runtime.store.apply_delta_if(&key,
            SessionDelta::NativeExtPatched{patch:json!({"title":title,"automaticTitle":{"state":"generated"}})},
            |current|current.is_some_and(|s|s.native_ext["automaticTitle"]["state"]=="attempted" &&
                actual_title(s).is_none_or(|native|native==title))
        ).is_some(){
            if let Some(sync)=runtime.store.sync(){sync.sync_rename(&key,title);}
        }
    });
}

pub(super) fn manual_rename_patch(store:&SessionStore,key:&SessionKey,title:&str)->Value {
    if store.inspect_snapshot(key,|s|s.native_ext["automaticTitle"].is_object())==Some(true){
        json!({"title":title,"automaticTitle":{"state":"manual"}})
    }else{json!({"title":title})}
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;

    #[test]
    fn accepted_first_send_reserves_once_and_manual_rename_cancels_result() {
        let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Claude,"title-test").unwrap();
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"automaticTitle":{"state":"new"}})});
        let chinese=description_for_new_session(&store,&key,&json!("排查首次加载问题")).unwrap();
        assert!(chinese.contains("排查首次加载问题"));
        assert!(reserve(&store,&key));
        assert!(!reserve(&store,&key));
        assert!(description_for_new_session(&store,&key,&json!("next turn")).is_none());
        assert!(store.inspect_snapshot(&key,unclaimed).unwrap());
        let patch=manual_rename_patch(&store,&key,"My title");
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch});
        assert!(!store.inspect_snapshot(&key,unclaimed).unwrap());
        assert_eq!(store.snapshot(&key).unwrap().canonical_meta.title.as_deref(),Some("My title"));
        store.replace_snapshot(SessionSnapshot::empty(key.clone()));
        assert_eq!(actual_title(&store.snapshot(&key).unwrap()),Some("My title"));
    }

    #[test]
    fn real_native_name_wins_and_attempt_receipt_survives_native_snapshot_refresh() {
        let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Codex,"title-test-2").unwrap();
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"automaticTitle":{"state":"new"}})});
        assert!(reserve(&store,&key));
        let mut next=SessionSnapshot::empty(key.clone());
        next.native_ext=json!({"thread":{"name":"Real native title"}});
        store.replace_snapshot(next);
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.native_ext["automaticTitle"]["state"],"attempted");
        assert_eq!(actual_title(&snap),Some("Real native title"));
        assert!(!unclaimed(&snap));
    }
}
