use super::{Codex, Ordering};
use crate::{services::mcp_team::NativeTeamRootLease, session_runtime::types::SessionKey};

impl Codex {
    pub(crate) async fn has_team_subscription(&self, thread:&str) -> bool {
        self.inner.lock().await.subscribed.contains(thread)
    }

    pub(crate) fn native_team_liveness(&self) -> Option<impl Fn() -> bool + Send + Sync + 'static> {
        if self.execution_id().is_none() || self.binding.shared_server_url.is_some() { return None; }
        let running = self.running.clone();
        let stopping = self.stop_requested.subscribe();
        Some(move || running.load(Ordering::Acquire) && !*stopping.borrow())
    }

    pub(crate) async fn attach_team_root(&self, key: &SessionKey, lease: NativeTeamRootLease) -> bool {
        let mut session = self.inner.lock().await;
        if !session.running || *self.stop_requested.borrow() || !lease.is_bound_to(key, self.generation) ||
            !session.subscribed.contains(&key.conversation_id) ||
            session.team_roots.get(&key.conversation_id).is_some_and(|owner| owner.is_bound_to(key, self.generation))
        {
            return false;
        }
        session.team_roots.insert(key.conversation_id.clone(), lease);
        true
    }

    pub(crate) async fn team_actor(&self, key: &SessionKey) -> Option<String> {
        let session = self.inner.lock().await;
        if !session.running || *self.stop_requested.borrow() { return None; }
        session.team_roots.get(&key.conversation_id)
            .filter(|lease| lease.is_bound_to(key, self.generation)).map(|lease| lease.actor().to_owned())
    }

    pub(crate) async fn release_team_root(&self, key: &SessionKey, actor: &str) -> bool {
        let mut session = self.inner.lock().await;
        if !session.team_roots.get(&key.conversation_id)
            .is_some_and(|lease| lease.actor() == actor && lease.is_bound_to(key, self.generation))
        {
            return false;
        }
        session.team_roots.remove(&key.conversation_id);
        true
    }

    pub(crate) async fn team_queue_can_wake(&self, key: &SessionKey, actor: &str) -> bool {
        let session = self.inner.lock().await;
        session.running && !*self.stop_requested.borrow()
            && session.team_roots.get(&key.conversation_id)
                .is_some_and(|lease| lease.actor() == actor && lease.is_bound_to(key, self.generation))
            && matches!(session.turns.interrupt_candidate(&key.conversation_id), Ok(None))
    }
}
