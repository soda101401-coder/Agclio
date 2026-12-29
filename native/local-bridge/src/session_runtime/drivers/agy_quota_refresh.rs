//! One native AGY account quota receipt after a live, settled user turn.
use super::*;
use crate::session_runtime::auth_catalog::{AuthCatalog,AuthPhase,QuotaWindow};

pub(super) fn quota_windows(quota:&Value)->Vec<QuotaWindow>{
    crate::services::agy_extras::project_native_quota_windows(quota)
}

// A historical idle frame does not count as a completed live turn. The
// existing Team receipt already matches native final step and client message.
#[derive(Default)]
pub(super) struct TurnQuotaObservation { active:bool }
impl TurnQuotaObservation {
    pub(super) fn observe(&mut self, before: Option<(bool,Value)>, after: Option<(bool,Value)>) -> Option<Value>{
        let (before,after)=(before?,after?);
        self.active |= before.0||after.0;
        let receipt=&after.1;
        if !self.active||receipt==&before.1||receipt["status"]!="COMPLETED"&&receipt["status"]!="FAILED"&&receipt["status"]!="CANCELLED"{return None}
        if receipt["turnId"].as_str().is_none_or(|id|id.is_empty()){return None}
        self.active=false;
        Some(receipt.clone())
    }
}

pub(super) fn observation(s:&SessionSnapshot)->(bool,Value){
    (matches!(s.run_state.phase,RunPhase::Starting|RunPhase::Running|RunPhase::WaitingApproval|RunPhase::Cancelling),s.native_ext["teamTurnReceipt"].clone())
}

pub(super) fn refresh(
    catalog:AuthCatalog, store:SessionStore, key:SessionKey, resolver:Arc<dyn AgyHubResolver>,
    ctx:DriverContext, target:AgyHubTarget, receipt:Value,
){
    let Some((runtime,generation))=target.runtime_binding.clone() else{return};
    let Some(expected)=catalog.get_for_runtime(&key.profile,ProviderId::Agy,Some(&runtime))
        .filter(|a|a.phase==AuthPhase::SignedIn&&a.native_ext["generation"].as_u64()==Some(generation)&&
            (a.email.as_ref().is_some_and(|v|!v.is_empty())||a.native_ext["accountId"].as_str().is_some_and(|v|!v.is_empty()))) else{return};
    tokio::spawn(async move{
        let owns=|s:&SessionSnapshot|AgyDriver::snapshot_binding(s)==Some((runtime.clone(),generation));
        let scope=json!({"runtimeId":runtime,"generation":generation});
        let matches_target=|live:&AgyHubTarget|live.profile==target.profile&&live.runtime_binding==target.runtime_binding&&live.base_url==target.base_url&&live.csrf==target.csrf&&live.framed_header==target.framed_header;
        if store.inspect_snapshot(&key,|s|owns(s))!=Some(true)||!resolver.resolve(&ctx,&scope).await.is_ok_and(|live|matches_target(&live)){return}
        let Ok(raw)=agy_hub_rpc::unary_rpc(&target.base_url,target.framed_header.clone(),&target.csrf,"RetrieveUserQuotaSummary",&json!({"forceRefresh":true}),DEFAULT_RPC_TIMEOUT).await else{return};
        let quotas=quota_windows(&raw);
        if quotas.is_empty()||!resolver.resolve(&ctx,&scope).await.is_ok_and(|live|matches_target(&live)){return}
        let Some(summary)=crate::services::agy_extras::project_native_quota(&raw["response"])else{return};
        let Some(saved)=catalog.update_observed_quotas_with_summary(&expected,quotas,Some(summary))else{return};
        let marker=json!({"runtimeId":runtime,"generation":generation,"turnId":receipt["turnId"],"updatedAtMs":saved.updated_at_ms});
        store.apply_delta_if(&key,SessionDelta::NativeExtPatched{patch:json!({"agyQuotaRefresh":marker})},|s|s.is_some_and(|s|owns(s)));
    });
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn quota_observation_requires_live_work_and_fresh_native_terminal(){
        let key=SessionKey{profile:"default".into(),provider:ProviderId::Agy,conversation_id:"c".into()};
        let idle=SessionSnapshot::empty(key.clone());
        let mut ended=idle.clone();
        ended.native_ext=json!({"teamTurnReceipt":{"turnId":"t","status":"COMPLETED"}});
        let mut state=TurnQuotaObservation::default();assert!(state.observe(Some(observation(&idle)),Some(observation(&ended))).is_none());
        let mut active=idle.clone();active.run_state.phase=RunPhase::Running;
        assert!(state.observe(Some(observation(&idle)),Some(observation(&active))).is_none());
        assert!(state.observe(Some(observation(&active)),Some(observation(&ended))).is_some());
        assert!(state.observe(Some(observation(&ended)),Some(observation(&ended))).is_none());
    }
    #[test]
    fn native_quota_returns_only_valid_real_windows(){
        let rows=quota_windows(&json!({"response":{"groups":[{"displayName":"g","buckets":[{"window":"5h","remainingFraction":0.7},{"window":"week","remainingFraction":-1}]}]}}));
        assert_eq!(rows.len(),1);assert_eq!(rows[0].window_duration_mins,Some(300));
        assert!(quota_windows(&json!({})).is_empty());
    }
}
