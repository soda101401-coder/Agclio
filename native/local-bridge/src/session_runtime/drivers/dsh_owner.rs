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
        authority: String,
        generation: String,
    },
}

impl EndpointOwner {
    pub(super) fn same_origin(&self, other: &Self) -> bool {
        match (self, other) {
            (Self::Hosted { runtime_id: a, .. }, Self::Hosted { runtime_id: b, .. }) => a == b,
            (Self::Direct { base_url: a, authority: ah, .. }, Self::Direct { base_url: b, authority: bh, .. }) => a == b && ah == bh,
            _ => false,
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
            "direct" => Some(EndpointOwner::Direct {
                base_url: owner["baseUrl"].as_str()?.to_owned(),
                authority: owner["authority"].as_str()?.to_owned(),
                generation: owner["generation"].as_str()?.to_owned(),
            }),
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

struct DirectSpec {
    base_url: String,
    authority: String,
    launch_token: Option<String>,
    cookie: Option<String>,
}

fn direct_spec(params: &Value) -> Result<Option<DirectSpec>, DriverError> {
    let (base_url, default_authority, launch_token) = if let Some(raw) = params.get("launchUrl") {
        let launch = raw.as_str().and_then(parse_launch_url)
            .ok_or_else(|| DriverError::bad_request("Invalid DSH launchUrl"))?;
        (launch.base_url, launch.authority, Some(launch.token))
    } else {
        let Some(raw) = params.get("dshBaseUrl").or_else(|| params.get("baseUrl")) else { return Ok(None) };
        let raw = raw.as_str().map(str::trim).filter(|url| !url.is_empty())
            .ok_or_else(|| DriverError::bad_request("Invalid DSH baseUrl"))?;
        let parsed = url::Url::parse(raw)
            .map_err(|_| DriverError::bad_request("Invalid DSH baseUrl"))?;
        if !matches!(parsed.scheme(), "http" | "https") || parsed.query().is_some() ||
            parsed.fragment().is_some() || !parsed.username().is_empty() || parsed.password().is_some() {
            return Err(DriverError::bad_request("DSH baseUrl must be an HTTP endpoint without credentials"));
        }
        let host = parsed.host_str().ok_or_else(|| DriverError::bad_request("Missing DSH host"))?;
        let authority = match parsed.port() { Some(port) => format!("{host}:{port}"), None => host.to_owned() };
        let token = params["token"].as_str().filter(|s| !s.is_empty()).map(str::to_owned);
        (parsed.as_str().trim_end_matches('/').to_owned(), authority, token)
    };
    let authority = params["hostHeader"].as_str().map(str::trim).filter(|s| !s.is_empty())
        .unwrap_or(&default_authority);
    if authority.contains('@') || authority.parse::<axum::http::uri::Authority>().is_err() {
        return Err(DriverError::bad_request("Invalid DSH Host header"));
    }
    let cookie = if launch_token.is_none() {
        params["cookie"].as_str().map(|cookie| {
            if !vault::valid_cookie(authority, cookie) {
                return Err(DriverError::bad_request("DSH session cookie does not belong to this Host"));
            }
            Ok(cookie.to_owned())
        }).transpose()?
    } else { None };
    Ok(Some(DirectSpec { base_url, authority: authority.to_owned(), launch_token, cookie }))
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
        if (ctx.team_dispatch || (ctx.voice_pinned && matches!(&owner,Some(EndpointOwner::Hosted{..})))) && !matches!(&owner,Some(EndpointOwner::Hosted{runtime_id,generation}) if ctx.runtime_id.as_deref()==Some(runtime_id.as_str()) && ctx.instance_id.as_deref()==Some(generation.as_str())){return Err(DriverError::conflict("DSH Team native owner changed"));}
        if owner.is_none() && !resuming {
            return Err(DriverError::conflict("Open the DSH session before sending a command"));
        }
        let resuming=resuming&&!ctx.voice_pinned;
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
        let param_runtime = requested_runtime(params)?;
        if param_runtime.zip(ctx.runtime_id.as_deref()).is_some_and(|(a,b)| a != b) {
            return Err(DriverError::conflict("Conflicting DSH runtime intent"));
        }
        let explicit = param_runtime.or(ctx.runtime_id.as_deref());
        let direct = direct_spec(params)?;
        let instance = ctx.instance_id.as_deref();
        let remote_instance = instance.filter(|instance| instance.starts_with("dsh-remote-"));
        let remote_session = owner.is_some_and(|owner| matches!(owner, EndpointOwner::Direct { .. }));
        if remote_session || remote_instance.is_some() ||
            (self.host.is_none() && direct.is_some() && owner.is_none() && explicit.is_none() && instance.is_none()) {
            if explicit.is_some() || instance.is_some() && remote_instance.is_none() {
                return Err(DriverError::conflict("DSH direct endpoint cannot use a hosted runtime binding"));
            }
            return self.resolve_direct(ctx, owner, remote_instance, direct).await;
        }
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
            let active = match host.active_endpoint(&ctx.profile,runtime).await {
                Some(active)=>active,
                None if ctx.has_host_requests() && runtime.is_some()=>{
                    let runtime_id=runtime.unwrap();
                    ctx.request_host(crate::session_runtime::host_requests::HostRequest{provider:ProviderId::Dsh,profile:ctx.profile.clone(),runtime_id:Some(runtime_id.to_owned()),conversation_id:None,kind:"prepare".into(),intent:json!({})}).await?;
                    host.active_endpoint(&ctx.profile,Some(runtime_id)).await.ok_or_else(||DriverError::unavailable("DSH host did not publish the requested runtime"))?
                }
                None=>return Err(DriverError::unavailable("DSH runtime unavailable; select the intended instance"))
            };
            if params.get("generation").is_some_and(|generation| generation.as_str() != Some(active.generation.as_str())) {
                return Err(DriverError::conflict("DSH runtime generation changed; reopen the session"));
            }
            let base_url = active.base_url.trim_end_matches('/').to_owned();
            if direct.as_ref().is_some_and(|spec| spec.base_url != base_url) {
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

        if explicit.is_some() || instance.is_some() || matches!(owner, Some(EndpointOwner::Hosted { .. })) {
            return Err(DriverError::unavailable("DSH managed runtime is not available on this bridge"));
        }
        self.resolve_direct(ctx, owner, None, direct).await
    }

    async fn resolve_direct(
        &self, ctx: &DriverContext, owner: Option<&EndpointOwner>, instance: Option<&str>, direct: Option<DirectSpec>,
    ) -> Result<DshEndpoint, DriverError> {
        let available = || DriverError::unavailable("DSH direct endpoint unavailable; select the intended endpoint");
        let (ep, replaced) = {
            let mut endpoints = self.direct_endpoints.lock().unwrap_or_else(|e| e.into_inner());
            let selected = instance.map(|id| {
                endpoints.values().find(|ep| ep.profile == ctx.profile
                    && matches!(&ep.owner, EndpointOwner::Direct { generation, .. } if generation == id))
                    .cloned().ok_or_else(available)
            }).transpose()?;
            if let Some(spec) = direct {
                let origin = EndpointOwner::Direct {
                    base_url: spec.base_url.clone(), authority: spec.authority.clone(), generation: String::new(),
                };
                if owner.is_some_and(|bound| !bound.same_origin(&origin))
                    || selected.as_ref().is_some_and(|ep| !ep.owner.same_origin(&origin)) {
                    return Err(DriverError::conflict("DSH session belongs to another direct endpoint"));
                }
                if let Some(selected) = selected { return Ok(selected); }
                let previous = endpoints.values().find(|ep| ep.profile == ctx.profile && ep.owner.same_origin(&origin)).cloned();
                let mut cookies = self.cookies.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(previous) = &previous {
                    let same_token = spec.launch_token.as_ref().is_none_or(|token| previous.launch_token.as_ref() == Some(token));
                    let same_cookie = spec.cookie.as_ref().is_none_or(|cookie| cookies.get(&previous.transport_key()) == Some(cookie));
                    if same_token && same_cookie { return Ok(previous.clone()); }
                }
                let replaced = previous.map(|previous| previous.transport_key());
                if let Some(old) = &replaced {
                    endpoints.remove(old);
                    cookies.remove(old);
                }
                let ep = DshEndpoint {
                    owner: EndpointOwner::Direct {
                        base_url: spec.base_url.clone(), authority: spec.authority.clone(), generation: next_id("dsh-remote"),
                    },
                    base_url: spec.base_url, authority: spec.authority, launch_token: spec.launch_token, profile: ctx.profile.clone(),
                };
                let transport = ep.transport_key();
                if let Some(cookie) = spec.cookie { cookies.insert(transport.clone(), cookie); }
                endpoints.insert(transport, ep.clone());
                (ep, replaced)
            } else {
                let ep = if let Some(selected) = selected {
                    if owner.is_some_and(|bound| !bound.same_origin(&selected.owner)) {
                        return Err(DriverError::conflict("DSH session belongs to another direct endpoint"));
                    }
                    Some(selected)
                } else if let Some(owner) = owner {
                    endpoints.get(&(ctx.profile.clone(), owner.clone())).cloned()
                } else {
                    let mut available = endpoints.values().filter(|ep| ep.profile == ctx.profile);
                    let first = available.next();
                    if available.next().is_none() { first.cloned() } else { None }
                };
                (ep.ok_or_else(available)?, None)
            }
        };
        if let Some(old) = replaced {
            if let Some(mux) = self.mux_pool.lock().await.remove(&old) { mux.stop.send_replace(true); }
        }
        Ok(ep)
    }

    pub(super) async fn connect_remote(&self, ctx: &DriverContext, params: &Value) -> Result<Value, DriverError> {
        let mut spec = direct_spec(params)?.ok_or_else(|| DriverError::bad_request("A DSH remote endpoint is required"))?;
        let explicit_auth = spec.cookie.is_some() || spec.launch_token.is_some();
        if !explicit_auth {
            spec.cookie = self.read_remote_cookie(&ctx.profile, &spec.base_url, &spec.authority).await?;
        }
        let ep = self.resolve_direct(ctx, None, None, Some(spec)).await?;
        let EndpointOwner::Direct { generation, .. } = &ep.owner else {
            return Err(DriverError::internal("Expected DSH direct endpoint"));
        };
        // Probe the endpoint before selecting a session. The real $events
        // subscription starts after its session owner is recorded, not here.
        self.call_rpc(&ep, "account/getState", json!({})).await?;
        let mut socket = self.open_mux_socket(&ep).await?;
        let _ = socket.close(None).await;
        self.check_endpoint_live(&ep).await?;
        if explicit_auth {
            self.save_remote_cookie(&ep).await?;
        }
        Ok(json!({ "instanceId": generation, "baseUrl": ep.base_url, "authority": ep.authority }))
    }

    pub(super) async fn disconnect_remote(&self, ctx: &DriverContext) -> Result<Value, DriverError> {
        let instance = ctx.instance_id.as_deref().filter(|id| id.starts_with("dsh-remote-"))
            .ok_or_else(|| DriverError::bad_request("Select the DSH remote instance to disconnect"))?;
        let Some(key) = ({
            let mut endpoints = self.direct_endpoints.lock().unwrap_or_else(|e| e.into_inner());
            let key = endpoints.values().find(|ep| ep.profile == ctx.profile
                && matches!(&ep.owner, EndpointOwner::Direct { generation, .. } if generation == instance))
                .map(DshEndpoint::transport_key);
            if let Some(key) = &key { endpoints.remove(key); }
            key
        }) else { return Ok(json!({"disconnected": false})); };
        if let Some(mux) = self.mux_pool.lock().await.remove(&key) { mux.stop.send_replace(true); }
        self.cookies.lock().unwrap_or_else(|e| e.into_inner()).remove(&key);
        Ok(json!({"disconnected": true}))
    }

    pub(super) async fn check_endpoint_live(&self, ep: &DshEndpoint) -> Result<(), DriverError> {
        if let EndpointOwner::Hosted { runtime_id, generation } = &ep.owner {
            let Some(host) = self.host.as_ref() else { return Err(DriverError::unavailable("DSH host is not running")); };
            if !host.active_endpoint(&ep.profile, Some(runtime_id)).await.is_some_and(|active| {
                active.generation == *generation && active.base_url.trim_end_matches('/') == ep.base_url
            }) {
                return Err(DriverError::unavailable("DSH runtime changed; reopen the session"));
            }
        } else if !self.direct_endpoints.lock().unwrap_or_else(|e| e.into_inner()).contains_key(&ep.transport_key()) {
            return Err(DriverError::unavailable("DSH remote connection changed; reopen the session"));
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
