//! Scoped device MCP capabilities are installed only into one negotiated native ACP session.
//! A queued prompt does not confer a device grant; its actual stdin write does.
use super::{Host, LiveChannel};
use crate::session_runtime::{
    host_requests::{HostRequests, PhoneGrant, PhoneTurnLease},
    types::{ProviderId, SessionKey},
};
use serde_json::{Value, json};
use std::sync::{Arc, Mutex};

pub(crate) struct PreparedPhone {
    execution: String,
    grant: PhoneGrant,
    server_name: String,
}

impl PreparedPhone {
    pub(crate) fn server(&self) -> Value {
        json!({"type":"http","name":self.server_name,"url":self.grant.url(),
            "headers":[{"name":"x-agclio-phone-scope","value":self.grant.token()}]})
    }
}

pub(super) struct BoundPhone {
    grant: PhoneGrant,
    active: Mutex<Option<PhoneStart>>,
}

struct TurnState {
    closed: bool,
    lease: Option<PhoneTurnLease>,
}

#[derive(Clone)]
pub(super) struct PhoneStart {
    grant: PhoneGrant,
    id: String,
    state: Arc<Mutex<TurnState>>,
}

impl PhoneStart {
    pub(super) fn written(&self) {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if !state.closed && state.lease.is_none() {
            state.lease = self.grant.begin_turn(&self.id);
        }
    }

    fn close(&self) {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        state.closed = true;
        state.lease.take();
    }
}

pub(super) struct PhoneScope(PhoneStart);
impl PhoneScope {
    pub(super) fn start(&self) -> PhoneStart { self.0.clone() }
}
impl Drop for PhoneScope {
    fn drop(&mut self) { self.0.close(); }
}

impl BoundPhone {
    fn cancel(&self) {
        if let Some(turn) = self.active.lock().unwrap_or_else(|e| e.into_inner()).take() {
            turn.close();
        }
        self.grant.revoke_turn();
    }
    fn revoke(&self) {
        self.cancel();
        self.grant.revoke();
    }
}

impl LiveChannel {
    pub(super) fn replace_phone(&self, session: &str, prepared: Option<PhoneGrant>) {
        let mut rows = self.phone_sessions.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(old) = rows.remove(session) { old.revoke(); }
        if let Some(grant) = prepared {
            rows.insert(session.to_owned(), Arc::new(BoundPhone { grant, active: Default::default() }));
        }
    }

    pub(super) fn revoke_phones(&self) {
        for (_, phone) in self.phone_sessions.lock().unwrap_or_else(|e| e.into_inner()).drain() {
            phone.revoke();
        }
    }

    pub(super) fn cancel_phone_turn(&self, session: &str) {
        if let Some(phone) = self.phone_sessions.lock().unwrap_or_else(|e| e.into_inner()).get(session) {
            phone.cancel();
        }
    }

    pub(super) fn phone_turn(&self, session: &str, turn_id: &str) -> Option<PhoneScope> {
        let phone = self.phone_sessions.lock().unwrap_or_else(|e| e.into_inner()).get(session)?.clone();
        phone.cancel();
        let start = PhoneStart {
            grant: phone.grant.clone(), id: turn_id.to_owned(),
            state: Arc::new(Mutex::new(TurnState { closed: false, lease: None })),
        };
        *phone.active.lock().unwrap_or_else(|e|e.into_inner()) = Some(start.clone());
        Some(PhoneScope(start))
    }
}

impl Host {
    /// The prepared server is never stored in preferences, registry or snapshot.
    /// Negotiated HTTP support is required by the actual ACP protocol.
    pub(crate) fn prepare_phone(
        &self, broker: &HostRequests, profile: &str, runtime: &str,
        session: Option<&str>, execution: Option<&str>, existing: &[Value],
    ) -> Option<PreparedPhone> {
        let channel = self.resolve_channel(profile, session, execution).ok()?;
        if !channel.native.as_ref()?.phone_capable(runtime) { return None; }
        let weak_channels = Arc::downgrade(&self.channels);
        let weak_routes = Arc::downgrade(&self.session_routes);
        let weak_channel = Arc::downgrade(&channel);
        let owner_profile = profile.to_owned();
        let owner_runtime = runtime.to_owned();
        let owner_execution = channel.execution_id.clone();
        let guard = Arc::new(move |key: &SessionKey| {
            if key.profile != owner_profile || key.provider != ProviderId::Acp { return false; }
            let (Some(channels), Some(routes), Some(ch)) = (weak_channels.upgrade(),weak_routes.upgrade(),weak_channel.upgrade()) else { return false; };
            let channels = channels.lock().unwrap_or_else(|e| e.into_inner());
            let routes = routes.lock().unwrap_or_else(|e| e.into_inner());
            channels.get(&owner_execution).is_some_and(|current| Arc::ptr_eq(current,&ch))
                && routes.get(&(key.profile.clone(),key.conversation_id.clone())) == Some(&owner_execution)
                && ch.native.as_ref().is_some_and(|owner| owner.phone_capable(&owner_runtime))
        });
        let grant = broker.device_grant(profile, ProviderId::Acp, runtime, &channel.execution_id, guard)?;
        let mut server_name = "agclio-phone-native".to_owned();
        while existing.iter().any(|v| v["name"].as_str() == Some(server_name.as_str())) {
            server_name.push_str("-local");
        }
        Some(PreparedPhone { execution: channel.execution_id.clone(), grant, server_name })
    }

    pub(crate) fn finish_phone_setup(&self, key: &SessionKey, execution: &str, prepared: Option<PreparedPhone>) {
        let Ok(channel) = self.resolve_channel(&key.profile, Some(&key.conversation_id), Some(execution)) else { return; };
        let grant = prepared.and_then(|p| {
            if p.execution == execution && p.grant.bind(key) { Some(p.grant) }
            else { p.grant.revoke(); None }
        });
        channel.replace_phone(&key.conversation_id, grant);
    }
}
