//! Automatic reconciliation of app-owned definitions through the existing catalog lock.
use super::*;
use std::collections::HashMap;
use crate::session_runtime::shared_mcp_native::{VIDEO_BUILTIN_ID,NOVEL_BUILTIN_ID,workflow_builtin_name};

// Reserved only for built-in registration. Old UUIDs are not provenance.
pub(super) const BROWSER_ID: &str = "f418162530144069bc0b5933a3247ea2";
pub(super) fn reserved_id(id:&str)->bool{
    matches!(id,BROWSER_ID|VIDEO_BUILTIN_ID|NOVEL_BUILTIN_ID)
}
pub(super) fn system_identity(def:&Value)->bool{
    let id=def["id"].as_str().unwrap_or_default();
    let name=def["name"].as_str().unwrap_or_default();
    builtin_endpoint(def)&&(id==BROWSER_ID&&name=="web_preview_mcp"||workflow_builtin_name(id,name).is_some())
}
pub(super) fn workflow_identity(def:&Value)->bool{
    system_identity(def)&&workflow_builtin_name(def["id"].as_str().unwrap_or_default(),def["name"].as_str().unwrap_or_default()).is_some()
}

#[derive(Default)]
pub(in super::super) struct BuiltinReceipts(HashMap<(String, String, String, Target), Receipt>);
struct Receipt {
    epoch: String,
    transport: Value,
    grant: String,
    value: Value,
}

fn builtin_endpoint(def: &Value) -> bool {
    let path = match def["name"].as_str() {
        Some("web_preview_mcp") => "/web-preview",
        Some("agclio-video") => "/api/mcp/video",
        Some("agclio-novel-memory") => "/api/mcp/novel-memory",
        _ => return false,
    };
    valid_transport(def)
        && def["url"]
            .as_str()
            .and_then(|raw| url::Url::parse(raw).ok())
            .is_some_and(|url| {
                url.scheme() == "http"
                    && url.host_str() == Some("127.0.0.1")
                    && url.port_or_known_default().is_some()
                    && url.path() == path
                    && url.query().is_none()
                    && url.fragment().is_none()
            })
}

fn matching_record(
    catalog: &Value,
    id: &str,
    desired: Option<&Value>,
) -> Result<Option<usize>, Failure> {
    let existing = index(catalog, id);
    if let Some(i) = existing {
        if !system_identity(&catalog[i])
            || desired.is_some_and(|def| def["name"] != catalog[i]["name"])
        {
            return Err(CONFLICT);
        }
    }
    if let Some(def) = desired {
        let name = def["name"].as_str().ok_or(INVALID)?;
        if catalog
            .as_array()
            .into_iter()
            .flatten()
            .enumerate()
            .any(|(i, old)| {
                Some(i) != existing
                    && (old["name"]
                        .as_str()
                        .is_some_and(|old| old.eq_ignore_ascii_case(name))
                        || old["url"] == def["url"])
            })
        {
            return Err(CONFLICT);
        }
    }
    Ok(existing)
}

fn native_grant(profile: &str, runtime: &str, target: &Target) -> String {
    format!(
        "{}|{}",
        scope_prefix(profile, runtime),
        target.provider.as_str().to_ascii_uppercase()
    )
}

fn acp_grant(profile: &str, runtime: &str) -> String {
    format!("{runtime}|ACP|profile:{profile}")
}

// The existing catalog stores a single URL per record. A rotation must not
// overwrite other profiles/runtimes or an AGY workspace's native configuration.
fn rotation_targets(
    def: &Value,
    profile: &str,
    runtime: &str,
    targets: &[Target],
) -> Result<Vec<Target>, Failure> {
    if def["targetScopes"]
        .as_array()
        .into_iter()
        .flatten()
        .any(|scope| {
            scope["enabled"] == true
                && (scope["profile"] != profile || scope["runtimeId"] != runtime)
        })
    {
        return Err(CONFLICT);
    }
    let acp = acp_grant(profile, runtime);
    let legacy = format!("{runtime}|ACP");
    let mut out = Vec::new();
    for grant in def["assignments"].as_array().into_iter().flatten() {
        let grant = grant.as_str().ok_or(CONFLICT)?;
        if grant == acp || (profile == "default" && grant == legacy) {
            continue;
        }
        let target = targets
            .iter()
            .find(|t| {
                t.provider != ProviderId::Acp
                    && t.workspace.is_none()
                    && native_grant(profile, runtime, t) == grant
            })
            .ok_or(CONFLICT)?;
        if !out.contains(target) {
            out.push(target.clone());
        }
    }
    Ok(out)
}

fn native_request(request: &Manage, target: &Target, enabled: bool) -> NativeAssignment {
    NativeAssignment {
        profile: request.profile.clone(),
        runtime_id: request.runtime_id.clone(),
        provider: target.provider,
        id: request.id.clone(),
        operation: "assign".into(),
        enabled,
        workspace: target.workspace.clone(),
        revision: None,
        replacement: None,
        target_path: None,
        builtin_global: true,
    }
}

fn transport(def: &Value) -> Value {
    json!([def["url"], def["credential_v1"]])
}

fn result_row(target: &Target, result: Result<Value, Failure>) -> Value {
    let mut row = match result {
        Ok(value) => json!({"state":value["state"],"enabled":value["enabled"]}),
        Err((status, message)) => {
            json!({"state":failure_state(status),"enabled":null,"error":message})
        }
    };
    row["provider"] = json!(target.provider);
    row["workspace"] = json!(target.workspace);
    row
}

pub(super) async fn reconcile(state: &Catalog, request: Manage) -> Result<Value, Failure> {
    if request.owner_epoch.is_empty()
        || request.owner_epoch.len() > 512
        || request.targets.is_empty()
        || request.targets.iter().any(|t| t.workspace.is_some())
    {
        return Err(INVALID);
    }
    let (mut catalog, mut revision) = load(&state.path).map_err(|_| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            "Cannot read shared MCP catalog",
        )
    })?;
    if revision != request.revision {
        return Err((StatusCode::CONFLICT, "Shared MCP catalog changed; reload"));
    }
    let desired = if request.definition.is_null() {
        None
    } else {
        let def = request.definition.clone();
        if !builtin_endpoint(&def)
            || def["id"].as_str() != Some(request.id.as_str())
            || def["assignments"].as_array().is_some_and(|a| !a.is_empty())
            || !no_target_scopes(&def)
        {
            return Err(INVALID);
        }
        if !system_identity(&def) {
            return Err(CONFLICT);
        }
        Some(def)
    };

    // The host only omits the definition when its actual URL and headers
    // already match. The reserved system ID and exact endpoint are the
    // existing provenance contract; the catalog schema has no "builtin" field.
    // Older arbitrary IDs have no provenance: inspect their existing grants
    // only, never claim the entry or add a grant to it.
    let legacy = index(&catalog, &request.id).filter(|&i| {
        desired.is_none() && !reserved_id(&request.id) && builtin_endpoint(&catalog[i])
    });
    let existing = match legacy {
        Some(i) => Some(i),
        None => matching_record(&catalog, &request.id, desired.as_ref())?,
    };
    let i = match (existing, desired) {
        (Some(i), Some(mut desired)) if transport(&catalog[i]) != transport(&desired) => {
            let owned = rotation_targets(
                &catalog[i],
                &request.profile,
                &request.runtime_id,
                &request.targets,
            )?;
            for target in owned {
                // Existing compare/observe/detach path. Stop on a missing receipt;
                // a later owner event re-reads whether each exact grant is still present.
                apply_native_assignment(
                    state,
                    &native_request(&request, &target, false),
                    &mut catalog,
                    &mut revision,
                )
                .await?;
            }
            desired["assignments"] = catalog[i]["assignments"].clone();
            if let Some(scopes) = catalog[i].get("targetScopes") {
                desired["targetScopes"] = scopes.clone();
            }
            let mut next = catalog.clone();
            next[i] = desired;
            commit_catalog(state, &mut catalog, &mut revision, next)?;
            i
        }
        (Some(i), _) => i,
        (None, Some(def)) => {
            let mut next = catalog.clone();
            let list = next.as_array_mut().ok_or(INVALID)?;
            let i = list.len();
            list.push(def);
            commit_catalog(state, &mut catalog, &mut revision, next)?;
            i
        }
        (None, None) => return Err((StatusCode::NOT_FOUND, "Shared MCP not found")),
    };
    let mut rows = Vec::new();
    for target in &request.targets {
        let result = if target.provider == ProviderId::Acp {
            let key = acp_grant(&request.profile, &request.runtime_id);
            let old = format!("{}|ACP", request.runtime_id);
            if granted(&catalog[i], &key)
                || (request.profile == "default" && granted(&catalog[i], &old))
            {
                Ok(json!({"state":"NEXT_SESSION","enabled":true}))
            } else if legacy.is_some() {
                Err(CONFLICT)
            } else {
                let mut next = catalog.clone();
                set_grant(&mut next[i], &key, true);
                remember_target(
                    &mut next[i],
                    &request.profile,
                    &request.runtime_id,
                    target,
                    true,
                );
                commit_catalog(state, &mut catalog, &mut revision, next)
                    .map(|()| json!({"state":"NEXT_SESSION","enabled":true}))
            }
        } else {
            let key = (
                request.id.clone(),
                request.profile.clone(),
                request.runtime_id.clone(),
                target.clone(),
            );
            let source = transport(&catalog[i]);
            let grant = native_grant(&request.profile, &request.runtime_id, target);
            let saved = state.builtin_receipts.lock().ok().and_then(|cache| {
                cache
                    .0
                    .get(&key)
                    .filter(|r| {
                        r.epoch == request.owner_epoch
                            && r.transport == source
                            && r.grant == grant
                            && granted(&catalog[i], &grant)
                    })
                    .map(|r| r.value.clone())
            });
            if let Some(value) = saved {
                Ok(value)
            } else if legacy.is_some() && !granted(&catalog[i], &grant) {
                Err(CONFLICT)
            } else {
                let mut native = native_request(&request, target, true);
                if legacy.is_some() {
                    native.operation = "inspect".into();
                }
                let result =
                    apply_native_assignment(state, &native, &mut catalog, &mut revision).await;
                if let Ok(value) = &result {
                    if value["state"] == "ASSIGNED"
                        && value["nativeScope"] == false
                        && value["enabled"] != false
                    {
                        if let Ok(mut cache) = state.builtin_receipts.lock() {
                            if cache.0.len() >= 1024 && !cache.0.contains_key(&key) {
                                cache.0.clear();
                            }
                            cache.0.insert(
                                key,
                                Receipt {
                                    epoch: request.owner_epoch.clone(),
                                    transport: source,
                                    grant,
                                    value: value.clone(),
                                },
                            );
                        }
                    }
                }
                result
            }
        };
        rows.push(result_row(target, result));
    }
    Ok(json!({"success":true,"revision":revision,"results":rows}))
}

#[cfg(test)]
mod tests {
    use super::*;
    const ID: &str = BROWSER_ID;
    const LEGACY_ID: &str = "edededededededededededededededed";

    fn record(name: &str, url: &str, owned: bool) -> Value {
        json!({"id":if owned {ID} else {LEGACY_ID},"name":name,"url":url,"assignments":[]})
    }

    #[test]
    fn builtins_validate_the_exact_local_contract() {
        assert!(builtin_endpoint(&record(
            "web_preview_mcp",
            "http://127.0.0.1:12121/web-preview",
            true
        )));
        for url in [
            "https://example.invalid/web-preview",
            "http://127.0.0.1:12121/web-preview?other=true",
            "http://127.0.0.1:12121/api/mcp/video",
            "http://user@127.0.0.1:12121/web-preview",
        ] {
            assert!(!builtin_endpoint(&record("web_preview_mcp", url, true)));
        }
    }

    #[test]
    fn a_same_name_or_endpoint_without_provenance_cannot_be_claimed() {
        let desired = record(
            "web_preview_mcp",
            "http://127.0.0.1:12121/web-preview",
            true,
        );
        let legacy = record(
            "web_preview_mcp",
            "http://127.0.0.1:12121/web-preview",
            false,
        );
        assert!(matching_record(&json!([legacy]), ID, Some(&desired)).is_err());
        let mut same_endpoint = record(
            "my_external_mcp",
            "http://127.0.0.1:12121/web-preview",
            false,
        );
        same_endpoint["id"] = json!("abababababababababababababababab");
        assert!(matching_record(&json!([same_endpoint]), ID, Some(&desired)).is_err());
        assert_eq!(
            matching_record(&json!([desired.clone()]), ID, Some(&desired)).unwrap(),
            Some(0)
        );
        assert_eq!(
            matching_record(&json!([]), ID, Some(&desired)).unwrap(),
            None
        );
    }

    #[test]
    fn rotating_one_endpoint_never_detaches_foreign_or_unrequested_targets() {
        let mut original = record(
            "web_preview_mcp",
            "http://127.0.0.1:12121/web-preview",
            true,
        );
        let claude = Target {
            provider: ProviderId::Claude,
            workspace: None,
        };
        let acp = Target {
            provider: ProviderId::Acp,
            workspace: None,
        };
        let agy = Target {
            provider: ProviderId::Agy,
            workspace: Some("/other".into()),
        };
        let targets = vec![claude, acp, agy];
        original["assignments"] = json!([
            "profile:work@r|CLAUDE",
            "r|ACP|profile:work",
            "profile:work@r|AGY|native|/other/.agents/mcp_config.json"
        ]);
        assert!(rotation_targets(&original, "work", "r", &targets).is_err());
        original["assignments"] = json!([
            "profile:work@r|CLAUDE",
            "r|ACP|profile:work",
            "r|ACP|profile:foreign"
        ]);
        assert!(rotation_targets(&original, "work", "r", &targets).is_err());
        original["assignments"] = json!(["profile:work@r|CLAUDE", "r|ACP|profile:work"]);
        assert!(rotation_targets(&original, "work", "r", &targets[1..]).is_err());
        assert_eq!(
            rotation_targets(&original, "work", "r", &targets).unwrap(),
            vec![targets[0].clone()]
        );
    }

    fn request(path: &Path, profile: &str, body: Value, targets: Vec<Target>) -> Manage {
        Manage {
            revision: load(path).unwrap().1,
            profile: profile.into(),
            runtime_id: "r".into(),
            id: ID.into(),
            operation: "reconcileBuiltin".into(),
            definition: body,
            targets,
            owner_epoch: "owner-1".into(),
        }
    }

    #[tokio::test]
    async fn an_unavailable_native_target_does_not_repeat_or_block_an_acp_grant() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("shared-mcp.json");
        let state = Catalog {
            path: path.clone(),
            lock: Default::default(),
            broker: None,
            runtime: None,
            builtin_receipts: Default::default(),
        };
        let targets = vec![
            Target {
                provider: ProviderId::Claude,
                workspace: None,
            },
            Target {
                provider: ProviderId::Acp,
                workspace: None,
            },
        ];
        let original = record(
            "web_preview_mcp",
            "http://127.0.0.1:12121/web-preview",
            true,
        );
        let mut headers = HeaderMap::new();
        headers.insert("x-agclio-persistence-environment", "work".parse().unwrap());
        let value = run_manage(
            &state,
            &headers,
            request(&path, "work", original, targets.clone()),
        )
        .await
        .unwrap();
        assert_eq!(value["results"][0]["state"], "UNAVAILABLE");
        assert_eq!(value["results"][1]["state"], "NEXT_SESSION");
        let before = fs::metadata(&path).unwrap();
        let again = run_manage(
            &state,
            &headers,
            request(&path, "work", Value::Null, targets.clone()),
        )
        .await
        .unwrap();
        assert_eq!(again["revision"], value["revision"]);
        assert_eq!(
            fs::metadata(&path).unwrap().ino(),
            before.ino(),
            "unchanged ACP does not rewrite catalog"
        );

        let replacement = record(
            "web_preview_mcp",
            "http://127.0.0.1:21212/web-preview",
            true,
        );
        run_manage(
            &state,
            &headers,
            request(&path, "work", replacement, targets),
        )
        .await
        .unwrap();
        let (catalog, _) = load(&path).unwrap();
        assert_eq!(catalog[0]["url"], "http://127.0.0.1:21212/web-preview");
        assert_eq!(catalog[0]["id"], ID);
        assert_eq!(select_acp(&catalog, "work", "r").len(), 1);
        assert!(select_acp(&catalog, "other", "r").is_empty());
    }

    #[tokio::test]
    async fn a_receipt_only_skips_probe_for_its_exact_endpoint_and_owner_epoch() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("shared-mcp.json");
        let state = Catalog {
            path: path.clone(),
            lock: Default::default(),
            broker: None,
            runtime: None,
            builtin_receipts: Default::default(),
        };
        let target = Target {
            provider: ProviderId::Claude,
            workspace: None,
        };
        let grant = native_grant("work", "r", &target);
        let mut def = record(
            "web_preview_mcp",
            "http://127.0.0.1:12121/web-preview",
            true,
        );
        set_grant(&mut def, &grant, true);
        let mut headers = HeaderMap::new();
        headers.insert("x-agclio-persistence-environment", "work".parse().unwrap());
        fs::write(&path, serde_json::to_vec(&json!([def.clone()])).unwrap()).unwrap();
        state.builtin_receipts.lock().unwrap().0.insert(
            (ID.into(), "work".into(), "r".into(), target.clone()),
            Receipt {
                epoch: "owner-1".into(),
                transport: transport(&def),
                grant,
                value: json!({"state":"ASSIGNED","enabled":null}),
            },
        );
        let previous = request(&path, "work", Value::Null, vec![target.clone()]);
        let next = run_manage(&state, &headers, previous).await.unwrap();
        assert_eq!(next["results"][0]["state"], "ASSIGNED");
        let mut new_owner = request(&path, "work", Value::Null, vec![target]);
        new_owner.owner_epoch = "owner-2".into();
        let value = run_manage(&state, &headers, new_owner).await.unwrap();
        assert_eq!(value["results"][0]["state"], "UNAVAILABLE");
    }

    #[tokio::test]
    async fn workflow_builtins_use_one_catalog_row_and_native_name_without_claiming_legacy(){
        for (id,name,path_suffix) in [
            ("faa251600787472fa5d342fbbf9c9643","agclio-video","/api/mcp/video"),
            ("00158c259e5743aeb1b6a8dccce0509f","agclio-novel-memory","/api/mcp/novel-memory"),
        ] {
            let tmp=tempfile::tempdir().unwrap();let path=tmp.path().join("shared-mcp.json");
            let state=Catalog{path:path.clone(),lock:Default::default(),broker:None,runtime:None,builtin_receipts:Default::default()};
            let mut headers=HeaderMap::new();headers.insert("x-agclio-persistence-environment","work".parse().unwrap());
            let def=json!({"id":id,"name":name,"url":format!("http://127.0.0.1:12121{path_suffix}"),"assignments":[]});
            let target=Target{provider:ProviderId::Acp,workspace:None};
            let req=|body:Value|{let mut req=request(&path,"work",body,vec![target.clone()]);req.id=id.into();req};
            let mut spoofed=req(def.clone());spoofed.operation="add".into();spoofed.owner_epoch=String::new();
            assert!(run_manage(&state,&headers,spoofed).await.is_err(),"ordinary user registration cannot manufacture a system ID");
            let mut wrong=def.clone();wrong["url"]=json!("http://127.0.0.1:12121/mcp");
            assert!(run_manage(&state,&headers,req(wrong)).await.is_err());
            assert!(load(&path).unwrap().0.as_array().unwrap().is_empty());
            let created=run_manage(&state,&headers,req(def.clone())).await.unwrap();
            assert_eq!(created["results"][0]["state"],"NEXT_SESSION");
            let again=run_manage(&state,&headers,req(Value::Null)).await.unwrap();
            assert_eq!(created["revision"],again["revision"]);
            let catalog=load(&path).unwrap().0;
            assert_eq!(catalog.as_array().unwrap().len(),1);
            let wire=merge_acp_servers(vec![json!({"name":name,"type":"http","url":def["url"]})],&select_acp(&catalog,"work","r"),2);
            assert_eq!(wire.len(),1,"native ACP config wins by canonical name");
            let aliased=merge_acp_servers(vec![json!({"name":"legacy-native-alias","type":"http","url":def["url"]})],&select_acp(&catalog,"work","r"),2);
            assert_eq!(aliased.len(),1,"exact native endpoint under a different name is not duplicated");
            let role=merge_acp_servers(vec![json!({"name":"role-limited","type":"http","url":def["url"],"headers":[{"name":"X-Agclio-Novel-Role","value":"review"}]})],&select_acp(&catalog,"work","r"),2);
            assert_eq!(role.len(),1,"a scoped native role takes precedence over public auto-injection");assert_eq!(role[0]["headers"][0]["value"],"review");
            let mut legacy=def.clone();legacy["id"]=json!(LEGACY_ID);
            fs::write(&path,serde_json::to_vec(&json!([legacy])).unwrap()).unwrap();
            let original=fs::read(&path).unwrap();
            assert!(run_manage(&state,&headers,req(def.clone())).await.is_err());
            let mut existing=req(Value::Null);existing.id=LEGACY_ID.into();
            assert_eq!(run_manage(&state,&headers,existing).await.unwrap()["results"][0]["state"],"CONFLICT");
            assert_eq!(fs::read(&path).unwrap(),original);
        }
    }

    #[tokio::test]
    async fn system_created_id_can_bind_new_scope_without_claiming_legacy_or_rewriting_fields(){
        let tmp=tempfile::tempdir().unwrap();let path=tmp.path().join("shared-mcp.json");
        let state=Catalog{path:path.clone(),lock:Default::default(),broker:None,runtime:None,builtin_receipts:Default::default()};
        let target=Target{provider:ProviderId::Acp,workspace:None};
        let mut headers=HeaderMap::new();headers.insert("x-agclio-persistence-environment","work".parse().unwrap());
        let mut desired=record("web_preview_mcp","http://127.0.0.1:12121/web-preview",true);
        desired["env"]=json!({});desired["command"]=json!([]);
        let created=run_manage(&state,&headers,request(&path,"work",desired,vec![target.clone()])).await.unwrap();
        assert_eq!(created["results"][0]["state"],"NEXT_SESSION");
        headers.insert("x-agclio-persistence-environment","personal".parse().unwrap());
        let again=run_manage(&state,&headers,request(&path,"personal",Value::Null,vec![target.clone()])).await.unwrap();
        assert_eq!(again["results"][0]["state"],"NEXT_SESSION");
        let (catalog,_)=load(&path).unwrap();
        assert_eq!(catalog.as_array().unwrap().len(),1);assert_eq!(catalog[0]["env"],json!({}));assert_eq!(catalog[0]["command"],json!([]));
        assert_eq!(select_acp(&catalog,"work","r").len(),1);assert_eq!(select_acp(&catalog,"personal","r").len(),1);
        let old=record("web_preview_mcp","http://127.0.0.1:12121/web-preview",false);
        fs::write(&path,serde_json::to_vec(&json!([old])).unwrap()).unwrap();let before=fs::read(&path).unwrap();
        let mut legacy=request(&path,"personal",Value::Null,vec![target]);legacy.id=LEGACY_ID.into();
        let receipt=run_manage(&state,&headers,legacy).await.unwrap();
        assert_eq!(receipt["results"][0]["state"],"CONFLICT");
        assert_eq!(fs::read(&path).unwrap(),before);
    }

    #[tokio::test]
    async fn an_exact_legacy_endpoint_is_read_only_and_a_rotated_one_is_rejected() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("shared-mcp.json");
        let state = Catalog {
            path: path.clone(),
            lock: Default::default(),
            broker: None,
            runtime: None,
            builtin_receipts: Default::default(),
        };
        let target = Target {
            provider: ProviderId::Acp,
            workspace: None,
        };
        let mut legacy = record(
            "web_preview_mcp",
            "http://127.0.0.1:12121/web-preview",
            false,
        );
        set_grant(&mut legacy, &acp_grant("work", "r"), true);
        fs::write(&path, serde_json::to_vec(&json!([legacy])).unwrap()).unwrap();
        let before = fs::read(&path).unwrap();
        let mut headers = HeaderMap::new();
        headers.insert("x-agclio-persistence-environment", "work".parse().unwrap());
        let mut same = request(&path, "work", Value::Null, vec![target.clone()]);
        same.id = LEGACY_ID.into();
        let value = run_manage(&state, &headers, same).await.unwrap();
        assert_eq!(value["results"][0]["state"], "NEXT_SESSION");
        let replacement = record(
            "web_preview_mcp",
            "http://127.0.0.1:21212/web-preview",
            true,
        );
        let rotated = request(&path, "work", replacement, vec![target]);
        assert!(run_manage(&state, &headers, rotated).await.is_err());
        assert_eq!(fs::read(&path).unwrap(), before);
    }
}
