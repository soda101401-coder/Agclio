//! Monotonic, process-local first-visible-text observation. Only a live
//! native dispatch owner may start this clock and only its actual text can
//! complete it. No history inference, wall-clock math or background tasks.
use super::{store::SessionStore,types::{RunPhase,SessionDelta,SessionKey}};
use serde_json::json;
use std::{sync::Mutex,time::Instant};

pub(crate) const SOURCE:&str="bridge-observed-native-dispatch";

#[derive(Debug,Clone,Copy)]
pub(crate) struct FirstVisibleReceipt{
    pub epoch:u64,
    pub millis:u64,
}
#[derive(Default)]
struct State{
    started:Option<Instant>,
    first:Option<u64>,
    invalidated:bool,
}
#[derive(Default)]
pub(crate) struct FirstVisibleClock(Mutex<State>);
impl FirstVisibleClock{
    pub fn start(&self){self.start_at(Instant::now());}
    fn start_at(&self,at:Instant){
        let mut state=self.0.lock().unwrap_or_else(|e|e.into_inner());
        if !state.invalidated&&state.started.is_none(){state.started=Some(at);}
    }
    pub fn observe(&self,text:&str,at:Instant){
        if text.trim().is_empty(){return}
        let mut state=self.0.lock().unwrap_or_else(|e|e.into_inner());
        if state.invalidated||state.first.is_some(){return}
        let Some(elapsed)=state.started.and_then(|start|at.checked_duration_since(start))else{return};
        state.first=Some(elapsed.as_millis().min(u64::MAX as u128) as u64);
    }
    pub fn invalidate(&self){
        let mut state=self.0.lock().unwrap_or_else(|e|e.into_inner());
        state.invalidated=true;
        state.started=None;
        state.first=None;
    }
    pub fn receipt(&self,epoch:u64)->Option<FirstVisibleReceipt>{
        let state=self.0.lock().unwrap_or_else(|e|e.into_inner());
        if state.invalidated{return None}
        Some(FirstVisibleReceipt{epoch,millis:state.first?})
    }
}

/// Attach only to a proved usage row for this exact live ACP turn before its
/// terminal state is published. Timings are independent of token accounting;
/// if the provider supplies no usage receipt, do not invent one.
pub(crate) fn attach_acp_terminal(
    store:&SessionStore,key:&SessionKey,execution:&str,turn:&str,receipt:FirstVisibleReceipt,
){
    let owns=|s:&super::types::SessionSnapshot|s.bridge_epoch==receipt.epoch
        && s.native_ext["executionId"].as_str()==Some(execution)
        && s.run_state.active_turn_id.as_deref()==Some(turn)
        && matches!(s.run_state.phase,RunPhase::Running|RunPhase::WaitingApproval);
    for _ in 0..3{
        let Some((revision,mut message))=store.inspect_snapshot(key,|s|{
            if !owns(s){return None}
            s.messages.iter().rev().find(|m|m.role=="assistant"&&m.turn_id.as_deref()==Some(turn)
                &&m.meta["turnUsage"]["totalTokens"].as_u64().is_some())
                .map(|m|(s.revision,m.clone()))
        }).flatten()else{return};
        if message.meta["turnUsage"]["firstTokenLatencyMs"].as_u64().is_some(){return}
        message.meta["turnUsage"]["firstTokenLatencyMs"]=json!(receipt.millis);
        message.meta["turnUsage"]["firstTokenLatencySource"]=json!(SOURCE);
        if store.apply_delta_if(key,SessionDelta::MessageUpsert{message},
            |s|s.is_some_and(|s|owns(s)&&s.revision==revision)).is_some(){return}
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    use std::time::Duration;
    #[test]
    fn actual_dispatch_and_first_text_are_monotonic_one_shot_and_invalidatable(){
        let clock=FirstVisibleClock::default();
        let base=Instant::now();
        clock.observe("stale",base);
        assert!(clock.receipt(7).is_none());
        clock.start_at(base+Duration::from_millis(10));
        clock.observe(" ",base+Duration::from_millis(11));
        clock.observe("too early",base);
        assert!(clock.receipt(7).is_none());
        clock.observe("first",base+Duration::from_millis(47));
        clock.start_at(base+Duration::from_millis(60));
        clock.observe("later",base+Duration::from_millis(99));
        let receipt=clock.receipt(7).unwrap();
        assert_eq!(receipt.epoch,7);
        assert_eq!(receipt.millis,37);
        clock.invalidate();
        clock.start_at(base);
        clock.observe("replacement",base);
        assert!(clock.receipt(7).is_none());
    }
}
