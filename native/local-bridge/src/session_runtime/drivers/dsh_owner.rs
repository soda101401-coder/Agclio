use super::*;

#[derive(Clone, Debug, PartialEq, Eq, Hash, serde::Serialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub(super) enum EndpointOwner {
    Hosted {
        #[serde(rename = "runtimeId")]
        runtime_id: String,
        generation: String,
    },
    Direct {
        #[serde(rename = "baseUrl")]
        base_url: String,
    },
}

impl EndpointOwner {
    pub(super) fn same_origin(&self, other: &Self) -> bool {
        match (self, other) {
            (Self::Hosted { runtime_id: a, .. }, Self::Hosted { runtime_id: b, .. }) => a == b,
            _ => self == other,
        }
    }
}

pub(super) fn session_owner(store: &SessionStore, key: &SessionKey) -> Option<EndpointOwner> {
    store.inspect_snapshot(key, |snapshot| {
        let owner = &snapshot.native_ext["dshOwner"];
        match owner["kind"].as_str()? {
            "hosted" => Some(EndpointOwner::Hosted {
                runtime_id: owner["runtimeId"].as_str()?.to_owned(),
                generation: owner["generation"].as_str()?.to_owned(),
            }),
            "direct" => Some(EndpointOwner::Direct { base_url: owner["baseUrl"].as_str()?.to_owned() }),
            _ => None,
        }
    }).flatten()
}

fn requested_runtime(params: &Value) -> Result<Option<&str>, DriverError> {
    match params.get("runtimeId") {
        None => Ok(None),
        Some(value) => value.as_str().filter(|id| !id.trim().is_empty()).map(Some)
            .ok_or_else(|| DriverError::bad_request("DSH runtimeId must not be empty")),
    }
}

fn direct_url(params: &Value) -> Result<Option<(String, String, Option<String>)>, DriverError> {
    if let Some(raw) = params.get("launchUrl") {
        let launch = raw.as_str().and_then(parse_launch_url)
            .ok_or_else(|| DriverError::bad_request("Invalid DSH launchUrl"))?;
        return Ok(Some((launch.base_url, launch.authority, Some(launch.token))));
    }
    let Some(raw) = params.get("dshBaseUrl").or_else(|| params.get("baseUrl")) else { return Ok(None); };
    let raw = raw.as_str().map(str::trim).filter(|url| !url.is_empty())
        .ok_or_else(|| DriverError::bad_request("Invalid DSH baseUrl"))?;
    let parsed = url::Url::parse(raw)
        .map_err(|err| DriverError::bad_request(format!("Invalid DSH baseUrl: {err}")))?;
    if !matches!(parsed.scheme(), "http" | "https") || parsed.query().is_some() ||
        parsed.fragment().is_some() || !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(DriverError::bad_request("DSH baseUrl must be an HTTP endpoint without credentials"));
    }
    let host = parsed.host_str().ok_or_else(|| DriverError::bad_request("Missing DSH host"))?;
    let authority = match parsed.port() {
        Some(port) => format!("{host}:{port}"),
        None => host.to_owned(),
    };
    let token = params["token"].as_str().filter(|s| !s.is_empty()).map(str::to_owned);
    Ok(Some((parsed.as_str().trim_end_matches('/').to_owned(), authority, token)))
}

impl DshDriver {
    pub(super) async fn resolve_endpoint(
        &self, ctx: &DriverContext, params: Option<&Value>,
    ) -> Result<DshEndpoint, DriverError> {
        self.resolve_target(ctx, params.unwrap_or(&Value::Null), None).await
    }

    pub(super) async fn resolve_session_endpoint(
        &self, ctx: &DriverContext, key: &SessionKey, params: Option<&Value>, resuming: bool,
    ) -> Result<DshEndpoint, DriverError> {
        if ctx.profile != key.profile || key.provider != ProviderId::Dsh {
            return Err(DriverError::conflict("DSH session belongs to another owner"));
        }
        let owner = session_owner(&self.store, key);
        if owner.is_none() && !resuming {
            return Err(DriverError::conflict("Open the DSH session before sending a command"));
        }
        let ep = self.resolve_target(ctx, params.unwrap_or(&Value::Null), owner.as_ref()).await?;
        if !resuming && owner.as_ref() != Some(&ep.owner) {
            return Err(DriverError::conflict("DSH daemon changed; reopen the session"));
        }
        if resuming && owner.as_ref() != Some(&ep.owner) {
            // Only native proof of the same session admits first attachment or a new
            // generation of its existing runtime. A timeout is not such proof.
            let projection = self.call_rpc(&ep, "session/projections", json!({
                "request": { "sessionId": key.conversation_id }
            })).await?;
            if !matches!(projection["kind"].as_str(), Some("sequenced" | "migration-required")) ||
                !projection["values"].is_object() {
                return Err(DriverError::conflict("DSH daemon did not confirm this session"));
            }
            self.record_session_owner(key, &ep, owner.as_ref()).await?;
        }
        Ok(ep)
    }

    async fn resolve_target(
        &self, ctx: &DriverContext, params: &Value, owner: Option<&EndpointOwner>,
    ) -> Result<DshEndpoint, DriverError> {
        let explicit = requested_runtime(params)?;
        let direct = direct_url(params)?;
        if let Some(host) = &self.host {
            let runtime = match owner {
                Some(EndpointOwner::Hosted { runtime_id, .. }) => {
                    if explicit.is_some_and(|id| id != runtime_id) {
                        return Err(DriverError::conflict("DSH session belongs to another runtime"));
                    }
                    Some(runtime_id.as_str())
                }
                Some(EndpointOwner::Direct { .. }) => return Err(DriverError::conflict("DSH session belongs to a direct endpoint")),
                None => explicit.or(ctx.instance_id.as_deref()),
            };
            let active = host.active_endpoint(&ctx.profile, runtime).await.ok_or_else(|| {
                DriverError::unavailable("DSH runtime unavailable; select the intended instance")
            })?;
            if params.get("generation").is_some_and(|generation| generation.as_str() != Some(active.generation.as_str())) {
                return Err(DriverError::conflict("DSH runtime generation changed; reopen the session"));
            }
            let base_url = active.base_url.trim_end_matches('/').to_owned();
            if direct.as_ref().is_some_and(|(url, _, _)| *url != base_url) {
                return Err(DriverError::conflict("DSH endpoint is not the selected hosted runtime"));
            }
            let parsed = parse_launch_url(&active.launch_url);
            return Ok(DshEndpoint {
                base_url,
                authority: parsed.as_ref().map(|l| l.authority.clone())
                    .unwrap_or_else(|| format!("127.0.0.1:{}", active.port)),
                launch_token: parsed.map(|l| l.token),
                profile: ctx.profile.clone(),
                owner: EndpointOwner::Hosted { runtime_id: active.runtime_id, generation: active.generation },
            });
        }

        if explicit.is_some() || ctx.instance_id.is_some() || matches!(owner, Some(EndpointOwner::Hosted { .. })) {
            return Err(DriverError::unavailable("DSH managed runtime is not available on this bridge"));
        }
        let mut endpoints = self.direct_endpoints.lock().unwrap_or_else(|e| e.into_inner());
        if let Some((base_url, authority, launch_token)) = direct {
            let endpoint_owner = EndpointOwner::Direct { base_url: base_url.clone() };
            if owner.is_some_and(|old| old != &endpoint_owner) {
                return Err(DriverError::conflict("DSH session belongs to another direct endpoint"));
            }
            let ep = DshEndpoint { base_url, authority, launch_token, profile: ctx.profile.clone(), owner: endpoint_owner };
            let transport = ep.transport_key();
            if let Some(cookie) = params["cookie"].as_str().filter(|s| !s.is_empty()) {
                self.cookies.lock().unwrap_or_else(|e| e.into_inner()).insert(transport.clone(), cookie.to_owned());
            }
            endpoints.insert(transport, ep.clone());
            return Ok(ep);
        }
        let ep = if let Some(owner) = owner {
            endpoints.get(&(ctx.profile.clone(), owner.clone())).cloned()
        } else {
            let mut available = endpoints.values().filter(|ep| ep.profile == ctx.profile);
            let first = available.next();
            if available.next().is_none() { first.cloned() } else { None }
        };
        ep.ok_or_else(|| DriverError::unavailable("DSH direct endpoint unavailable; select the intended endpoint"))
    }

    pub(super) async fn check_endpoint_live(&self, ep: &DshEndpoint) -> Result<(), DriverError> {
        if let EndpointOwner::Hosted { runtime_id, generation } = &ep.owner {
            let Some(host) = self.host.as_ref() else { return Err(DriverError::unavailable("DSH host is not running")); };
            if !host.active_endpoint(&ep.profile, Some(runtime_id)).await.is_some_and(|active| {
                active.generation == *generation && active.base_url.trim_end_matches('/') == ep.base_url
            }) {
                return Err(DriverError::unavailable("DSH runtime changed; reopen the session"));
            }
        }
        Ok(())
    }

    pub(super) async fn record_session_owner(
        &self, key: &SessionKey, ep: &DshEndpoint, observed: Option<&EndpointOwner>,
    ) -> Result<(), DriverError> {
        self.check_endpoint_live(ep).await?;
        let _commit = self.owner_commit.lock().unwrap_or_else(|e| e.into_inner());
        let previous = session_owner(&self.store, key);
        if previous.as_ref() == Some(&ep.owner) {
            return Ok(());
        }
        if previous.as_ref() != observed || previous.as_ref().is_some_and(|old| !old.same_origin(&ep.owner)) {
            return Err(DriverError::conflict("DSH session already belongs to another runtime or generation"));
        }
        self.store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({
            "dshOwner": ep.owner, "dshControlSeq": null, "dshQueue": null,
        }) });
        if let Some(snapshot) = self.store.snapshot(key) {
            for pending in snapshot.pending_approvals {
                self.store.apply_delta(key, SessionDelta::ApprovalResolved { request_id: pending.request_id });
            }
        }
        Ok(())
    }
}
