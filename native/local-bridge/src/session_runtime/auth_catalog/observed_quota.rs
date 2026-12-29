//! Apply native quota data only to the exact authenticated account observation.
use super::*;

pub(super) fn codex_owner_changed(previous: &ProviderAuthStatus, next: &ProviderAuthStatus) -> bool {
    next.provider == ProviderId::Codex
        && previous.native_ext["codexQuotaOwner"].as_str().zip(next.native_ext["codexQuotaOwner"].as_str())
            .is_some_and(|(old, next)| old != next)
}

impl AuthCatalog {
    pub(crate) fn update_observed_quotas(&self, expected: &ProviderAuthStatus, quotas: Vec<QuotaWindow>) -> Option<ProviderAuthStatus> {
        if expected.phase != AuthPhase::SignedIn || quotas.is_empty() || !self.current_status(expected) {
            return None;
        }
        let key=(expected.profile.clone(),expected.provider,expected.runtime_id.clone());
        let mut guard=self.entries.write().unwrap_or_else(|e|e.into_inner());
        let current=guard.get_mut(&key)?;
        if current != expected || !self.current_status(current) {return None}
        current.quotas=merge_quota_deltas(&current.quotas,quotas);
        current.updated_at_ms=now_ms();
        let saved=current.clone();
        self.persist_status(&saved);
        Some(saved)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn codex_workspace_switch_with_same_email_does_not_reuse_old_quota() {
        let catalog=AuthCatalog::new();
        let mut a=ProviderAuthStatus::unknown("default",ProviderId::Codex);
        a.email=Some("same@example.invalid".into());a.phase=AuthPhase::SignedIn;
        a.native_ext=json!({"codexQuotaOwner":"owner-a"});
        a.quotas=vec![QuotaWindow{id:"codex:primary".into(),label:None,used_percent:Some(20.0),remaining_percent:Some(80.0),window_duration_mins:None,resets_at_ms:None,delta_used_percent:None}];
        catalog.upsert(a.clone());
        a.native_ext=json!({"codexQuotaOwner":"owner-b"});a.quotas.clear();
        assert!(catalog.upsert(a).quotas.is_empty());
    }

    #[test]
    fn native_quota_receipt_cannot_overwrite_another_account() {
        let catalog=AuthCatalog::new();
        let mut a=ProviderAuthStatus::unknown("default",ProviderId::Agy);
        a.runtime_id=Some("linux".into());a.email=Some("one@example.invalid".into());a.phase=AuthPhase::SignedIn;
        let before=catalog.upsert(a.clone());
        let q=QuotaWindow{id:"daily".into(),label:None,used_percent:Some(25.0),remaining_percent:Some(75.0),window_duration_mins:None,resets_at_ms:None,delta_used_percent:None};
        let saved=catalog.update_observed_quotas(&before,vec![q.clone()]).unwrap();
        assert_eq!(saved.quotas[0].used_percent,Some(25.0));
        a.email=Some("two@example.invalid".into());catalog.upsert(a);
        assert!(catalog.update_observed_quotas(&saved,vec![q]).is_none());
        assert_eq!(catalog.get_for_runtime("default",ProviderId::Agy,Some("linux")).unwrap().email.as_deref(),Some("two@example.invalid"));
    }
}
