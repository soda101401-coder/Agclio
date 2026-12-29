//! Pin the existing Codex thread, with same-account proof for a new turn on a completed child.
use super::*;

fn can_resume(thread:&Value, recorded_epoch:Option<u64>, observed_epoch:Option<u64>, live_epoch:u64) -> bool {
    recorded_epoch.is_some() && recorded_epoch==observed_epoch && recorded_epoch==Some(live_epoch)
        && thread["archived"]!=true && thread["ephemeral"]!=true
        && thread["status"]["type"]=="idle"
}

pub(super) async fn pin(driver:&CodexDriver,ctx:&DriverContext,key:&SessionKey,completed:bool)->Result<DriverContext,DriverError> {
    if key.profile!=ctx.profile || key.provider!=ProviderId::Codex || driver.store.snapshot(key).is_none(){
        return Err(DriverError::conflict("Team Codex session is not published"));
    }
    if ctx.codex_generation.is_none() {return Err(DriverError::bad_request("Team Codex dispatch requires its admitted native generation"));}
    let mut scoped=driver.session_context(ctx,key,false)?;
    let codex=driver.resolve_codex(&scoped)?;
    if scoped.codex_generation.is_some_and(|g|g!=codex.generation()){return Err(DriverError::conflict("Team Codex generation changed"));}
    scoped.codex_generation=Some(codex.generation());
    let reply=driver.rpc(&scoped,"thread/read",json!({"threadId":key.conversation_id}),Duration::from_secs(15)).await?;
    let thread=&extract_rpc_result(&reply)?["thread"];
    if thread["id"].as_str()!=Some(key.conversation_id.as_str()){return Err(DriverError::conflict("Team Codex thread changed"));}
    if completed {
        let recorded=driver.store.inspect_snapshot(key,|s|s.native_ext["codexOwner"]["accountEpoch"].as_u64()).flatten();
        if !can_resume(thread,recorded,reply["account_epoch"].as_u64(),codex.account_epoch().await) || !codex.has_team_subscription(&key.conversation_id).await {
            return Err(DriverError::conflict("Existing Codex Team thread is not recoverable on the original account"));
        }
    }
    Ok(scoped)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn recovery_requires_native_idle_and_same_observed_account() {
        for state in ["idle"] {
            let thread=json!({"id":"child","status":{"type":state},"ephemeral":false});
            assert!(can_resume(&thread,Some(2),Some(2),2));
            assert!(!can_resume(&thread,Some(2),Some(3),3));
            assert!(!can_resume(&thread,None,Some(2),2));
            assert!(!can_resume(&thread,Some(2),Some(2),3));
        }
        for state in ["active","systemError","notLoaded"] {
            assert!(!can_resume(&json!({"status":{"type":state}}),Some(2),Some(2),2));
        }
        assert!(!can_resume(&json!({"status":{"type":"idle"},"archived":true}),Some(2),Some(2),2));
    }
}
