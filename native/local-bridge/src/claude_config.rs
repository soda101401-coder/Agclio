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
    let _permit=permit(&host)?;
    if plan.execution_id.is_some(){return Err(invalid("Linux catalogs need separate execution records"));}
    let plugins=plugin_list(&host,&plan).await?;
    let markets=marketplace_list(&host,&plan).await?;
    Ok(json!({"success":true,"plugins":plugins,"marketplaces":markets}))
}
async fn plugin_catalog(State(host):State<ControlHost>,Path(kind):Path<String>,Json(plan):Json<Plan>)->Response{
    outcome(tokio::spawn(async move{
        let _permit=permit(&host)?;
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
    patch:Value,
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
fn settings_write(req:SettingsPatch)->io::Result<Value> {
    if !req.patch.is_object() {return Err(invalid("Claude settings patch must be an object"));}
    let path=settings_path(&req.config_dir)?;
    let (mut settings,revision)=read_settings(&path)?;
    if revision!=req.expected_revision {return Err(invalid("Claude settings revision changed"));}
    patch_object(&mut settings,&req.patch);
    if settings["permissions"]["defaultMode"]=="bypassPermissions" &&
        req.patch.get("permissions").is_some() {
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
        Ok(json!({"success":true,"path":path,"revision":hex::encode(Sha256::digest(&bytes))}))
    })();
    if result.is_err() {let _=std::fs::remove_file(&tmp);}
    result
}
async fn settings_read(State(host):State<ControlHost>,Json(req):Json<SettingsLocation>)->Response {
    outcome(tokio::spawn(async move {
        let _permit=permit(&host)?;
        tokio::task::spawn_blocking(move || {
            let path=settings_path(&req.config_dir)?;
            let (settings,revision)=read_settings(&path)?;
            Ok(json!({"success":true,"settings":settings,"path":path,"revision":revision}))
        }).await.map_err(|_|invalid("Settings read stopped"))?
    }).await)
}
async fn settings_patch(State(host):State<ControlHost>,Json(req):Json<SettingsPatch>)->Response {
    outcome(tokio::spawn(async move {
        let _permit=permit(&host)?;
        tokio::task::spawn_blocking(move || settings_write(req)).await.map_err(|_|invalid("Settings write stopped"))?
    }).await)
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SandboxProbe {
    config_dir:PathBuf,
    plan:Plan,
    bwrap:Option<PathBuf>,
    socat:Option<PathBuf>,
    shell:Option<PathBuf>,
    temp_dir:PathBuf,
}
struct ProbeDir(PathBuf);
impl Drop for ProbeDir {
    fn drop(&mut self){let _=std::fs::remove_dir_all(&self.0);}
}
async fn sandbox(State(host):State<ControlHost>,Json(req):Json<SandboxProbe>)->Response {
    outcome(tokio::spawn(async move {
        let _permit=permit(&host)?;
        let path=settings_path(&req.config_dir)?;
        let (settings,_)=read_settings(&path)?;
        let enabled=settings["sandbox"]["enabled"].as_bool().unwrap_or(false);
        let mut result=json!({"success":true,"enabled":enabled,"available":false,"verified":false});
        let evidence=async {
            let executable=|p:Option<&PathBuf>,reason:&'static str|->io::Result<PathBuf>{
                let p=p.ok_or_else(||invalid(reason))?;
                if !p.is_absolute()||!p.is_file(){return Err(invalid(reason));}
                Ok(p.clone())
            };
            let bwrap=executable(req.bwrap.as_ref(),"bubblewrap (bwrap) is not installed")?;
            executable(req.socat.as_ref(),"socat is not installed")?;
            let shell=executable(req.shell.as_ref(),"Runtime shell is unavailable")?;
            let temp=std::fs::canonicalize(&req.temp_dir)?;
            if !temp.is_dir(){return Err(invalid("Sandbox diagnostic directory unavailable"));}
            let dir=temp.join(format!("agclio-claude-sandbox-{}",generation()));
            use std::os::unix::fs::DirBuilderExt;
            std::fs::DirBuilder::new().mode(0o700).create(&dir)?;
            let fixture=ProbeDir(dir);
            let canary=fixture.0.join("canary");
            let mut file=std::fs::OpenOptions::new().create_new(true).write(true).mode(0o600).open(&canary)?;
            file.write_all(b"original")?;drop(file);
            let mount=std::fs::read_link("/proc/self/ns/mnt")?;
            let net=std::fs::read_link("/proc/self/ns/net")?;
            let str_path=|p:&FsPath|p.to_str().map(str::to_owned).ok_or_else(||invalid("Invalid sandbox diagnostic path"));
            let dir=str_path(&fixture.0)?;
            let canary_str=str_path(&canary)?;
            let shell=str_path(&shell)?;
            let mount=str_path(&mount)?;
            let net=str_path(&net)?;
            let mut plan=req.plan;
            plan.argv_prefix=vec![str_path(&bwrap)?];
            // Identical disposable boundary test to legacy Go; use the
            // actual runtime shell instead of assuming /bin/sh on Android.
            let script=r#"set -eu
test "$(cat "$1")" = original
if (printf changed > "$1") 2>/dev/null; then exit 11; fi
mnt="$(readlink /proc/self/ns/mnt)"
net="$(readlink /proc/self/ns/net)"
test -n "$mnt"
test "$mnt" != "$2"
test -n "$net"
test "$net" != "$3"
printf agclio-boundary"#;
            let (code,out)=cli(&host,&plan,&["--die-with-parent","--ro-bind","/","/","--dev","/dev","--proc","/proc",
                "--unshare-net","--ro-bind",&dir,&dir,"--",&shell,"-c",script,"agclio",&canary_str,&mount,&net],Duration::from_secs(15)).await?;
            if code!=0||out.as_slice()!=b"agclio-boundary"||std::fs::read(&canary)?!=b"original"{
                return Err(invalid("bubblewrap read-only or namespace behavior could not be verified"));
            }
            Ok::<_,io::Error>(())
        }.await;
        match evidence{
            Ok(())=>{result["available"]=json!(true);result["verified"]=json!(true);},
            Err(e)=>result["reason"]=json!(e.to_string()),
        }
        Ok(result)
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
        "save-settings"=>{
            let Some(revision)=args["expected_revision"].as_str() else{return fail(StatusCode::BAD_REQUEST,"Settings revision required")};
            settings_patch(State(host),Json(SettingsPatch{config_dir:config.config_dir,expected_revision:revision.into(),patch:args["patch"].clone()})).await
        }
        "plugins"=>plugins_route(State(host),Json(plan)).await,
        "plugin"=>{
            let Some(action)=args["action"].as_str() else{return fail(StatusCode::BAD_REQUEST,"Plugin action required")};
            let body=args["body"].clone();
            if !body.is_object(){return fail(StatusCode::BAD_REQUEST,"Plugin body required");}
            // Construct a typed request with the server-owned plan.
            let text=|key:&str|body[key].as_str().map(str::to_owned);
            plugin_route(State(host),Path(action.to_owned()),Json(Plugin{plan,
                plugin:text("plugin").unwrap_or_default(),scope:text("scope"),source:text("source"),name:text("name")})).await
        }
        "mcp-add"|"mcp-remove"=>{
            let Some(name)=args["name"].as_str() else{return fail(StatusCode::BAD_REQUEST,"MCP server name required")};
            let add=operation=="mcp-add";
            let scope=args["scope"].as_str().filter(|s|!s.is_empty()).unwrap_or(if add{"user"}else{""});
            let value=if add{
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
            mcp_route(State(host),Path(if add{"add".into()}else{"remove".into()}),
                Json(Mcp{plan,name:name.into(),scope:scope.into(),config:value})).await
        }
        _=>fail(StatusCode::NOT_FOUND,"Unsupported Claude configuration operation"),
    }
}

pub(super) fn remote_routes()->Router<ControlHost>{
    Router::new().route("/api/claude/manage/config/{operation}",post(remote_manage))
}

pub(super) fn routes()->Router<ControlHost> {
    Router::new()
        .route("/api/local/claude/control/mcp/{action}",post(mcp_route))
        .route("/api/local/claude/control/plugins",post(plugins_route))
        .route("/api/local/claude/control/catalog/{kind}",post(plugin_catalog))
        .route("/api/local/claude/control/plugins/{action}",post(plugin_route))
        .route("/api/local/claude/control/settings/read",post(settings_read))
        .route("/api/local/claude/control/settings/patch",post(settings_patch))
        .route("/api/local/claude/control/sandbox",post(sandbox))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn settings_patch_retains_unrelated_native_keys() {
        let mut v=json!({"permissions":{"ask":["Bash"],"defaultMode":"default"},"hooks":{"Stop":[]},"env":{"A":"B"}});
        patch_object(&mut v,&json!({"permissions":{"defaultMode":"plan"}}));
        assert_eq!(v["permissions"]["ask"],json!(["Bash"]));
        assert_eq!(v["hooks"],json!({"Stop":[]}));
        assert_eq!(v["env"]["A"],"B");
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
