//! DSH phone and browser tools are mounted in the native agent context, not global MCP config.
//! Native follow events (never history snapshots or inbox admission) own the call lease.
use super::*;
use crate::session_runtime::host_requests::{DeviceCapability, HostRequests, PhoneGrant, PhoneTurnLease};

#[derive(Default)]
pub(super) struct FollowPhone {
    cursor: Option<i64>,
    grant: Option<PhoneGrant>,
    turn: Option<(String, PhoneTurnLease)>,
}
impl Drop for FollowPhone {
    fn drop(&mut self) {
        self.revoke();
    }
}
impl FollowPhone {
    pub(super) fn end(&mut self) { self.turn.take(); }
    fn revoke(&mut self){
        self.end();
        if let Some(grant)=self.grant.take(){grant.revoke();}
    }

    fn seq(value:&Value)->Option<i64>{value.as_i64().filter(|n|(-1..=(1_i64<<53)-1).contains(n))}
    pub(super) fn observe(&mut self, frame: &Value, key:&SessionKey) {
        if frame["type"]=="snapshot" {
            self.end();
            self.cursor=(frame["header"]["id"].as_str()==Some(key.conversation_id.as_str())).then(||Self::seq(&frame["cursor"])).flatten();
            return;
        }
        if frame["type"] != "event" { return; }
        let Some(event)=frame.get("event")else{self.end();self.cursor=None;return};
        let (Some(previous),Some(seq))=(self.cursor,Self::seq(&event["seq"]))else{self.end();self.cursor=None;return};
        if seq<=previous{return;}
        if previous.checked_add(1)!=Some(seq){self.end();self.cursor=None;return;}
        self.cursor=Some(seq);
        let data = event.get("data").unwrap_or(event);
        let id = data["turn"].as_u64().map(|n| n.to_string());
        match event["type"].as_str() {
            Some("turn/start") => {
                self.end();
                if let (Some(id), Some(grant)) = (id, self.grant.as_ref()) {
                    if let Some(lease) = grant.begin_turn(&id) { self.turn = Some((id, lease)); }
                }
            }
            Some("turn/end" | "turn/error") => {
                self.end();
            }
            Some("session/error") => self.end(),
            _ => {}
        }
    }
}

impl DshDriver {
    pub(crate) fn with_phone_host(mut self, host: Option<HostRequests>) -> Self {
        self.phone_host = host;
        self
    }

    pub(super) async fn prepare_phone(&self, ep: &DshEndpoint, key: &SessionKey, mux: &Arc<MuxHandle>) {
        let (Some(broker), EndpointOwner::Hosted { runtime_id, generation }) =
            (&self.phone_host, &ep.owner) else { return; };
        // The native worker owns this settings namespace. Mount video before
        // the first prompt even when neither phone nor browser is connected.
        if let Some(video) = broker.video() {
            let registration = mux.video.get_or_try_init(|| self.prepare_video_mcp(ep, video));
            if !matches!(tokio::time::timeout(Duration::from_secs(3), registration).await, Ok(Ok(_))) {
                eprintln!("[dsh] Video MCP registration not confirmed");
            }
        }
        if broker.phone_catalog_now(&key.profile).is_none()
            && broker.device_catalog_now(DeviceCapability::Browser, &key.profile).is_none() { return; }
        let store = self.store.clone();
        let owner = ep.owner.clone();
        let weak = Arc::downgrade(mux);
        let guard = Arc::new(move |candidate: &SessionKey| {
            weak.upgrade().is_some_and(|mux| !*mux.stop.borrow() && mux.client_id.borrow().is_some())
                && session_owner(&store, candidate).as_ref() == Some(&owner)
        });
        let (stream_id, payload) = {
            let mut streams = mux.streams.lock().unwrap_or_else(|e| e.into_inner());
            let Some((id, stream)) = streams.iter_mut().find(|(_, stream)| stream.key == *key) else { return; };
            if stream.phone.grant.is_some() { return; }
            let Some(grant) = broker.device_grant(&key.profile, ProviderId::Dsh, runtime_id, generation, guard) else { return; };
            if !grant.bind(key) { return; }
            let payload = json!({"action":"phone-attach", "sessionId":key.conversation_id,
                "scope":grant.token(),"url":grant.url()});
            stream.phone.grant = Some(grant);
            (id.clone(), payload)
        };
        if self.call_team_scope(ep, payload.clone()).await.is_err() {
            let mut streams = mux.streams.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(stream) = streams.get_mut(&stream_id) {
                if stream.phone.grant.as_ref().is_some_and(|g| Some(g.token()) == payload["scope"].as_str()) {
                    stream.phone.revoke();
                }
            }
            // Unknown attachment does not authorize a call. The revoked grant cannot run,
            // and a later explicit send replaces the old native mount for this agent only.
            eprintln!("[agclio:dsh] Native device attachment was not confirmed");
        }
    }

    pub(super) async fn cancel_phone(&self, ep: &DshEndpoint, key: &SessionKey) {
        let mux = self.mux_pool.lock().await.get(&ep.transport_key()).cloned();
        if let Some(mux) = mux {
            for follow in mux.streams.lock().unwrap_or_else(|e| e.into_inner()).values_mut().filter(|f|f.key==*key) {
                follow.phone.end();
            }
        }
    }
}

#[cfg(test)]
mod tests {
 use super::*;
 #[test]
 fn only_current_contiguous_native_follow_advances_phone_authority(){
    let key=SessionKey::validated("default",ProviderId::Dsh,"session").unwrap();
    let mut state=FollowPhone::default();
    let snapshot=|id:&str|json!({"type":"snapshot","header":{"id":id},"cursor":4});
    let event=|seq|json!({"type":"event","event":{"seq":seq,"type":"turn/start","data":{"turn":3}}});
    state.observe(&snapshot("other"),&key);state.observe(&event(5),&key);assert_eq!(state.cursor,None);
    state.observe(&snapshot("session"),&key);state.observe(&event(5),&key);assert_eq!(state.cursor,Some(5));
    state.observe(&event(4),&key);assert_eq!(state.cursor,Some(5));
    state.observe(&event(7),&key);assert_eq!(state.cursor,None);
    state.observe(&event(8),&key);assert_eq!(state.cursor,None);
 }
}
