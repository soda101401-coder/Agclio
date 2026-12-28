//! Native Claude configuration/extension operations, scoped to a trusted runtime plan.
//! The CLI owns plugin lifecycle and MCP files. Never patch those files or run tools here.
use super::*;
use sha2::{Digest,Sha256};
use std::io::{Read,Write};
use std::os::unix::fs::OpenOptionsExt;

fn name(value:&str)->bool {
    !value.is_empty() && value.len()<=256 && !value.starts_with('-') &&
        value.bytes().all(|c|c.is_ascii_alphanumeric() || b"_-".contains(&c))
}
fn plugin_id(value:&str)->bool {
    !value.is_empty() && value.len()<=256 && !value.starts_with('-') &&
        value.bytes().all(|c|c.is_ascii_alphanumeric() || b"_.@-".contains(&c))
}
fn scope(value:&str)->io::Result<&str> {
    if matches!(value,"user"|"project"|"local") {Ok(value)}
    else {Err(invalid("Invalid Claude configuration scope"))}
}
fn arg(value:&str)->bool { !value.trim().is_empty() && !value.starts_with('-') && !value.contains('\0') }
fn permit(host:&ControlHost)->io::Result<tokio::sync::OwnedSemaphorePermit> {
    if *host.shutdown.borrow() {return Err(invalid("Bridge stopping"));}
    host.gate.clone().try_acquire_owned().map_err(|_|invalid("Claude management busy"))
}
fn query_permit(host:&ControlHost)->io::Result<tokio::sync::OwnedSemaphorePermit> {
    if *host.shutdown.borrow() {return Err(invalid("Bridge stopping"));}
    host.query_gate.clone().try_acquire_owned().map_err(|_|invalid("Claude query busy"))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Mcp {
    plan:Plan,
    name:String,
    scope:String,
    #[serde(default)] config:Option<Value>,
}
fn mcp_config(value:&Value)->io::Result<()> {
    let object=value.as_object().ok_or_else(||invalid("MCP configuration must be an object"))?;
    match object.get("type").and_then(Value::as_str).unwrap_or("stdio") {
        "stdio"=>{
            if !object.get("command").and_then(Value::as_str).is_some_and(arg) {
                return Err(invalid("Invalid MCP command"));
            }
            if object.contains_key("url") {return Err(invalid("MCP stdio must not contain a URL"));}
            if let Some(args)=object.get("args") {
                if !args.as_array().is_some_and(|a|a.iter().all(|v|v.as_str().is_some_and(|s|!s.contains('\0')))) {
                    return Err(invalid("Invalid MCP arguments"));
                }
            }
        }
        "http"|"sse"|"ws"=>{
            let url=object.get("url").and_then(Value::as_str).and_then(|s|url::Url::parse(s).ok())
                .ok_or_else(||invalid("Invalid MCP endpoint"))?;
            let transport=object.get("type").and_then(Value::as_str).unwrap_or("");
            if !url.username().is_empty()||url.password().is_some()||url.host_str().is_none()||
                !(if transport=="ws" {matches!(url.scheme(),"ws"|"wss")} else {matches!(url.scheme(),"http"|"https")}) {
                return Err(invalid("Invalid MCP endpoint scheme or credentials"));
            }
            if object.contains_key("command") {return Err(invalid("Remote MCP must not contain a command"));}
        }
        _=>return Err(invalid("Unsupported MCP transport")),
    }
    for key in ["env","headers"] {
        if let Some(v)=object.get(key) {
            if !v.as_object().is_some_and(|m|m.iter().all(|(k,v)|!k.is_empty() && !k.chars().any(|c|matches!(c,'\r'|'\n'|'\0')) &&
                v.as_str().is_some_and(|s|!s.chars().any(|c|matches!(c,'\r'|'\n'|'\0'))))) {
                return Err(invalid("Invalid MCP environment or headers"));
            }
        }
    }
    Ok(())
}
async fn mcp_action(host:ControlHost,action:String,req:Mcp)->io::Result<Value> {
    let _permit=permit(&host)?;
    if !name(&req.name) {return Err(invalid("Invalid MCP server name"));}
    match action.as_str() {
        "add"=>{
            let scope=scope(if req.scope.is_empty(){"user"}else{&req.scope})?;
            let config=req.config.as_ref().ok_or_else(||invalid("MCP config required"))?;
            mcp_config(config)?;
            let input=serde_json::to_vec(config)?;
            if input.len()>128*1024 {return Err(invalid("MCP configuration too large"));}
            // v2.1.327+ accepts stdin JSON. Do not fall back to exposing secrets in argv.
            let (code,_)=cli_with_input(&host,&req.plan,
                &["mcp","add-json",&req.name,"-","--scope",scope],Some(input),Duration::from_secs(60)).await?;
            if code!=0 {return Err(invalid("Native MCP add failed; check CLI version and configuration"));}
        }
        "remove"=>{
            if req.config.is_some() {return Err(invalid("Unexpected MCP configuration"));}
            let mut args=vec!["mcp","remove"];
            if !req.scope.is_empty(){args.extend(["--scope",scope(&req.scope)?]);}
            args.extend(["--",&req.name]);
            let (code,_)=cli(&host,&req.plan,&args,Duration::from_secs(60)).await?;
            if code!=0 {return Err(invalid("Native MCP removal failed"));}
        }
        _=>return Err(invalid("Unsupported MCP action")),
    }
    // Write accepted by CLI, not a health or authentication assertion.
    Ok(json!({"success":true,"refreshRequired":true,"connectionVerified":false}))
}
async fn mcp_route(State(host):State<ControlHost>,Path(action):Path<String>,Json(req):Json<Mcp>)->Response {
    outcome(tokio::spawn(mcp_action(host,action,req)).await)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Plugin {
    plan:Plan,
    #[serde(default)] plugin:String,
    scope:Option<String>,
    source:Option<String>,
    name:Option<String>,
}
fn plugin_args(action:&str,req:&Plugin)->io::Result<Vec<String>> {
    let mut args=vec!["plugin".into()];
    match action {
        "install"|"uninstall"|"enable"|"disable"|"update"=>{
            if !plugin_id(&req.plugin) {return Err(invalid("Invalid plugin identifier"));}
            args.extend([action.into(),req.plugin.clone()]);
            if let Some(s)=req.scope.as_deref() {
                args.extend(["--scope".into(),scope(s)?.into()]);
            }
            // Preserve persistent plugin data, and never accept command-source
            // install/update commands without the native explicit confirmation.
            if action=="uninstall" {args.push("--keep-data".into());}
        }
        "marketplace-add"=>{
            let source=req.source.as_deref().filter(|v|arg(v)&&v.len()<=4096)
                .ok_or_else(||invalid("Invalid marketplace source"))?;
            args.extend(["marketplace".into(),"add".into(),source.into()]);
        }
        "marketplace-remove"|"marketplace-update"=>{
            let name=req.name.as_deref().filter(|v|plugin_id(v))
                .ok_or_else(||invalid("Specific marketplace name required"))?;
            args.extend(["marketplace".into(),action.trim_start_matches("marketplace-").into(),name.into()]);
        }
        _=>return Err(invalid("Unsupported plugin action")),
    }
    Ok(args)
}
async fn plugin_action(host:ControlHost,action:String,req:Plugin)->io::Result<Value> {
    let _permit=permit(&host)?;
    let args=plugin_args(&action,&req)?;
    let refs=args.iter().map(String::as_str).collect::<Vec<_>>();
    let (code,out)=cli(&host,&req.plan,&refs,Duration::from_secs(300)).await?;
    let output=String::from_utf8_lossy(&out).into_owned();
    Ok(json!({"success":code==0,"exitCode":code,"output":output,
        "error":if code==0 {None} else {Some("Native Claude plugin command failed or requires confirmation")},
        "refreshRequired":code==0}))
}
async fn plugin_route(State(host):State<ControlHost>,Path(action):Path<String>,Json(req):Json<Plugin>)->Response {
    outcome(tokio::spawn(plugin_action(host,action,req)).await)
}
async fn plugin_list(host:&ControlHost,plan:&Plan)->io::Result<Value> {
    let (code,out)=cli(host,plan,&["plugin","list","--json","--available"],Duration::from_secs(120)).await?;
    if code!=0 {return Err(invalid("Native plugin list failed"));}
    let plugins:Value=serde_json::from_slice(&out)?;
    if !plugins["installed"].is_array()||!plugins["available"].is_array() {
        return Err(invalid("Unrecognized native plugin list schema"));
    }
    Ok(plugins)
}
async fn marketplace_list(host:&ControlHost,plan:&Plan)->io::Result<Value>{
    let (code,out)=cli(host,plan,&["plugin","marketplace","list","--json"],Duration::from_secs(60)).await?;
    if code!=0 {return Err(invalid("Native marketplace list failed"));}
    let markets:Value=serde_json::from_slice(&out)?;
    if !markets.is_array() {return Err(invalid("Unrecognized native marketplace schema"));}
    Ok(markets)
}
async fn plugins(host:ControlHost,plan:Plan)->io::Result<Value>{
    let _permit=query_permit(&host)?;
    if plan.execution_id.is_some(){return Err(invalid("Linux catalogs need separate execution records"));}
    let plugins=plugin_list(&host,&plan).await?;
    let markets=marketplace_list(&host,&plan).await?;
    Ok(json!({"success":true,"plugins":plugins,"marketplaces":markets}))
}
async fn plugin_catalog(State(host):State<ControlHost>,Path(kind):Path<String>,Json(plan):Json<Plan>)->Response{
    outcome(tokio::spawn(async move{
        let _permit=query_permit(&host)?;
        match kind.as_str(){
            "plugins"=>Ok(json!({"success":true,"plugins":plugin_list(&host,&plan).await?})),
            "marketplaces"=>Ok(json!({"success":true,"marketplaces":marketplace_list(&host,&plan).await?})),
            _=>Err(invalid("Unknown plugin catalog")),
        }
    }).await)
}
async fn plugins_route(State(host):State<ControlHost>,Json(plan):Json<Plan>)->Response {
    outcome(tokio::spawn(plugins(host,plan)).await)
}

// The selected runtime's trusted host mapping of ~/.claude or CLAUDE_CONFIG_DIR.
// No project/managed settings are merged or rewritten by this endpoint.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SettingsLocation { config_dir:PathBuf }
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SettingsPatch {
    config_dir:PathBuf,
    expected_revision:String,
    #[serde(default)]
    patch:Value,
    #[serde(default)]
    desired_settings:Option<Value>,
    #[serde(default)]
    chat_default:Option<ChatDefaultChange>,
}

#[derive(Deserialize)]
#[serde(tag="kind", rename_all="snake_case", deny_unknown_fields)]
enum ChatDefaultChange {
    Model { value: Option<String> },
    Effort { model: String, value: Option<PersistedEffort> },
}

/// The settings.json contract accepts these levels; `max` is session-only.
#[derive(serde::Serialize, Deserialize)]
#[serde(rename_all="snake_case")]
enum PersistedEffort { Low, Medium, High, Xhigh }

fn valid_model_id(model: &str) -> bool {
    model.trim() == model && model.len() <= 256 && arg(model) && !model.chars().any(char::is_control)
}

fn default_change_patch(settings: &Value, change: ChatDefaultChange) -> io::Result<Value> {
    match change {
        ChatDefaultChange::Model { value } => {
            if value.as_deref().is_some_and(|value| !valid_model_id(value)) {
                return Err(invalid("Invalid Claude model id"));
            }
            Ok(json!({ "model": value }))
        }
        ChatDefaultChange::Effort { model, value } => {
            if !valid_model_id(&model) {
                return Err(invalid("Invalid Claude model id"));
            }
            // Fail on malformed existing settings instead of overwriting a model's unknown data.
            let entries = &settings["modelSettings"];
            if !entries.is_null() && !entries.is_object() {
                return Err(invalid("Claude modelSettings must be an object"));
            }
            let entry = &entries[&model];
            if !entry.is_null() && !entry.is_object() {
                return Err(invalid("Claude model settings must be an object"));
            }
            if value.is_none() && entry.get("effortLevel").is_none() {
                return Ok(json!({}));
            }
            Ok(json!({ "modelSettings": { (model): { "effortLevel": value } } }))
        }
    }
}

fn settings_result(settings: &Value, path: &FsPath, revision: &str) -> Value {
    let effort_by_model: std::collections::BTreeMap<_,_> = settings["modelSettings"].as_object()
        .into_iter().flatten().filter_map(|(id, entry)| {
            entry["effortLevel"].as_str().map(|effort| (id, effort))
        }).collect();
    json!({
        "success":true, "settings":settings, "path":path, "revision":revision,
        "chat_defaults": {
            "model":settings["model"].as_str(),
            "effort_by_model":effort_by_model,
            "persisted_efforts":[PersistedEffort::Low,PersistedEffort::Medium,PersistedEffort::High,PersistedEffort::Xhigh],
            "effort_min_version":[2,1,251],
        },
    })
}

const SETTINGS_LIMIT:u64=2*1024*1024;
fn settings_path(dir:&FsPath)->io::Result<PathBuf> {
    if !dir.is_absolute() {return Err(invalid("Invalid Claude settings directory mapping"));}
    let dir=std::fs::canonicalize(dir)?;
    if !dir.is_dir() {return Err(invalid("Claude settings directory missing"));}
    Ok(dir.join("settings.json"))
}
fn read_settings(path:&FsPath)->io::Result<(Value,String)> {
    let f=std::fs::OpenOptions::new().read(true)
        .custom_flags(libc::O_NOFOLLOW|libc::O_NONBLOCK).open(path);
    let f=match f {
        Ok(f)=>f,
        Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok((json!({}),"missing".into())),
        Err(e)=>return Err(e),
    };
    if !f.metadata()?.is_file() {return Err(invalid("Claude settings is not a regular file"));}
    let mut bytes=Vec::new();
    f.take(SETTINGS_LIMIT+1).read_to_end(&mut bytes)?;
    if bytes.len() as u64>SETTINGS_LIMIT {return Err(invalid("Claude settings exceeds limit"));}
    let v:Value=serde_json::from_slice(&bytes)?;
    if !v.is_object() {return Err(invalid("Invalid Claude settings object"));}
    Ok((v,hex::encode(Sha256::digest(&bytes))))
}
pub(crate) fn default_permission_mode(dir: &FsPath) -> io::Result<String> {
    let (settings, _) = read_settings(&settings_path(dir)?)?;
    // Same native default behavior previously selected by the Android host.
    Ok(settings["permissions"]["defaultMode"].as_str().filter(|mode| matches!(*mode,"default" | "acceptEdits" | "plan" | "auto" | "dontAsk")).unwrap_or("default").to_owned())
}
fn patch_object(target:&mut Value,patch:&Value) {
    if let Some(p)=patch.as_object() {
        if !target.is_object() {*target=json!({});}
        let t=target.as_object_mut().expect("object");
        for (k,v) in p {
            // Null is an explicit removal; arrays are replaced, not concatenated.
            if v.is_null() {t.remove(k);}
            else {patch_object(t.entry(k.clone()).or_insert(Value::Null),v);}
        }
    } else {*target=patch.clone();}
}
// UI submits the desired object with its observed file revision. Only Rust
// resolves the native merge patch, after comparing the current revision.
fn desired_diff(old:&Value, next:&Value)->Value {
    let (Some(old),Some(next))=(old.as_object(),next.as_object()) else{return next.clone()};
    let mut out=serde_json::Map::new();
    for key in old.keys() {if !next.contains_key(key){out.insert(key.clone(),Value::Null);}}
    for (key,value) in next {
        match old.get(key) {
            Some(previous) if previous==value=>{},
            Some(previous) if previous.is_object()&&value.is_object()=>{
                let patch=desired_diff(previous,value);
                if patch.as_object().is_some_and(|p|!p.is_empty()){out.insert(key.clone(),patch);}
            }
            _=>{out.insert(key.clone(),value.clone());}
        }
    }
    Value::Object(out)
}
fn settings_write(req:SettingsPatch)->io::Result<Value> {
    let path=settings_path(&req.config_dir)?;
    let (mut settings,revision)=read_settings(&path)?;
    if revision!=req.expected_revision {return Err(invalid("Claude settings revision changed"));}
    let typed=req.chat_default.is_some()||req.desired_settings.is_some();
    let patch=match (req.patch, req.chat_default,req.desired_settings) {
        (patch, None,None) if patch.is_object() => patch,
        (Value::Null, Some(change),None) => default_change_patch(&settings, change)?,
        (Value::Null,None,Some(desired)) if desired.is_object()=>desired_diff(&settings,&desired),
        _ => return Err(invalid("Provide exactly one Claude settings change")),
    };
    if typed && patch.as_object().is_some_and(|object| object.is_empty()) {
        return Ok(settings_result(&settings,&path,&revision));
    }
    patch_object(&mut settings,&patch);
    if settings["permissions"]["defaultMode"]=="bypassPermissions" &&
        patch.get("permissions").is_some() {
        return Err(invalid("Permission bypass is not supported"));
    }
    let mut bytes=serde_json::to_vec_pretty(&settings)?;
    bytes.push(b'\n');
    if bytes.len() as u64>SETTINGS_LIMIT {return Err(invalid("Claude settings exceeds limit"));}
    let tmp=path.with_file_name(format!(".agclio-settings-{}-{}.tmp",std::process::id(),generation()));
    let mut file=std::fs::OpenOptions::new().create_new(true).write(true).mode(0o600).open(&tmp)?;
    let result=(||{
        file.write_all(&bytes)?;
        file.sync_all()?;
        drop(file);
        // Detect intervening edits. This is not a cross-process atomic compare-and-swap.
        if read_settings(&path)?.1!=revision {return Err(invalid("Claude settings changed while saving"));}
        std::fs::rename(&tmp,&path)?;
        std::fs::File::open(path.parent().ok_or_else(||invalid("Missing settings parent"))?)?.sync_all()?;
        let revision=hex::encode(Sha256::digest(&bytes));
        Ok(if typed { settings_result(&settings,&path,&revision) }
           else { json!({"success":true,"path":path,"revision":revision}) })
    })();
    if result.is_err() {let _=std::fs::remove_file(&tmp);}
    result
}
async fn settings_read(State(host):State<ControlHost>,Json(req):Json<SettingsLocation>)->Response {
    outcome(tokio::spawn(async move {
        let _permit=query_permit(&host)?;
        tokio::task::spawn_blocking(move || {
            let path=settings_path(&req.config_dir)?;
            let (settings,revision)=read_settings(&path)?;
            Ok(settings_result(&settings,&path,&revision))
        }).await.map_err(|_|invalid("Settings read stopped"))?
    }).await)
}
async fn settings_patch(State(host):State<ControlHost>,Json(req):Json<SettingsPatch>)->Response {
    outcome(tokio::spawn(async move {
        let _permit=permit(&host)?;
        tokio::task::spawn_blocking(move || settings_write(req)).await.map_err(|_|invalid("Settings write stopped"))?
    }).await)
}
fn outcome(result:Result<io::Result<Value>,tokio::task::JoinError>)->Response {
    match result {
        Ok(Ok(v))=>response(StatusCode::OK,v),
        Ok(Err(e))=>fail(StatusCode::CONFLICT,&e.to_string()),
        Err(_)=>fail(StatusCode::CONFLICT,"Claude configuration operation stopped"),
    }
}

// Remote requests carry only business fields. Trusted plan/config paths
// are resolved from the fixed deployment, never accepted from the phone.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RemoteManage { cwd:Option<PathBuf>, args:Value }

async fn remote_manage(State(host):State<ControlHost>,
    axum::Extension(config):axum::Extension<super::super::remote::Config>,
    Path(operation):Path<String>,Json(req):Json<RemoteManage>)->Response {
    let result=(||->io::Result<(Plan,Value)>{
        let plan=remote_plan(&config,req.cwd)?;
        if !req.args.is_object(){return Err(invalid("Claude management arguments must be an object"));}
        Ok((plan,req.args))
    })();
    let (plan,args)=match result{Ok(v)=>v,Err(_)=>return fail(StatusCode::BAD_REQUEST,"Invalid Claude management request")};
    match operation.as_str(){
        "settings"=>settings_read(State(host),Json(SettingsLocation{config_dir:config.config_dir})).await,
        "save-settings"|"save-chat-default"=>{
            let Some(revision)=args["expected_revision"].as_str() else{return fail(StatusCode::BAD_REQUEST,"Settings revision required")};
            let chat_default=if operation=="save-chat-default" {
                match serde_json::from_value(args["chat_default"].clone()) {
                    Ok(change)=>Some(change),
                    Err(_)=>return fail(StatusCode::BAD_REQUEST,"Invalid Claude chat default"),
                }
            } else {None};
            settings_patch(State(host),Json(SettingsPatch{config_dir:config.config_dir,expected_revision:revision.into(),patch:args["patch"].clone(),desired_settings:args.get("desired_settings").cloned(),chat_default})).await
        }
        "plugins"=>plugins_route(State(host),Json(plan)).await,
        "plugin"|"mcp-add"|"mcp-remove"=>native_config_intent(host,plan,&operation,args).await,
        _=>fail(StatusCode::NOT_FOUND,"Unsupported Claude configuration operation"),
    }
}

// Both Android and desktop submit the same semantic form. The supervisor
// supplies the actual Plan; only Rust normalizes native MCP/plugin requests.
fn mcp_intent(plan:Plan,operation:&str,args:&Value)->io::Result<(String,Mcp)> {
    let name=args["name"].as_str().ok_or_else(||invalid("MCP server name required"))?;
    let add=operation=="mcp-add";
    let scope=args["scope"].as_str().filter(|s|!s.is_empty()).unwrap_or(if add{"user"}else{""});
    let config=if add{
        let transport=args["transport"].as_str().unwrap_or("stdio");
        let mut v=json!({"type":transport});
        if transport=="stdio"{
            v["command"]=args["command"].clone();
            v["args"]=args.get("args").cloned().unwrap_or(json!([]));
            v["env"]=args.get("env").cloned().unwrap_or(json!({}));
        }else{
            v["url"]=args["url"].clone();
            v["headers"]=args.get("headers").cloned().unwrap_or(json!({}));
        }
        Some(v)
    }else{None};
    Ok((if add{"add".into()}else{"remove".into()},Mcp{plan,name:name.into(),scope:scope.into(),config}))
}
fn plugin_intent(plan:Plan,args:&Value)->io::Result<(String,Plugin)> {
    let action=args["action"].as_str().ok_or_else(||invalid("Plugin action required"))?;
    let body=&args["body"];
    if !body.is_object(){return Err(invalid("Plugin body required"));}
    let text=|key:&str|body[key].as_str().map(str::to_owned);
    Ok((action.into(),Plugin{plan,plugin:text("plugin").unwrap_or_default(),scope:text("scope"),
        source:text("source"),name:text("name")}))
}
async fn native_config_intent(host:ControlHost,plan:Plan,operation:&str,args:Value)->Response {
    if !args.is_object(){return fail(StatusCode::BAD_REQUEST,"Claude management arguments must be an object");}
    match operation {
        "plugin"=>match plugin_intent(plan,&args){
            Ok((action,req))=>plugin_route(State(host),Path(action),Json(req)).await,
            Err(e)=>fail(StatusCode::BAD_REQUEST,&e.to_string()),
        },
        "mcp-add"|"mcp-remove"=>match mcp_intent(plan,operation,&args){
            Ok((action,req))=>mcp_route(State(host),Path(action),Json(req)).await,
            Err(e)=>fail(StatusCode::BAD_REQUEST,&e.to_string()),
        },
        _=>fail(StatusCode::NOT_FOUND,"Unsupported Claude configuration operation"),
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct HostConfigIntent {plan:Plan,args:Value}
async fn host_config_intent(State(host):State<ControlHost>,Path(operation):Path<String>,Json(req):Json<HostConfigIntent>)->Response{
    native_config_intent(host,req.plan,&operation,req.args).await
}

pub(super) fn remote_routes()->Router<ControlHost>{
    Router::new().route("/api/claude/manage/config/{operation}",post(remote_manage))
}

pub(super) fn routes()->Router<ControlHost> {
    Router::new()
        .route("/api/local/claude/manage/config/{operation}",post(host_config_intent))
        .route("/api/local/claude/control/mcp/{action}",post(mcp_route))
        .route("/api/local/claude/control/catalog/{kind}",post(plugin_catalog))
        .route("/api/local/claude/control/plugins/{action}",post(plugin_route))
        .route("/api/local/claude/control/settings/read",post(settings_read))
        .route("/api/local/claude/control/settings/patch",post(settings_patch))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn local_and_remote_forms_resolve_the_same_native_intent() {
        let plan=||Plan::new(vec!["/bin/claude".into()],PathBuf::from("/tmp"),BTreeMap::new());
        let (action,req)=mcp_intent(plan(),"mcp-add",&json!({"name":"demo","command":"node","args":["index.js"],"env":{"TOKEN":"value"}})).unwrap();
        assert_eq!(action,"add");assert_eq!(req.scope,"user");
        assert_eq!(req.config,json!({"type":"stdio","command":"node","args":["index.js"],"env":{"TOKEN":"value"}}).into());
        assert!(mcp_config(req.config.as_ref().unwrap()).is_ok());
        let (_,req)=mcp_intent(plan(),"mcp-add",&json!({"name":"web","scope":"project","transport":"http","url":"https://example.org"})).unwrap();
        assert_eq!(req.config.unwrap()["headers"],json!({}));
        let (action,req)=mcp_intent(plan(),"mcp-remove",&json!({"name":"demo"})).unwrap();
        assert_eq!(action,"remove");assert!(req.config.is_none());assert!(req.scope.is_empty());
        let (action,req)=plugin_intent(plan(),&json!({"action":"uninstall","body":{"plugin":"demo@market","scope":"user"}})).unwrap();
        assert_eq!(plugin_args(&action,&req).unwrap(),vec!["plugin","uninstall","demo@market","--scope","user","--keep-data"]);
        let (action,req)=plugin_intent(plan(),&json!({"action":"marketplace-update","body":{"name":"market"}})).unwrap();
        assert_eq!(plugin_args(&action,&req).unwrap(),vec!["plugin","marketplace","update","market"]);
        assert!(plugin_intent(plan(),&json!({"action":"install"})).is_err());
    }

    #[test]
    fn desired_settings_revision_and_native_receipt() {
        let dir=tempfile::tempdir().unwrap();
        let config=dir.path().canonicalize().unwrap();
        let path=config.join("settings.json");
        std::fs::write(&path,br#"{"a":{"keep":1,"remove":2},"obsolete":true,"array":[1,2],"null":null}"#).unwrap();
        let (mut old,revision)=read_settings(&path).unwrap();
        let desired=json!({"a":{"keep":1,"add":3},"array":[4],"null":null});
        let patch=desired_diff(&old,&desired);
        assert_eq!(patch,json!({"a":{"remove":null,"add":3},"obsolete":null,"array":[4]}));
        patch_object(&mut old,&patch);
        assert_eq!(old,desired);
        let save=|revision:&str,desired:Value|settings_write(SettingsPatch{config_dir:config.clone(),expected_revision:revision.into(),patch:Value::Null,desired_settings:Some(desired),chat_default:None});
        let receipt=save(&revision,desired.clone()).unwrap();
        assert_eq!(receipt["settings"],desired);
        let next=receipt["revision"].as_str().unwrap();
        assert_ne!(revision,next);
        assert!(save(&revision,json!({"bad":true})).is_err());
        let unchanged=save(next,desired).unwrap();
        assert_eq!(unchanged["revision"],next);
        assert!(desired_diff(&old,&old).as_object().unwrap().is_empty());
    }

    #[test]
    fn settings_patch_retains_unrelated_native_keys() {
        let mut v=json!({"permissions":{"ask":["Bash"],"defaultMode":"default"},"hooks":{"Stop":[]},"env":{"A":"B"}});
        patch_object(&mut v,&json!({"permissions":{"defaultMode":"plan"}}));
        assert_eq!(v["permissions"]["ask"],json!(["Bash"]));
        assert_eq!(v["hooks"],json!({"Stop":[]}));
        assert_eq!(v["env"]["A"],"B");
    }
    #[test]
    fn chat_defaults_only_edit_selected_native_settings() {
        let dir=std::env::temp_dir().join(format!("agclio-chat-default-{}-{}",std::process::id(),generation()));
        std::fs::create_dir(&dir).unwrap();
        let path=dir.join("settings.json");
        let original=json!({
            "model":"sonnet", "effortLevel":"medium", "env":{"UNCHANGED":"yes"},
            "modelSettings":{"claude-sonnet-4-6":{"effortLevel":"high","autoCompactWindow":"auto"},"claude-opus-5-5":{"maxEffortLevel":"high"}}
        });
        std::fs::write(&path,serde_json::to_vec(&original).unwrap()).unwrap();
        let (_,revision)=read_settings(&path).unwrap();
        let update=|revision:&str, chat_default| settings_write(SettingsPatch {
            config_dir:dir.clone(), expected_revision:revision.to_owned(), patch:Value::Null, desired_settings:None, chat_default:Some(chat_default),
        });
        assert!(update("stale",ChatDefaultChange::Model{value:None}).is_err());
        let saved=update(&revision,ChatDefaultChange::Effort{
            model:"claude-sonnet-4-6".into(),value:Some(PersistedEffort::Xhigh),
        }).unwrap();
        assert_eq!(saved["chat_defaults"]["effort_by_model"]["claude-sonnet-4-6"],"xhigh");
        assert_eq!(saved["settings"]["effortLevel"],"medium");
        assert_eq!(saved["settings"]["modelSettings"]["claude-sonnet-4-6"]["autoCompactWindow"],"auto");
        assert_eq!(saved["settings"]["modelSettings"]["claude-opus-5-5"]["maxEffortLevel"],"high");
        let cleared=update(saved["revision"].as_str().unwrap(),ChatDefaultChange::Effort{
            model:"claude-sonnet-4-6".into(),value:None,
        }).unwrap();
        assert!(cleared["chat_defaults"]["effort_by_model"].get("claude-sonnet-4-6").is_none());
        let cleared=update(cleared["revision"].as_str().unwrap(),ChatDefaultChange::Model{value:None}).unwrap();
        assert!(cleared["settings"].get("model").is_none());
        assert_eq!(cleared["settings"]["env"],original["env"]);
        assert!(serde_json::from_value::<ChatDefaultChange>(json!({
            "kind":"effort","model":"claude-sonnet-4-6","value":"max"
        })).is_err());
        std::fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn mcp_transport_and_scope_validation() {
        assert!(mcp_config(&json!({"type":"stdio","command":"npx","args":["-y","pkg"]})).is_ok());
        assert!(mcp_config(&json!({"type":"http","url":"https://example.com/mcp"})).is_ok());
        assert!(mcp_config(&json!({"type":"http","url":"file:///tmp/config"})).is_err());
        assert!(scope("managed").is_err());
        assert!(!name("--help"));
    }
}
