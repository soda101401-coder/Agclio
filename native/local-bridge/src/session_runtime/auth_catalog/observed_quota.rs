//! Apply native quota data only to the exact authenticated account observation.
use super::*;

fn codex_order(status: &ProviderAuthStatus) -> Option<(u64,u64,u64)> {
    let ext=&status.native_ext;
    Some((ext["codexQuotaGeneration"].as_u64()?,ext["codexQuotaEpoch"].as_u64()?,ext["codexQuotaReadBoundary"].as_u64()?))
}

pub(super) fn codex_observation_older(previous: &ProviderAuthStatus, next: &ProviderAuthStatus) -> bool {
    next.provider == ProviderId::Codex && previous.inventory_revision == next.inventory_revision &&
        codex_order(previous).zip(codex_order(next)).is_some_and(|(old,next)| next < old)
}

pub(super) fn codex_owner_changed(previous: &ProviderAuthStatus, next: &ProviderAuthStatus) -> bool {
    next.provider == ProviderId::Codex && (
        codex_order(previous).zip(codex_order(next)).is_some_and(|(old,next)| (old.0,old.1)!=(next.0,next.1))
        || previous.native_ext["codexQuotaOwner"].as_str().zip(next.native_ext["codexQuotaOwner"].as_str())
            .is_some_and(|(old, next)| old != next)
    )
}

impl AuthCatalog {
    pub(crate) fn update_observed_quotas(&self, expected: &ProviderAuthStatus, quotas: Vec<QuotaWindow>) -> Option<ProviderAuthStatus> {
        self.update_observed_quotas_with_summary(expected, quotas, None)
    }

    /// Atomically publish the native AGY grouped projection with the same account's windows.
    pub(crate) fn update_observed_quotas_with_summary(&self, expected: &ProviderAuthStatus, quotas: Vec<QuotaWindow>, agy_summary: Option<Value>) -> Option<ProviderAuthStatus> {
        if expected.phase != AuthPhase::SignedIn || quotas.is_empty() || !self.current_status(expected) {
            return None;
        }
        let key=(expected.profile.clone(),expected.provider,expected.runtime_id.clone());
        let mut guard=self.entries.write().unwrap_or_else(|e|e.into_inner());
        let current=guard.get_mut(&key)?;
        if current != expected || !self.current_status(current) {return None}
        let observed = now_ms();
        let mut quotas = quotas;
        for window in &mut quotas { window.observed_at_ms = Some(observed); }
        current.quota_observed_at_ms = Some(observed);
        current.quotas=merge_quota_deltas(&current.quotas,quotas);
        if current.provider == ProviderId::Agy {
            if let Some(summary) = agy_summary {
                if !current.native_ext.is_object() { current.native_ext = json!({}); }
                current.native_ext["agyQuotaSummary"] = summary;
                current.sync_canonical_meta();
            }
        }
        current.updated_at_ms=now_ms();
        let saved=current.clone();
        self.persist_status(&saved);
        drop(guard);
        self.signal_change();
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
        a.quotas=vec![QuotaWindow{id:"codex:primary".into(),label:None,used_percent:Some(20.0),remaining_percent:Some(80.0),window_duration_mins:None,resets_at_ms:None,delta_used_percent:None,observed_at_ms:None,}];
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
        let q=QuotaWindow{id:"daily".into(),label:None,used_percent:Some(25.0),remaining_percent:Some(75.0),window_duration_mins:None,resets_at_ms:None,delta_used_percent:None,observed_at_ms:None,};
        let summary=json!({"groups":[{"groupId":"old","weekly":{"remainingFraction":0.75}}]});
        let saved=catalog.update_observed_quotas_with_summary(&before,vec![q.clone()],Some(summary.clone())).unwrap();
        assert_eq!(saved.native_ext["agyQuotaSummary"],summary);
        assert_eq!(saved.canonical_meta.as_ref().and_then(|m| m.confirmed_agy_quota_summary.as_ref()).map(|s| s.groups[0].group_id.as_str()), Some("old"));
        assert_eq!(saved.quotas[0].used_percent,Some(25.0));
        a.email=Some("two@example.invalid".into());catalog.upsert(a);
        assert!(catalog.update_observed_quotas_with_summary(&saved,vec![q],Some(summary)).is_none());
        assert_eq!(catalog.get_for_runtime("default",ProviderId::Agy,Some("linux")).unwrap().email.as_deref(),Some("two@example.invalid"));
    }
}
