//! DSH's actual settings namespace, inherited rows and generation-pinned MCP writes.
use super::*;
use crate::session_runtime::shared_mcp_native::{NativeMcpIntent, NativeMcpRows, matches_config, observation};
use std::future::Future;
const NAMESPACE: &str = "mcp-manager";

impl DshDriver {
    pub(in crate::session_runtime::drivers::dsh) async fn prepare_video_mcp(
        &self, ep: &DshEndpoint, video: &crate::services::video_transport::VideoMcp,
    ) -> Result<(), DriverError> {
        let name = crate::services::video_transport::NAME;
        let catalog = self.call_rpc(ep, "settings/describe", json!({})).await?;
        let before = dsh_namespace(&catalog, NAMESPACE)
            .ok_or_else(|| DriverError::unavailable("DSH MCP settings unavailable"))?;
        let servers = &before["value"]["servers"];
        if before["base"]["servers"].get(name).is_some() { return Ok(()); }
        let Some(next) = video.transport(servers, ProviderId::Dsh) else { return Ok(()) };
        let params = json!({"name":name, "config":next, "replaceExisting":servers.get(name).is_some(),
            "expectedRevision":before["revision"]});
        self.check_endpoint_live(ep).await?;
        let result = edit(&catalog, "mcp_upsert", &params, |method, body| self.call_rpc(ep, method, body)).await?;
        if !confirmed_dsh_mcp_edit(&result.after, "mcp_upsert", &params) {
            return Err(DriverError::internal("DSH video MCP readback unconfirmed"));
        }
        Ok(())
    }
}

struct EditReceipt {
    after: Value,
    written: bool,
    root_writable: bool,
}

// One native describe baseline and one revision-bound mutate. Only a native
// response without its confirmed descriptor needs a separate readback.
async fn edit<F, Fut>(
    catalog: &Value,
    action: &str,
    params: &Value,
    mut rpc: F,
) -> Result<EditReceipt, DriverError>
where
    F: FnMut(&'static str, Value) -> Fut,
    Fut: Future<Output = Result<Value, DriverError>>,
{
    let before = dsh_namespace(catalog, NAMESPACE)
        .ok_or_else(|| DriverError::unavailable("DSH MCP settings unavailable"))?;
    if catalog["writable"] == false || before["writable"] == false {
        return Err(DriverError::conflict("DSH MCP settings are read-only"));
    }
    let revision = before["revision"]
        .as_i64()
        .ok_or_else(|| DriverError::conflict("DSH settings revision unavailable"))?;
    if params
        .get("expectedRevision")
        .is_some_and(|value| value.as_i64() != Some(revision))
    {
        return Err(DriverError::conflict("DSH MCP revision changed"));
    }
    let ops = prepare_dsh_mcp_edit(before, action, params)?;
    if ops.is_empty() {
        return Ok(EditReceipt {
            after: before.clone(),
            written: false,
            root_writable: true,
        });
    }
    let receipt = rpc(
        "settings/mutate",
        json!({"ns":NAMESPACE,"ops":ops,"expectedRevision":revision}),
    )
    .await
    .map_err(|e| private_dsh_failure(e, "DSH MCP settings update was not confirmed"))?;
    if dsh_dtos::confirmed_settings_namespace(&receipt, NAMESPACE) {
        return Ok(EditReceipt {
            after: receipt,
            written: true,
            root_writable: true,
        });
    }
    let after = rpc("settings/describe", json!({}))
        .await
        .map_err(|e| private_dsh_failure(e, "DSH MCP settings readback failed"))?;
    let root_writable = after["writable"] != false;
    let namespace = dsh_namespace(&after, NAMESPACE)
        .cloned()
        .ok_or_else(|| DriverError::internal("DSH MCP settings readback unavailable"))?;
    Ok(EditReceipt {
        after: namespace,
        written: true,
        root_writable,
    })
}

pub(super) async fn management<F, Fut>(
    action: &str,
    params: &Value,
    mut rpc: F,
) -> Result<Value, DriverError>
where
    F: FnMut(&'static str, Value) -> Fut,
    Fut: Future<Output = Result<Value, DriverError>>,
{
    let catalog = rpc("settings/describe", json!({})).await?;
    let before = dsh_namespace(&catalog, NAMESPACE)
        .ok_or_else(|| DriverError::unavailable("DSH MCP settings unavailable"))?;
    if action == "mcp_configured" {
        return before["value"]["servers"]
            .as_object()
            .map(|v| Value::Object(v.clone()))
            .ok_or_else(|| DriverError::unavailable("DSH MCP catalog unavailable"));
    }
    let receipt = edit(&catalog, action, params, rpc).await?;
    if !receipt.written {
        return Ok(json!({"confirmed":true}));
    }
    if !confirmed_dsh_mcp_edit(&receipt.after, action, params) {
        return Err(DriverError::internal(
            "DSH MCP settings readback unconfirmed",
        ));
    }
    Ok(json!({"confirmed":true,"revision":receipt.after["revision"]}))
}

fn observed_namespace(catalog: &Value) -> Result<Value, DriverError> {
    let mut rows = dsh_dtos::normalize_settings_namespaces(catalog)
        .into_iter()
        .filter(|row| row.ns == NAMESPACE);
    let row = rows
        .next()
        .ok_or_else(|| DriverError::unavailable("DSH MCP namespace unavailable"))?;
    if rows.next().is_some() {
        return Err(DriverError::conflict("DSH MCP namespace is ambiguous"));
    }
    Ok(json!(row))
}

fn shared_observation(
    namespace: &Value,
    intent: &NativeMcpIntent,
    owner: &str,
) -> Result<Value, DriverError> {
    let expected = intent.expected(ProviderId::Dsh)?;
    let expected = expected
        .as_object()
        .ok_or_else(|| DriverError::bad_request("Invalid DSH MCP config"))?;
    let (name, legacy) = intent.names()?;
    let servers = &namespace["value"]["servers"];
    let user = &namespace["user"]["servers"];
    let base = &namespace["base"]["servers"];
    let names = [name.as_str(), legacy.as_str()];
    let native = names
        .into_iter()
        .find(|name| servers.get(name).is_some())
        .or_else(|| {
            names
                .into_iter()
                .find(|name| user.get(name).is_some() || base.get(name).is_some())
        });
    let matching = namespace["writable"] == true
        && native.is_some_and(|name| {
            let candidate = user
                .get(name)
                .and_then(Value::as_object)
                .map(|_| &user[name])
                .or_else(|| servers.get(name));
            servers.get(name).is_some() && candidate.is_some_and(|v| matches_config(expected, v))
        });
    let removable = matching
        && native.is_some_and(|name| namespace["base"].is_object() && base.get(name).is_none());
    Ok(observation(
        native.is_some(),
        matching,
        removable,
        native,
        owner,
    ))
}

pub(super) async fn shared_with<F, Fut>(
    intent: NativeMcpIntent,
    owner: String,
    mut rpc: F,
) -> Result<Value, DriverError>
where
    F: FnMut(&'static str, Value) -> Fut,
    Fut: Future<Output = Result<Value, DriverError>>,
{
    let catalog = rpc("settings/describe", json!({})).await?;
    let before = observed_namespace(&catalog)?;
    let observed = shared_observation(&before, &intent, &owner)?;
    if intent.operation == "observe" {
        return Ok(observed);
    }
    intent.validate_observation(observed["name"].as_str(), &owner)?;
    let revision = before["revision"]
        .as_i64()
        .ok_or_else(|| DriverError::conflict("DSH settings revision unavailable"))?;
    let (action, params) = match intent.operation.as_str() {
        "attach" if observed["present"] == false => (
            "mcp_upsert",
            json!({"name":intent.names()?.0,"config":intent.expected(ProviderId::Dsh)?,"replaceExisting":false,"expectedRevision":revision}),
        ),
        "detach"
            if observed["present"] == true
                && observed["matching"] == true
                && observed["removable"] == true =>
        {
            (
                "mcp_remove",
                json!({"name":observed["name"],"expectedRevision":revision}),
            )
        }
        _ => {
            return Err(DriverError::conflict(
                "Native DSH MCP configuration changed",
            ));
        }
    };
    let receipt = edit(&catalog, action, &params, rpc).await?;
    let after = dsh_dtos::normalize_settings_namespace(&receipt.after)
        .ok_or_else(|| DriverError::internal("DSH MCP readback unavailable"))?;
    let mut after = json!(after);
    if !receipt.root_writable {
        after["writable"] = json!(false);
    }
    // Native versions may omit empty optional maps. Keep the shared adapter's
    // original semantic matching instead of imposing the editor's exact fields.
    shared_observation(&after, &intent, &owner)
}

pub(super) async fn shared_for_driver(
    driver: &DshDriver,
    ctx: &DriverContext,
    intent: NativeMcpIntent,
) -> Result<Value, DriverError> {
    let mut scope = ctx.clone();
    if !intent.prepare {
        scope.host_requests = None;
    }
    let endpoint = driver.resolve_endpoint(&scope, None).await?;
    let EndpointOwner::Hosted {
        runtime_id,
        generation,
    } = &endpoint.owner
    else {
        return Err(DriverError::conflict(
            "Shared DSH MCP needs its actual local runtime",
        ));
    };
    if ctx.runtime_id.as_deref() != Some(runtime_id.as_str()) {
        return Err(DriverError::conflict("Native DSH MCP runtime changed"));
    }
    if intent.operation != "observe"
        && intent.expected_owner.as_deref() != Some(generation.as_str())
    {
        return Err(DriverError::conflict("Native DSH MCP generation changed"));
    }
    shared_with(intent, generation.clone(), |method, body| {
        driver.call_rpc(&endpoint, method, body)
    })
    .await
}

/// One native settings/describe and normalized namespace per actual owner.
pub(super) async fn shared_batch_with<F,Fut>(intents:Vec<NativeMcpIntent>,owner:String,mut rpc:F)->Result<NativeMcpRows,DriverError>
where F:FnMut(&'static str,Value)->Fut,Fut:Future<Output=Result<Value,DriverError>>{
    let catalog=rpc("settings/describe",json!({})).await?;
    let namespace=observed_namespace(&catalog)?;
    Ok(intents.iter().map(|intent|shared_observation(&namespace,intent,&owner)).collect())
}
pub(super) async fn shared_batch_for_driver(driver:&DshDriver,ctx:&DriverContext,intents:Vec<NativeMcpIntent>)->Result<NativeMcpRows,DriverError>{
    let mut scope=ctx.clone();
    if !intents.iter().any(|intent|intent.prepare){scope.host_requests=None;}
    let endpoint=driver.resolve_endpoint(&scope,None).await?;
    let EndpointOwner::Hosted{runtime_id,generation}=&endpoint.owner else{return Err(DriverError::conflict("Shared DSH MCP needs its actual local runtime"))};
    if ctx.runtime_id.as_deref()!=Some(runtime_id.as_str()){return Err(DriverError::conflict("Native DSH MCP runtime changed"))}
    shared_batch_with(intents,generation.clone(),|method,body|driver.call_rpc(&endpoint,method,body)).await
}

fn dsh_namespace<'a>(catalog: &'a Value, ns: &str) -> Option<&'a Value> {
    catalog["namespaces"]
        .as_array()
        .or_else(|| catalog["items"].as_array())
        .or_else(|| catalog.as_array())?
        .iter()
        .find(|row| dsh_dtos::confirmed_settings_namespace(row, ns))
}
fn prepare_dsh_mcp_edit(
    before: &Value,
    action: &str,
    params: &Value,
) -> Result<Vec<Value>, DriverError> {
    let servers = before["value"]["servers"]
        .as_object()
        .ok_or_else(|| DriverError::unavailable("DSH MCP catalog unavailable"))?;
    let name = params["name"]
        .as_str()
        .filter(|x| !x.is_empty())
        .ok_or_else(|| DriverError::bad_request("DSH MCP name required"))?;
    let present = servers.get(name).is_some_and(Value::is_object);
    let inherited = |key: &str| -> Result<bool, DriverError> {
        let base = before["base"]
            .as_object()
            .ok_or_else(|| DriverError::conflict("DSH MCP inheritance unknown"))?;
        Ok(base
            .get("servers")
            .and_then(Value::as_object)
            .is_some_and(|rows| rows.contains_key(key)))
    };
    let config = || {
        params["config"]
            .as_object()
            .map(|v| Value::Object(v.clone()))
            .ok_or_else(|| DriverError::bad_request("DSH MCP configuration required"))
    };
    let set = |key: &str, value: Value| json!({"op":"set","path":["servers",key],"value":value});
    let unset = |key: &str| json!({"op":"unset","path":["servers",key]});
    Ok(match action {
        "mcp_upsert" => {
            let replace = params["replaceExisting"]
                .as_bool()
                .ok_or_else(|| DriverError::bad_request("DSH MCP replace intent required"))?;
            if (replace && !present) || (!replace && servers.contains_key(name)) {
                return Err(DriverError::conflict("DSH MCP name changed"));
            }
            vec![set(name, config()?)]
        }
        "mcp_rename" => {
            let old = params["previousName"]
                .as_str()
                .ok_or_else(|| DriverError::bad_request("DSH MCP source required"))?;
            if !servers.get(old).is_some_and(Value::is_object)
                || servers.contains_key(name)
                || inherited(old)?
            {
                return Err(DriverError::conflict(
                    "DSH MCP rename conflict or inherited source",
                ));
            }
            vec![set(name, config()?), unset(old)]
        }
        "mcp_remove" => {
            if !servers.contains_key(name) {
                vec![]
            } else {
                if inherited(name)? {
                    return Err(DriverError::conflict(
                        "Cannot remove inherited DSH MCP; disable it instead",
                    ));
                }
                vec![unset(name)]
            }
        }
        "mcp_enabled" => {
            if !present {
                return Err(DriverError::conflict("DSH MCP source missing"));
            }
            let enabled = params["enabled"]
                .as_bool()
                .ok_or_else(|| DriverError::bad_request("DSH MCP enabled required"))?;
            vec![json!({"op":"set","path":["servers",name,"enabled"],"value":enabled})]
        }
        _ => return Err(DriverError::bad_request("Unsupported DSH MCP operation")),
    })
}
fn confirmed_dsh_mcp_edit(after: &Value, action: &str, params: &Value) -> bool {
    let Some(servers) = after["value"]["servers"].as_object() else {
        return false;
    };
    let Some(name) = params["name"].as_str() else {
        return false;
    };
    let effective = servers.get(name).and_then(Value::as_object);
    let saved = after["user"]["servers"]
        .get(name)
        .and_then(Value::as_object)
        .or(effective);
    match action {
        "mcp_upsert" | "mcp_rename" => {
            effective.is_some()
                && saved
                    .zip(params["config"].as_object())
                    .is_some_and(|(saved, requested)| {
                        requested.iter().all(|(k, v)| saved.get(k) == Some(v))
                    })
                && (action != "mcp_rename"
                    || params["previousName"]
                        .as_str()
                        .is_some_and(|old| !servers.contains_key(old)))
        }
        "mcp_remove" => !servers.contains_key(name),
        "mcp_enabled" => effective.and_then(|row| row.get("enabled")) == params.get("enabled"),
        _ => false,
    }
}
#[cfg(test)]
mod dsh_mcp_management_tests {
    use super::*;
    #[test]
    fn exact_revision_edit_preserves_inheritance_and_name_conflicts() {
        let before = json!({"ns":"mcp-manager","revision":4,"value":{"servers":{"base":{"enabled":true},"user":{"enabled":true}}},"base":{"servers":{"base":{"enabled":true}}}});
        assert!(prepare_dsh_mcp_edit(&before, "mcp_remove", &json!({"name":"base"})).is_err());
        assert!(
            prepare_dsh_mcp_edit(
                &before,
                "mcp_upsert",
                &json!({"name":"user","replaceExisting":false,"config":{}})
            )
            .is_err()
        );
        assert_eq!(
            prepare_dsh_mcp_edit(
                &before,
                "mcp_enabled",
                &json!({"name":"base","enabled":false})
            )
            .unwrap(),
            vec![json!({"op":"set","path":["servers","base","enabled"],"value":false})]
        );
        assert!(!confirmed_dsh_mcp_edit(
            &before,
            "mcp_enabled",
            &json!({"name":"base","enabled":false})
        ));
    }
}

#[cfg(test)]
mod shared_tests {
    use super::*;
    use std::collections::VecDeque;
    fn intent(op: &str) -> NativeMcpIntent {
        NativeMcpIntent {
            definition: json!({"name":"fixture","id":"1234567890abcdef1234567890abcdef","url":"https://example.invalid/mcp","headers":{}}),
            operation: op.into(),
            expected_name: None,
            expected_owner: Some("gen-a".into()),
            prepare: false,
            host_metadata: Value::Null,
        }
    }
    fn namespace(revision: i64, value: Value, user: Value, base: Value) -> Value {
        json!({"ns":NAMESPACE,"revision":revision,"value":{"servers":value},"user":{"servers":user},"base":{"servers":base},"writable":true})
    }
    fn catalog(namespace: Value) -> Value {
        json!({"writable":true,"namespaces":[namespace]})
    }
    async fn exercise(
        intent: NativeMcpIntent,
        script: impl IntoIterator<Item = (&'static str, Result<Value, DriverError>)>,
    ) -> (Result<Value, DriverError>, Vec<(&'static str, Value)>) {
        let mut script: VecDeque<_> = script.into_iter().collect();
        let mut calls = Vec::new();
        let result = shared_with(intent, "gen-a".into(), |method, params| {
            calls.push((method, params));
            let (expected, reply) = script
                .pop_front()
                .expect("unexpected or repeated native request");
            assert_eq!(expected, method);
            std::future::ready(reply)
        })
        .await;
        assert!(script.is_empty());
        (result, calls)
    }

    #[tokio::test]
    async fn shared_batch_reads_one_namespace_and_preserves_rows() {
        let a=intent("observe");let mut b=a.clone();
        b.definition["id"]=json!("abcdef1234567890abcdef1234567890");
        let name=a.names().unwrap().0;
        let saved=json!({(name):{"url":"https://example.invalid/mcp","transport":"streamable-http","enabled":true}});
        let snapshot=catalog(namespace(4,saved.clone(),saved,json!({})));
        let mut calls=0;
        let mut rows=shared_batch_with(vec![a,b],"gen-a".into(),|method,_|{
            calls+=1;assert_eq!(method,"settings/describe");std::future::ready(Ok(snapshot.clone()))
        }).await.unwrap().into_iter();
        assert_eq!(calls,1);assert_eq!(rows.next().unwrap().unwrap()["matching"],true);
        assert_eq!(rows.next().unwrap().unwrap()["present"],false);
    }
    #[tokio::test]
    async fn shared_attach_uses_exact_revision_and_full_receipt_no_additional_read() {
        let intent = intent("attach");
        let name = intent.names().unwrap().0;
        let installed = json!({(name):{"url":"https://example.invalid/mcp","transport":"streamable-http","enabled":true}});
        let (result, calls) = exercise(
            intent,
            [
                (
                    "settings/describe",
                    Ok(catalog(namespace(4, json!({}), json!({}), json!({})))),
                ),
                (
                    "settings/mutate",
                    Ok(namespace(5, installed.clone(), installed, json!({}))),
                ),
            ],
        )
        .await;
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[1].1["expectedRevision"], 4);
        let result = result.unwrap();
        assert_eq!(result["present"], true);
        assert_eq!(result["matching"], true);
        assert_eq!(result["nativeOwner"], "gen-a");
    }

    #[tokio::test]
    async fn attachments_never_replace_hidden_user_or_inherited_native_rows() {
        let attached = intent("attach");
        let name = attached.names().unwrap().0;
        let configured = json!({(name.clone()):{"transport":"streamable-http","url":"https://foreign.invalid/mcp","enabled":true}});
        for (user, base) in [(configured.clone(), json!({})), (json!({}), configured)] {
            let (result, calls) = exercise(
                attached.clone(),
                [(
                    "settings/describe",
                    Ok(catalog(namespace(4, json!({}), user, base))),
                )],
            )
            .await;
            assert!(result.is_err());
            assert_eq!(calls.len(), 1);
        }
        let mut detach = intent("detach");
        detach.expected_name = Some(name.clone());
        let inherited = json!({(name):detach.expected(ProviderId::Dsh).unwrap()});
        let (result, calls) = exercise(
            detach,
            [(
                "settings/describe",
                Ok(catalog(namespace(
                    4,
                    inherited.clone(),
                    json!({}),
                    inherited,
                ))),
            )],
        )
        .await;
        assert!(result.is_err());
        assert_eq!(calls.len(), 1);
    }

    #[tokio::test]
    async fn unknown_write_is_not_replayed_and_missing_descriptor_is_read_back_once() {
        let first = || {
            (
                "settings/describe",
                Ok(catalog(namespace(1, json!({}), json!({}), json!({})))),
            )
        };
        let intent = intent("attach");
        let (result, calls) = exercise(
            intent.clone(),
            [
                first(),
                (
                    "settings/mutate",
                    Err(DriverError::internal("sensitive native body")),
                ),
            ],
        )
        .await;
        assert!(result.is_err());
        assert_eq!(calls.len(), 2);
        assert!(
            !result
                .unwrap_err()
                .message
                .contains("sensitive native body")
        );
        let name = intent.names().unwrap().0;
        let configured = json!({(name):intent.expected(ProviderId::Dsh).unwrap()});
        let (result, calls) = exercise(
            intent,
            [
                first(),
                ("settings/mutate", Ok(json!({"ok":true}))),
                (
                    "settings/describe",
                    Ok(catalog(namespace(
                        2,
                        configured.clone(),
                        configured,
                        json!({}),
                    ))),
                ),
            ],
        )
        .await;
        assert_eq!(calls.len(), 3);
        assert_eq!(result.unwrap()["matching"], true);
    }

    #[tokio::test]
    async fn stale_owner_and_read_only_namespace_never_dispatch_write() {
        let mut stale = intent("attach");
        stale.expected_owner = Some("different".into());
        let empty = catalog(namespace(4, json!({}), json!({}), json!({})));
        let (result, calls) = exercise(stale, [("settings/describe", Ok(empty.clone()))]).await;
        assert!(result.is_err());
        assert_eq!(calls.len(), 1);
        let mut read_only = empty;
        read_only["writable"] = json!(false);
        let (result, calls) =
            exercise(intent("attach"), [("settings/describe", Ok(read_only))]).await;
        assert!(result.is_err());
        assert_eq!(calls.len(), 1);
    }

    #[tokio::test]
    async fn ordinary_editor_keeps_its_native_revision_and_response_contract() {
        let mut calls = 0;
        let result=management("mcp_upsert",&json!({"name":"example","config":{"command":"server"},"replaceExisting":false,"expectedRevision":3}),|method,_|{
            calls+=1;assert_eq!(method,"settings/describe");
            std::future::ready(Ok(catalog(namespace(4,json!({}),json!({}),json!({})))))
        }).await;
        assert!(result.is_err());
        assert_eq!(calls, 1);
    }
}
