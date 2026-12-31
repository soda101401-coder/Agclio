//! Successful native context replacement receipts, scoped to the existing
//! SessionSnapshot. No model context or recall text is retained here.
use super::{store::SessionStore, types::{SessionDelta, SessionKey, SessionSnapshot}};
use serde::{Serialize, Deserialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

const FIELD: &str = "memoryRecallContext";
const RECENT: usize = 64;

#[derive(Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all="camelCase")]
struct Boundary {
    current: Option<String>,
    seen: Vec<String>,
    sequence: Option<u64>,
}
fn read(snapshot: &SessionSnapshot) -> Boundary {
    serde_json::from_value(snapshot.native_ext[FIELD].clone()).unwrap_or_default()
}

pub(super) fn identity(snapshot: &SessionSnapshot) -> Option<String> {
    snapshot.native_ext[FIELD]["current"].as_str().map(str::to_owned)
}

pub(super) fn current(store: &SessionStore, key: &SessionKey) -> Option<String> {
    store.inspect_snapshot(key, identity).flatten()
}

fn hash(id: &str) -> String { hex::encode(Sha256::digest(id.as_bytes())) }

fn remember(boundary: &mut Boundary, id: String) {
    if !boundary.seen.contains(&id) { boundary.seen.push(id); }
    if boundary.seen.len() > RECENT {
        boundary.seen.drain(..boundary.seen.len()-RECENT);
    }
}

/// A native adapter has established the actual completed boundary. The owner
/// predicate is rechecked inside the store CAS, not just at subscription time.
/// An already projected completion cannot become new through a truncated replay.
pub(crate) fn commit(
    store: &SessionStore, key: &SessionKey, id: &str, sequence: Option<u64>,
    accepts: impl Fn(&SessionSnapshot) -> bool,
    already_projected: impl Fn(&SessionSnapshot) -> bool,
) {
    if id.is_empty() { return; }
    let id = hash(id);
    for _ in 0..3 {
        let Some(previous) = store.inspect_snapshot(key, |s| {
            (accepts(s) && !already_projected(s)).then(||read(s))
        }).flatten() else { return; };
        if previous.seen.contains(&id) || previous.current.as_ref()==Some(&id) ||
            sequence.zip(previous.sequence).is_some_and(|(new,old)|new<=old) {return;}
        let mut next=previous.clone();
        next.current=Some(id.clone());
        next.sequence=sequence.or(previous.sequence);
        remember(&mut next,id.clone());
        if store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({(FIELD):next})},|s|
            s.is_some_and(|s|accepts(s)&&!already_projected(s)&&read(s)==previous)).is_some() {return;}
    }
}

/// A replacement may contain a fully replayed staging history. Preserve
/// acknowledged local identity unless that history actually crosses the
/// previous known boundary to a newer one. Unknown/truncated replays do not
/// invalidate a recall receipt. The live owner remains authoritative.
pub(super) fn retain_on_replace(previous:&SessionSnapshot,next:&mut SessionSnapshot) {
    let old=read(previous);
    let incoming=read(next);
    if old.seen.is_empty() && incoming.seen.is_empty() {return;}
    let mut merged=old.clone();
    let newer=incoming.current.as_ref().is_some_and(|id|
        !old.seen.contains(id) && old.current.as_ref().or_else(||old.seen.last()).is_some_and(|current|
            incoming.seen.iter().position(|known|known==current)
                .zip(incoming.seen.iter().position(|known|known==id))
                .is_some_and(|(before,after)|before<after)));
    if newer {
        merged.current=incoming.current.clone();
        merged.sequence=incoming.sequence.or(old.sequence);
    }
    // A stale or unrelated replacement cannot evict the genuine recent
    // receipts and thereby make its old IDs appear new on the next replay.
    if newer || old.seen.is_empty() {
        for id in incoming.seen {remember(&mut merged,id);}
    }
    if !next.native_ext.is_object(){next.native_ext=Value::Object(Default::default());}
    next.native_ext[FIELD]=json!(merged);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;

    #[test]
    fn successful_owned_boundaries_only_advance_once_and_survive_resume() {
        let store=SessionStore::new();
        let key=SessionKey::validated("work",ProviderId::Dsh,"s").unwrap();
        store.replace_snapshot(SessionSnapshot::empty(key.clone()));
        let record=|id:&str,seq:u64,owned:bool|commit(&store,&key,id,Some(seq),|_|owned,|_|false);
        record("unknown-owner",1,false);
        assert_eq!(current(&store,&key),None);
        record("one",2,true);
        let first=current(&store,&key);
        record("one",2,true);
        assert_eq!(current(&store,&key),first);
        record("two",4,true);
        let second=current(&store,&key);
        assert_ne!(first,second);
        record("old-replay",3,true);
        record("one",2,true);
        assert_eq!(current(&store,&key),second);
        store.replace_snapshot(SessionSnapshot::empty(key.clone()));
        assert_eq!(current(&store,&key),second);
    }

    #[test]
    fn replacement_requires_ordered_overlap_and_bounds_old_receipts() {
        let key=SessionKey::validated("work",ProviderId::Claude,"s").unwrap();
        let previous=SessionStore::new();
        previous.replace_snapshot(SessionSnapshot::empty(key.clone()));
        commit(&previous,&key,"a",None,|_|true,|_|false);
        let a=current(&previous,&key);
        let stale=SessionStore::new();
        stale.replace_snapshot(SessionSnapshot::empty(key.clone()));
        commit(&stale,&key,"unrelated",None,|_|true,|_|false);
        previous.replace_snapshot(stale.snapshot(&key).unwrap());
        assert_eq!(current(&previous,&key),a);
        commit(&stale,&key,"a",None,|_|true,|_|false);
        commit(&stale,&key,"b",None,|_|true,|_|false);
        previous.replace_snapshot(stale.snapshot(&key).unwrap());
        assert_eq!(current(&previous,&key),current(&stale,&key));
        for n in 0..100 {commit(&previous,&key,&format!("new-{n}"),None,|_|true,|_|false);}
        assert_eq!(previous.inspect_snapshot(&key,|s|read(s).seen.len()),Some(RECENT));
        let latest=current(&previous,&key);
        // Even an evicted opaque ID remains old while its native completed
        // timeline entity is present.
        commit(&previous,&key,"a",None,|_|true,|_|true);
        assert_eq!(current(&previous,&key),latest);
    }
}
