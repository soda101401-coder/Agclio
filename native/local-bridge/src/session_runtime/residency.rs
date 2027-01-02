//! Single residency policy for native CLI instances. Android supplies OS facts, not stop decisions.
use super::types::ProviderId;
use serde::{Deserialize,Serialize};
use std::{collections::{HashMap,HashSet},time::{Duration,Instant}};
#[derive(Debug,Clone,Copy,Default,PartialEq,Eq,Serialize,Deserialize)]
#[serde(rename_all="snake_case")]
pub enum Strategy { Memory, #[default] Balanced, Fast }
impl Strategy {fn foreground_ms(self)->Option<u64>{match self{Self::Memory=>Some(15_000),Self::Balanced=>Some(180_000),Self::Fast=>None}}fn background_ms(self)->u64{match self{Self::Memory=>0,Self::Balanced=>60_000,Self::Fast=>900_000}}}
#[derive(Debug,Clone,Deserialize)]#[serde(rename_all="camelCase")]
pub struct Focus {pub provider:Option<ProviderId>,pub runtime_id:String,pub profile:String}
#[derive(Debug,Clone,Deserialize)]#[serde(rename_all="camelCase")]
pub struct HostActivity {pub profile:String,pub foreground:bool,pub pressure:bool,pub background_age_ms:Option<u64>,pub startup_remaining_ms:Option<u64>,pub focus:Option<Focus>,pub external_work:bool,#[serde(default,rename="protectedProviders")]pub protected_providers:Vec<String>}
impl HostActivity {
 pub fn focused(&self,provider:ProviderId,runtime:&str)->bool{self.foreground&&self.focus.as_ref().is_some_and(|f|f.profile==self.profile&&f.provider==Some(provider)&&f.runtime_id==runtime)}
 pub fn provider_protected(&self,provider:ProviderId)->bool{self.foreground&&self.protected_providers.iter().any(|p|p.eq_ignore_ascii_case(provider.as_str()))}
}
#[derive(Clone)]pub(crate) struct Observation{pub sample:HostActivity,pub at:Instant}
impl Observation{pub fn current(&self)->Option<HostActivity>{let age=self.at.elapsed();if age>Duration::from_secs(150){return None}let ms=age.as_millis().min(u64::MAX as u128) as u64;let mut s=self.sample.clone();s.background_age_ms=s.background_age_ms.map(|v|v.saturating_add(ms));s.startup_remaining_ms=s.startup_remaining_ms.map(|v|v.saturating_sub(ms));Some(s)}}
#[derive(Debug,Clone,Hash,PartialEq,Eq)]pub(crate) struct Key{pub provider:ProviderId,pub runtime:String,pub generation:String}
#[derive(Debug,Clone)]pub(crate) struct Candidate{pub key:Key,pub focused:bool,pub protected:bool}
#[derive(Default)]struct Lease{last_use:u64,idle_since:Option<u64>,retry_at:Option<u64>}
#[derive(Default)]pub(crate) struct Residency{leases:HashMap<Key,Lease>,order:u64,previous_background:Option<u64>,was_under_pressure:bool,last_mode:Strategy}
impl Residency{
 #[cfg(test)]
 pub fn recheck(&mut self,now:u64,mode:Strategy,background_since:Option<u64>,pressure:bool,candidates:Vec<Candidate>,startup_until:Option<u64>)->Vec<Key>{
  self.recheck_budget(now, mode, background_since, pressure, candidates, startup_until, 0)
 }
 pub fn recheck_budget(&mut self,now:u64,mode:Strategy,background_since:Option<u64>,pressure:bool,candidates:Vec<Candidate>,startup_until:Option<u64>,reserved:usize)->Vec<Key>{
  let background_since=background_since.map(|reported|self.previous_background.unwrap_or(reported));
  let resumed=self.previous_background.is_some()&&background_since.is_none();let mode_changed=self.last_mode!=mode;self.last_mode=mode;
  let keys=candidates.iter().map(|c|c.key.clone()).collect::<HashSet<_>>();self.leases.retain(|key,_|keys.contains(key));let mut idle=Vec::new();let mut expired=HashSet::new();
  for c in candidates{let lease=self.leases.entry(c.key.clone()).or_insert_with(||{self.order+=1;Lease{last_use:self.order,..Default::default()}});
   if c.focused{self.order+=1;lease.last_use=self.order}if c.protected||(c.focused&&background_since.is_none()){lease.idle_since=None;lease.retry_at=None;continue}
   let since=*lease.idle_since.get_or_insert(now);if mode_changed||self.previous_background!=background_since||(pressure&&!self.was_under_pressure){lease.retry_at=None}
   if resumed&&now>=since.max(self.previous_background.unwrap_or(now)).saturating_add(mode.background_ms()){expired.insert(c.key.clone());}idle.push((c.key,lease.last_use));}
  self.was_under_pressure=pressure;self.previous_background=background_since;
  let in_startup=startup_until.is_some_and(|v|now<v)&&background_since.is_none()&&!pressure;
  idle.sort_by_key(|(_,use_order)|*use_order);
  // Focus and native work are not opportunistic warm slots. Unknown owners
  // reserve capacity, but no budget decision can eject a protected owner.
  let cap: usize = match mode { Strategy::Memory => idle.len(), Strategy::Balanced => 1, Strategy::Fast => 2 };
  let overflow = if !in_startup && mode != Strategy::Memory {
      idle.iter().take(idle.len().saturating_sub(cap.saturating_sub(reserved)))
          .map(|(key, _)| key.clone()).collect::<HashSet<_>>()
  } else { HashSet::new() };
  idle.into_iter().filter_map(|(key,_)|{let lease=self.leases.get(&key)?;let since=lease.idle_since?;let deadline=if pressure||expired.contains(&key)||overflow.contains(&key){now}else if let Some(bg)=background_since{since.max(bg).saturating_add(mode.background_ms())}else{let end=since.saturating_add(mode.foreground_ms()?);if in_startup{end.max(startup_until.unwrap_or(now))}else{end}};if deadline.max(lease.retry_at.unwrap_or(0))<=now{Some(key)}else{None}}).collect()
 }
 pub fn deferred(&mut self,key:&Key,now:u64){if let Some(l)=self.leases.get_mut(key){l.retry_at=Some(now.saturating_add(30_000));}}
}
#[cfg(test)]mod tests{use super::*;fn k(runtime:&str,g:&str,focused:bool,protected:bool)->Candidate{Candidate{key:Key{provider:ProviderId::Codex,runtime:runtime.into(),generation:g.into()},focused,protected}}
#[test]fn memory_actual_grace_startup_and_generation(){let mut r=Residency::default();let a=k("a","1",false,false);assert!(r.recheck(0,Strategy::Memory,None,false,vec![a.clone()],Some(60_000)).is_empty());assert!(r.recheck(15_000,Strategy::Memory,None,false,vec![a.clone()],Some(60_000)).is_empty());assert_eq!(r.recheck(20_000,Strategy::Memory,None,false,vec![a.clone()],None),vec![a.key.clone()]);let next=k("a","2",false,false);assert!(r.recheck(21_000,Strategy::Memory,None,false,vec![next.clone()],None).is_empty());assert_eq!(r.recheck(36_000,Strategy::Memory,None,false,vec![next.clone()],None),vec![next.key]);}
#[test]fn balanced_spares_and_background_pressure_and_veto(){let mut r=Residency::default();let a=k("a","1",false,false);let b=k("b","2",false,false);let c=k("c","3",true,false);assert_eq!(r.recheck(0,Strategy::Balanced,None,false,vec![a.clone(),b.clone(),c.clone()],None),vec![a.key.clone()]);r.deferred(&a.key,0);assert!(r.recheck(1,Strategy::Balanced,None,false,vec![a.clone(),b.clone(),c.clone()],None).is_empty());let safe=k("a","1",false,true);assert_eq!(r.recheck(2,Strategy::Balanced,None,true,vec![safe,b.clone(),c],None),vec![b.key]);}
#[test]fn fast_keeps_foreground_and_expired_observations_fail_closed(){let mut r=Residency::default();let a=k("a","1",false,false);assert!(r.recheck(0,Strategy::Fast,None,false,vec![a.clone()],None).is_empty());assert!(r.recheck(1_000_000,Strategy::Fast,None,false,vec![a.clone()],None).is_empty());assert!(r.recheck(1_000_001,Strategy::Fast,Some(1_000_001),false,vec![a.clone()],None).is_empty());assert_eq!(r.recheck(1_900_001,Strategy::Fast,Some(1_000_001),false,vec![a.clone()],None),vec![a.key]);let stale=Observation{sample:HostActivity{profile:"default".into(),foreground:false,pressure:false,background_age_ms:Some(0),startup_remaining_ms:None,focus:None,external_work:false,protected_providers:vec![]},at:Instant::now()-Duration::from_secs(46)};assert!(stale.current().is_none());}
#[test]fn protected_providers_guard_foreground_and_deserialize_default(){
 let legacy:HostActivity=serde_json::from_str(r#"{"profile":"default","foreground":true,"pressure":false,"externalWork":false}"#).unwrap();
 assert!(legacy.protected_providers.is_empty());
 assert!(!legacy.provider_protected(ProviderId::Codex));
 let leased:HostActivity=serde_json::from_str(r#"{"profile":"default","foreground":true,"pressure":false,"externalWork":false,"protectedProviders":["codex","AGY"]}"#).unwrap();
 assert!(leased.provider_protected(ProviderId::Codex));
 assert!(leased.provider_protected(ProviderId::Agy));
 assert!(!leased.provider_protected(ProviderId::Opencode));
 let bg:HostActivity=serde_json::from_str(r#"{"profile":"default","foreground":false,"pressure":false,"externalWork":false,"protectedProviders":["codex"]}"#).unwrap();
 assert!(!bg.provider_protected(ProviderId::Codex));
}
}

#[cfg(test)]mod migration_tests{use super::*;fn c(name:&str,focus:bool,protect:bool)->Candidate{Candidate{key:Key{provider:ProviderId::Codex,runtime:name.into(),generation:"1".into()},focused:focus,protected:protect}}
#[test]fn focused_switch_and_busy_completion_require_fresh_grace(){let mut r=Residency::default();let a=c("a",false,false);assert!(r.recheck(0,Strategy::Memory,None,false,vec![a.clone()],None).is_empty());assert!(r.recheck(20_000,Strategy::Memory,None,false,vec![c("a",true,false)],None).is_empty());assert!(r.recheck(20_001,Strategy::Memory,None,false,vec![a.clone()],None).is_empty());assert!(r.recheck(35_000,Strategy::Memory,None,false,vec![c("a",false,true)],None).is_empty());assert!(r.recheck(40_000,Strategy::Memory,None,false,vec![a.clone()],None).is_empty());assert_eq!(r.recheck(55_000,Strategy::Memory,None,false,vec![a.clone()],None),vec![a.key]);}
#[test]fn background_elapsed_time_and_resume_keeps_current(){let mut r=Residency::default();let a=c("a",false,false);let b=c("b",true,false);assert!(r.recheck(0,Strategy::Fast,None,false,vec![a.clone(),b.clone()],None).is_empty());assert!(r.recheck(1,Strategy::Fast,Some(1),false,vec![a.clone(),b.clone()],None).is_empty());assert_eq!(r.recheck(900_001,Strategy::Fast,None,false,vec![a.clone(),b.clone()],None),vec![a.key]);}
#[test]fn startup_balanced_overflow_and_veto_reset_on_real_protection(){let mut r=Residency::default();let a=c("a",false,false);let b=c("b",false,false);assert!(r.recheck(0,Strategy::Balanced,None,false,vec![a.clone(),b.clone()],Some(60_000)).is_empty());assert_eq!(r.recheck(60_000,Strategy::Balanced,None,false,vec![a.clone(),b.clone()],Some(60_000)),vec![a.key.clone()]);r.deferred(&a.key,60_000);assert!(r.recheck(60_001,Strategy::Balanced,None,false,vec![c("a",false,true),b.clone()],None).is_empty());assert_eq!(r.recheck(60_002,Strategy::Memory,None,false,vec![a.clone(),b.clone()],None),vec![b.key.clone()]);assert_eq!(r.recheck(75_002,Strategy::Memory,None,false,vec![a.clone()],None),vec![a.key]);}}

#[cfg(test)]
#[test]
fn native_reservations_consume_idle_budget_without_cancelling_or_probing_owners() {
    let mut residency = Residency::default();
    let make = |provider, name: &str, protected| Candidate {
        key: Key { provider, runtime: name.into(), generation: "confirmed".into() },
        focused: false, protected,
    };
    let dsh = make(ProviderId::Dsh, "busy", true);
    let claude = make(ProviderId::Claude, "idle", false);
    let codex = make(ProviderId::Codex, "newer", false);
    let graph = vec![dsh, claude.clone(), codex.clone()];
    // One unmanaged (for example signed-in ACP) consumes the optional slot.
    assert_eq!(residency.recheck_budget(0, Strategy::Balanced, None, false, graph.clone(), None, 1),
        vec![claude.key.clone(), codex.key.clone()]);
    // Fast can reserve the newer idle owner, but cannot keep an unlimited pool.
    assert_eq!(residency.recheck_budget(1, Strategy::Fast, None, false, graph.clone(), None, 1),
        vec![claude.key]);
    assert!(residency.recheck_budget(2, Strategy::Fast, None, false, graph, Some(7), 8).is_empty());
}
