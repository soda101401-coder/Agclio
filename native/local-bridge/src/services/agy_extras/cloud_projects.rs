//! Existing AGY Cloud project CRUD, all through the selected native Hub.
use super::{generate_ephemeral_id, reply_err, reply_msg_code, reply_ok, resolve_profile, ensure_hub_for_profile, AgyExtrasState, HubQuery, REMOTE_BACKEND, RPC_TIMEOUT};
use crate::{agy_hub_host::{CloudHubOwner, LiveHubEndpoint}, agy_hub_rpc::{unary_rpc, unary_rpc_with_body}};
use axum::{extract::{Query, State}, http::{HeaderMap, StatusCode}, response::Response, Json};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{collections::{BTreeMap, BTreeSet}, sync::OnceLock};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct Owner {
    host: String, runtime_id: String, generation: u64, profile: String, account: String,
}
fn owner(lease: &CloudHubOwner) -> Owner {
    static HOST: OnceLock<String> = OnceLock::new();
    Owner { host: HOST.get_or_init(generate_ephemeral_id).clone(), runtime_id: lease.endpoint.runtime_id.clone(),
        generation: lease.endpoint.generation, profile: lease.endpoint.profile.clone(), account: lease.account.clone() }
}

#[derive(Debug, Default, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default, rename_all = "camelCase")]
struct RemoteResource {
    #[serde(rename = "type")] kind: String,
    resource_id: String, display_name: String, icon_url: String, url: String, is_private: bool, default_branch: String,
}
type ResourceKey = (String, String);
impl RemoteResource {
    fn key(&self) -> ResourceKey { (self.kind.clone(), self.resource_id.clone()) }
    fn valid(&self) -> bool { !self.kind.trim().is_empty() && !self.resource_id.trim().is_empty() }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Command {
    owner: Owner,
    #[serde(flatten)]
    action: Action,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "camelCase", rename_all_fields = "camelCase")]
enum Action {
    Create { project_id: String, name: String, resources: Vec<RemoteResource> },
    Rename { project_id: String, name: String },
    Delete { project_id: String },
    Resources { project_id: String, baseline: Vec<RemoteResource>, selected: Vec<RemoteResource> },
}
impl Action {
    fn id(&self) -> &str { match self { Self::Create { project_id, .. } | Self::Rename { project_id, .. }
        | Self::Delete { project_id } | Self::Resources { project_id, .. } => project_id } }
}

fn resource_map(items: &[RemoteResource]) -> Result<BTreeMap<ResourceKey, RemoteResource>, String> {
    if items.len() > 2000 || items.iter().any(|item| !item.valid()) { return Err("Invalid native project resource descriptor".into()); }
    let map: BTreeMap<_,_> = items.iter().map(|item| (item.key(), item.clone())).collect();
    if map.len() != items.len() { return Err("Duplicate native project resource identity".into()); }
    Ok(map)
}
fn resource_rows(project: &Value) -> Result<Vec<Value>, String> {
    match project.pointer("/projectResources/resources") {
        None | Some(Value::Null) => Ok(Vec::new()),
        Some(Value::Array(rows)) => Ok(rows.clone()),
        _ => Err("Invalid native project resources".into()),
    }
}
fn remote_resources(project: &Value) -> Result<Vec<RemoteResource>, String> {
    let items = resource_rows(project)?.iter().filter_map(|row| row.get("remoteResource"))
        .map(|item| serde_json::from_value(item.clone()).map_err(|_| "Invalid native project resource descriptor".to_owned()))
        .collect::<Result<Vec<_>,_>>()?;
    resource_map(&items)?;
    Ok(items)
}
fn read_project(id: &str, response: Value) -> Result<Value, String> {
    let project = response.get("project").filter(|p| p.is_object()).ok_or_else(||
        response["errorMessage"].as_str().filter(|s| !s.is_empty()).unwrap_or("Native project was not found").to_owned())?;
    if project["id"] != id || !(project["backendType"] == REMOTE_BACKEND || project["backendType"] == 2) {
        return Err("Native project identity or backend changed".into());
    }
    Ok(project.clone())
}

fn project_dto(project: &Value) -> Result<Value, String> {
    let resources = remote_resources(project)?;
    let repository = resources.iter().find(|r| r.kind.to_lowercase().contains("github"));
    let url = repository.and_then(|r| if !r.url.is_empty() { Some(r.url.as_str()) } else if r.resource_id.starts_with("https://") { Some(r.resource_id.as_str()) } else { None });
    let branch = repository.and_then(|r| (!r.default_branch.is_empty()).then_some(r.default_branch.as_str()));
    let environment_ids: Vec<&str> = project.pointer("/environments/environments").and_then(Value::as_array)
        .into_iter().flatten().filter_map(|e| e["id"].as_str()).collect();
    Ok(json!({"id":project["id"],"name":project["name"].as_str().unwrap_or(""),
        "resources":resources,"repositoryUrl":url,"defaultBranch":branch,"environmentIds":environment_ids}))
}

async fn read(ep: &LiveHubEndpoint, method: &str, body: Value) -> Result<Value, String> {
    unary_rpc_with_body(&ep.base_url, ep.framed_header.clone(), &ep.csrf, method, &body, RPC_TIMEOUT).await
}
async fn ids(ep: &LiveHubEndpoint) -> Result<Vec<String>, String> {
    let response = read(ep, "ListProjects", json!({"backend":REMOTE_BACKEND})).await?;
    if !response.is_object() { return Err("Invalid native project list".into()); }
    let rows = match response.get("projectIds") {
        None => Vec::new(), Some(Value::Array(rows)) => rows.clone(), _ => return Err("Invalid native project IDs".into()),
    };
    let ids = rows.iter().map(|v| v.as_str().filter(|x| !x.trim().is_empty()).map(str::to_owned)
        .ok_or_else(|| "Invalid native project ID".to_owned())).collect::<Result<Vec<_>,_>>()?;
    if ids.iter().collect::<BTreeSet<_>>().len() != ids.len() { return Err("Duplicate native project IDs".into()); }
    Ok(ids)
}
async fn project(ep: &LiveHubEndpoint, id: &str) -> Result<Value, String> {
    read_project(id, read(ep, "ReadProject", json!({"id":id})).await?)
}
/// Revalidate a selected project against the current native account. A receipt's
/// old generation may have slept; the actual live lease and native ReadProject own creation.
pub(crate) async fn verify_creation(lease: &CloudHubOwner, expected: &Value, project_id: &str) -> Result<(), String> {
    if !expected.is_null() {
        let expected: Owner = serde_json::from_value(expected.clone()).map_err(|_| "Invalid AGY cloud project owner".to_owned())?;
        let current = owner(lease);
        if expected.runtime_id != current.runtime_id || expected.profile != current.profile || expected.account != current.account {
            return Err("AGY cloud project owner changed; select the project again".into());
        }
    }
    project(&lease.endpoint, project_id).await?;
    lease.verify().await
}

async fn inventory(ep: &LiveHubEndpoint) -> Result<Vec<Value>, String> {
    let mut rows = Vec::new();
    for id in ids(ep).await? {
        rows.push(project_dto(&project(ep, &id).await?)?);
    }
    Ok(rows)
}

fn uncertain(err: String) -> String { format!("Native project mutation outcome unconfirmed; refresh before retrying: {err}") }

async fn write(ep: &LiveHubEndpoint, account: &str, method: &str, body: Value) -> Result<(), String> {
    if CloudHubOwner::account_at(ep).await? != account {
        return Err("AGY cloud account changed before mutation".into());
    }
    unary_rpc(&ep.base_url, ep.framed_header.clone(), &ep.csrf, method, &body, RPC_TIMEOUT).await.map_err(uncertain)?;
    Ok(())
}

fn edit_resources(mut current: Value, baseline: &[RemoteResource], selected: &[RemoteResource]) -> Result<(Value,BTreeSet<ResourceKey>,BTreeSet<ResourceKey>),String> {
    let before = resource_map(baseline)?;
    let desired = resource_map(selected)?;
    let existing = resource_map(&remote_resources(&current)?)?;
    let removals: BTreeSet<_> = before.keys().filter(|key| !desired.contains_key(*key)).cloned().collect();
    let additions: BTreeSet<_> = desired.keys().filter(|key| !before.contains_key(*key)).cloned().collect();
    if removals.iter().any(|key| existing.get(key) != before.get(key)) { return Err("Native project resource changed; refresh before editing".into()); }
    let mut retained = Vec::new();
    for row in resource_rows(&current)? {
        let key = row.get("remoteResource").map(|r| serde_json::from_value::<RemoteResource>(r.clone())).transpose()
            .map_err(|_| "Invalid native project resource".to_owned())?.map(|r| r.key());
        if !key.is_some_and(|k| removals.contains(&k)) { retained.push(row); }
    }
    for key in additions.iter().filter(|key| !existing.contains_key(*key)) {
        retained.push(json!({"remoteResource":desired[key]}));
    }
    if !removals.is_empty() || additions.iter().any(|key| !existing.contains_key(key)) {
        if current["projectResources"].is_null() { current["projectResources"] = json!({}); }
        current["projectResources"]["resources"] = json!(retained);
    }
    Ok((current, removals, additions))
}
fn confirmed_resources(project: &Value, removals: &BTreeSet<ResourceKey>, additions: &BTreeSet<ResourceKey>) -> Result<(), String> {
    let actual = resource_map(&remote_resources(project)?)?;
    if removals.iter().any(|key| actual.contains_key(key)) || additions.iter().any(|key| !actual.contains_key(key)) {
        return Err("Project resources are not confirmed by native Hub".into());
    }
    Ok(())
}
fn canonical_uuid(id: &str) -> bool {
    id.len() == 36 && id.bytes().enumerate().all(|(i,b)| if [8,13,18,23].contains(&i) { b == b'-' } else { b.is_ascii_digit() || (b'a'..=b'f').contains(&b) })
}
async fn apply(ep: &LiveHubEndpoint, account: &str, action: Action) -> Result<String, String> {
    let id = action.id().to_owned();
    if id.trim().is_empty() || id.len() > 512 { return Err("Invalid cloud project ID".into()); }
    match action {
        Action::Create { name, resources, .. } => {
            if !canonical_uuid(&id) || name.trim().is_empty() { return Err("Invalid cloud project create intent".into()); }
            let desired = resource_map(&resources)?;
            if !ids(ep).await?.contains(&id) {
                write(ep,account,"CreateProject",json!({"backend":REMOTE_BACKEND,"project":{"id":id,"name":name,
                    "backendType":REMOTE_BACKEND,"projectResources":{"resources":resources.iter().map(|r|json!({"remoteResource":r})).collect::<Vec<_>>()}}})).await?;
            }
            let actual = project(ep,&id).await.map_err(uncertain)?;
            if actual["name"] != name || resource_map(&remote_resources(&actual).map_err(uncertain)?).map_err(uncertain)?.keys().ne(desired.keys()) {
                return Err(uncertain("Native creation or existing ID does not match this intent".into()));
            }
        },
        Action::Rename { name, .. } => {
            if name.trim().is_empty() { return Err("Invalid cloud project name".into()); }
            let mut current = project(ep,&id).await?;
            if current["name"] != name {
                current["name"] = json!(name);
                write(ep,account,"UpdateProject",json!({"project":current,"rename":true})).await?;
            }
            if project(ep,&id).await.map_err(uncertain)?["name"] != name { return Err(uncertain("Native rename not confirmed".into())); }
        },
        Action::Delete { .. } => {
            project(ep,&id).await?;
            write(ep,account,"DeleteProject",json!({"id":id})).await?;
            if ids(ep).await.map_err(uncertain)?.contains(&id) { return Err(uncertain("Native deletion not confirmed".into())); }
        },
        Action::Resources { baseline, selected, .. } => {
            let current = project(ep,&id).await?;
            let (updated,removed,added) = edit_resources(current.clone(),&baseline,&selected)?;
            if updated != current {
                write(ep, account, "UpdateProject", json!({"project":updated})).await?;
            }
            confirmed_resources(&project(ep,&id).await.map_err(uncertain)?,&removed,&added).map_err(uncertain)?;
        },
    }
    Ok(id)
}

pub(super) async fn list(State(state): State<AgyExtrasState>, headers: HeaderMap, Query(query): Query<HubQuery>) -> Response {
    let profile = match resolve_profile(&headers) { Ok(p) => p, Err(e) => return reply_err(e) };
    let endpoint = match ensure_hub_for_profile(state.host.as_ref(), query.runtime_id.as_deref(), query.generation, Some(&profile)).await { Ok(ep)=>ep, Err(response)=>return response };
    let lease = match CloudHubOwner::acquire(Some(&endpoint.runtime_id),Some(endpoint.generation),&profile).await {
        Ok(v)=>v,Err(e)=>return reply_msg_code(StatusCode::SERVICE_UNAVAILABLE,"AGY_CLOUD_HUB_UNAVAILABLE",e),
    };
    let rows = match inventory(&lease.endpoint).await { Ok(v)=>v,Err(e)=>return reply_msg_code(StatusCode::BAD_GATEWAY,"AGY_CLOUD_INVENTORY_FAILED",e) };
    if let Err(e) = lease.verify().await { return reply_msg_code(StatusCode::CONFLICT,"AGY_CLOUD_LEASE_CONFLICT",e); }
    reply_ok(&json!({"success":true,"runtimeId":lease.endpoint.runtime_id,"owner":owner(&lease),"projects":rows}))
}

pub(super) async fn mutate(headers: HeaderMap, Json(command): Json<Command>) -> Response {
    let profile = match resolve_profile(&headers) { Ok(p) => p, Err(e) => return reply_err(e) };
    if command.owner.profile != profile { return reply_msg_code(StatusCode::CONFLICT,"AGY_CLOUD_PROFILE_CHANGED","AGY cloud profile changed"); }
    // The admitted native operation retains its lease until it settles, even if Android cancels its HTTP call.
    let result = tokio::spawn(async move {
        let lease = CloudHubOwner::acquire(Some(&command.owner.runtime_id),Some(command.owner.generation),&profile).await?;
        if owner(&lease) != command.owner { return Err("AGY cloud project owner changed; refresh before editing".to_owned()); }
        let id = apply(&lease.endpoint, &lease.account, command.action).await?;
        lease.verify().await.map_err(uncertain)?;
        Ok::<_,String>(id)
    }).await;
    match result {
        Ok(Ok(id))=>reply_ok(&json!({"success":true,"projectId":id})),
        Ok(Err(e))=>reply_msg_code(StatusCode::CONFLICT,"AGY_CLOUD_MUTATION_CONFLICT",e),
        Err(_)=>reply_msg_code(StatusCode::BAD_GATEWAY,"AGY_CLOUD_MUTATION_UNCONFIRMED","Native project mutation outcome unconfirmed; refresh before retrying"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn native_resource_edits_preserve_unrelated_rows_and_full_project() {
        let a=RemoteResource {kind:"github".into(),resource_id:"a".into(),is_private:true,..Default::default()};
        let b=RemoteResource {kind:"github".into(),resource_id:"b".into(),..Default::default()};
        let raw=json!({"id":"p","backendType":REMOTE_BACKEND,"settings":{"x":true},"projectResources":{"future":7,"resources":[
            {"folderUri":"file:///keep"},{"remoteResource":a,"future":"retained-wrapper"},{"remoteResource":{"type":"github","resourceId":"other"}}]}});
        let (edited,removed,added)=edit_resources(raw.clone(),&[a.clone()],&[b.clone()]).unwrap();
        assert_eq!(edited["settings"],raw["settings"]);
        assert_eq!(edited["projectResources"]["future"],7);
        assert_eq!(edited["projectResources"]["resources"][0],raw["projectResources"]["resources"][0]);
        assert_eq!(edited["projectResources"]["resources"][1],raw["projectResources"]["resources"][2]);
        confirmed_resources(&edited,&removed,&added).unwrap();
        let mut stale=a; stale.is_private=false;
        assert!(edit_resources(raw,&[stale],&[]).is_err());
    }
    #[test]
    fn rejected_project_is_not_projection() {
        assert!(read_project("p",json!({"errorMessage":"native error"})).is_err());
        assert!(read_project("p",json!({"project":{"id":"p","backendType":"BACKEND_TYPE_LOCAL"}})).is_err());
    }
}
