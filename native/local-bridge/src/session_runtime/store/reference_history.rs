use super::SessionStore;
use crate::session_runtime::types::SessionSnapshot;

impl SessionStore {
    // The store restores durable snapshots at startup. Use those and live
    // snapshots here without scanning all transcript files on every keystroke.
    pub(crate) fn project_history_candidates<T>(
        &self,
        profile: &str,
        mut project: impl FnMut(&SessionSnapshot) -> Option<T>,
    ) -> Vec<T> {
        let slots = self.inner.read().unwrap_or_else(|err| err.into_inner());
        slots.iter()
            .filter(|(key, _)| key.profile == profile)
            .filter_map(|(_, slot)| project(&slot.snapshot))
            .collect()
    }
}
