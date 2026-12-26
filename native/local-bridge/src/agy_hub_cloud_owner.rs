//! A cloud project operation leases the same Hub instance and auth admission
//! used by native account operations. No new process or account store.
use super::*;

pub(crate) struct CloudHubOwner {
    host: Host,
    pub(crate) endpoint: LiveHubEndpoint,
    pub(crate) account: String,
    _operation: tokio::sync::OwnedMutexGuard<()>,
    _auth: tokio::sync::OwnedMutexGuard<()>,
}

impl CloudHubOwner {
    pub(crate) async fn acquire(runtime: Option<&str>, generation: Option<u64>, profile: &str) -> Result<Self, String> {
        let target = live_endpoint(runtime, generation, Some(profile)).await
            .ok_or("AGY Hub runtime or account is unavailable")?;
        let hosts = ACTIVE_HOSTS.get().and_then(|slot| slot.read().ok().map(|g| g.clone())).unwrap_or_default();
        let mut chosen = None;
        for host in hosts {
            if host.live_endpoint(Some(target.generation), Some(profile)).await
                .is_some_and(|ep| ep.runtime_id == target.runtime_id && ep.base_url == target.base_url) {
                if chosen.is_some() { return Err("AGY Hub runtime is ambiguous".into()); }
                chosen = Some(host);
            }
        }
        let host = chosen.ok_or("AGY Hub runtime changed")?;
        let operation = host.operations.clone().lock_owned().await;
        let auth = host.auth_operation.clone().try_lock_owned()
            .map_err(|_| "AGY Hub authentication operation already active")?;
        let endpoint = host.live_endpoint(Some(target.generation), Some(profile)).await
            .filter(|ep| ep.runtime_id == target.runtime_id && ep.base_url == target.base_url
                && ep.csrf == target.csrf && ep.framed_header == target.framed_header)
            .ok_or("AGY Hub runtime changed")?;
        let account = Self::account_at(&endpoint).await?;
        Ok(Self { host, endpoint, account, _operation: operation, _auth: auth })
    }

    pub(crate) async fn account_at(endpoint: &LiveHubEndpoint) -> Result<String, String> {
        let port = endpoint.base_url.rsplit(':').next().and_then(|value| value.parse::<u16>().ok())
            .ok_or("AGY Hub endpoint has no native port")?;
        agy_hub_rpc::account_identity(port, endpoint.framed_header.clone(), &endpoint.csrf).await
            .ok_or_else(|| "AGY cloud account is not confirmed".into())
    }

    pub(crate) async fn verify(&self) -> Result<(), String> {
        let live = self.host.live_endpoint(Some(self.endpoint.generation), Some(&self.endpoint.profile)).await
            .filter(|ep| ep.runtime_id == self.endpoint.runtime_id && ep.base_url == self.endpoint.base_url
                && ep.csrf == self.endpoint.csrf && ep.framed_header == self.endpoint.framed_header)
            .ok_or("AGY Hub runtime changed")?;
        if Self::account_at(&live).await? != self.account {
            return Err("AGY cloud account changed".into());
        }
        Ok(())
    }
}
