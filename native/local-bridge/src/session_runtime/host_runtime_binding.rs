//! One Android-selected environment observation per running Bridge.
use serde::{Deserialize, Serialize};
use std::time::{Duration, Instant};

const FRESH_FOR: Duration = Duration::from_secs(45);

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Binding {
    pub owner_generation: String,
    pub revision: u64,
    pub profile: String,
    pub runtime_id: String,
    pub install_identity: Option<String>,
    pub installed: bool,
    pub executor_revision: u64,
}

impl Binding {
    pub(super) fn valid(&self, owner: &str) -> bool {
        self.owner_generation == owner && self.revision > 0
            && crate::session_runtime::types::valid_profile(&self.profile)
            && !self.runtime_id.is_empty() && self.runtime_id.len() <= 160
            && self.runtime_id.trim() == self.runtime_id
            && !self.runtime_id.chars().any(char::is_control)
            && self.install_identity.as_ref().is_none_or(|id|
                id.len() <= 64 && id.split_once(':').is_some_and(|(dev, ino)|
                    dev.parse::<u64>().is_ok() && ino.parse::<u64>().is_ok()))
    }
}

pub(super) struct BindingLease {
    owner: String,
    sample: Option<(Binding, Instant)>,
}

impl BindingLease {
    pub(super) fn new(owner: String) -> Self { Self { owner, sample: None } }

    pub(super) fn publish(&mut self, binding: Binding, now: Instant) -> bool {
        if !binding.valid(&self.owner) || self.sample.as_ref().is_some_and(|(previous, _)|
            binding.revision < previous.revision ||
                (binding.revision == previous.revision && previous != &binding)) {
            return false;
        }
        self.sample = Some((binding, now));
        true
    }

    pub(super) fn current(&self, now: Instant) -> Option<&Binding> {
        let (binding, observed) = self.sample.as_ref()?;
        (now.saturating_duration_since(*observed) <= FRESH_FOR).then_some(binding)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn binding(id: &str, revision: u64) -> Binding {
        Binding {
            owner_generation: "owner".into(), revision, profile: "work".into(),
            runtime_id: id.into(), install_identity: Some("1:42".into()),
            installed: true, executor_revision: 0,
        }
    }

    #[test]
    fn binding_heartbeat_does_not_allow_old_generation_or_mutated_same_revision() {
        let mut lease = BindingLease::new("owner".into());
        let now = Instant::now();
        let first = binding("app:linux:debian", 1);
        assert!(lease.publish(first.clone(), now));
        assert!(!lease.publish(binding("app:linux:ubuntu", 1), now));
        let second = binding("app:linux:ubuntu", 2);
        assert!(lease.publish(second.clone(), now));
        assert!(!lease.publish(first, now));
        assert_eq!(lease.current(now), Some(&second));
        let mut stale_owner = binding("app:linux:debian", 3);
        stale_owner.owner_generation = "old-process".into();
        assert!(!lease.publish(stale_owner, now));
        assert!(lease.current(now + FRESH_FOR + Duration::from_millis(1)).is_none());
        assert!(lease.publish(second.clone(), now + FRESH_FOR + Duration::from_secs(1)));
        assert_eq!(lease.current(now + FRESH_FOR + Duration::from_secs(1)), Some(&second));
    }
}
