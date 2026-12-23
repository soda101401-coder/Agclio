//! Fixed native Claude deployment for remote Linux. Reuses the existing
//! Runtime-owned stream-json Host, controls, transcript and socket handlers.
use super::*;
use std::os::unix::fs::{DirBuilderExt, PermissionsExt};

#[derive(Clone)]
pub(crate) struct Config {
    pub(super) binary: PathBuf,
    home: PathBuf,
    uploads: PathBuf,
    pub(crate) config_dir: PathBuf,
    pub(super) env: BTreeMap<String, String>,
}

#[derive(Clone)]
pub(crate) struct RemoteHandle {
    pub(crate) host: Host,
    pub(crate) config: Config,
}

impl RemoteHandle {
    pub(crate) fn config_dir(&self) -> &PathBuf {
        &self.config.config_dir
    }

    pub(crate) fn control_plan(&self, cwd: Option<PathBuf>) -> io::Result<control::Plan> {
        control::remote_plan(&self.config, cwd)
    }

    pub(crate) async fn prepare_session(&self, id: &str, options: Value) -> io::Result<Value> {
        let parsed: Options = if options.is_null() {
            serde_json::from_value(json!({}))?
        } else {
            serde_json::from_value(options).map_err(|_| invalid("Invalid Claude prepare options"))?
        };
        prepare_impl(self.host.clone(), self.config.clone(), id.to_owned(), parsed).await
    }
}

fn direct_dir(path: &FsPath) -> io::Result<PathBuf> {
    if !path.exists() {
        std::fs::DirBuilder::new().mode(0o700).create(path)?;
    }
    if !path.is_dir() || path.canonicalize()? != path {
        return Err(invalid("Remote Claude directory is not direct"));
    }
    Ok(path.to_owned())
}

impl Config {
    fn new(binary: PathBuf, home: PathBuf, projects:PathBuf) -> io::Result<Self> {
        if !binary.is_absolute() || !binary.is_file() ||
            std::fs::metadata(&binary)?.permissions().mode() & 0o111 == 0 || !home.is_absolute() {
            return Err(invalid("Invalid fixed Claude deployment"));
        }
        let home = home.canonicalize()?;
        let config_dir = direct_dir(&home.join(".claude"))?;
        let projects=direct_dir(&projects)?;
        let uploads=direct_dir(&direct_dir(&projects.join(".antigem"))?.join("uploads"))?;
        let mut env: BTreeMap<String,String> = std::env::vars_os()
            .filter_map(|(k,v)| Some((k.into_string().ok()?, v.into_string().ok()?))).collect();
        if env.get("CLAUDE_CONFIG_DIR").is_some_and(|p| FsPath::new(p) != config_dir.as_path()) {
            return Err(invalid("Remote Claude requires the selected HOME configuration directory"));
        }
        env.insert("HOME".into(),home.to_str().ok_or_else(||invalid("Invalid HOME"))?.into());
        env.insert("CLAUDE_CONFIG_DIR".into(),config_dir.to_str().ok_or_else(||invalid("Invalid Claude config path"))?.into());
        Ok(Self { binary, home, uploads, config_dir, env })
    }

    pub(super) fn directory(&self, cwd: Option<&FsPath>) -> io::Result<PathBuf> {
        let directory = cwd.filter(|p| !p.as_os_str().is_empty()).unwrap_or(&self.home);
        if !directory.is_absolute() { return Err(invalid("Remote workspace must be absolute")); }
        let directory = directory.canonicalize()?;
        if !directory.is_dir() { return Err(invalid("Remote workspace is not a directory")); }
        Ok(directory)
    }

    fn plan(&self, id: &str, options: Options) -> io::Result<Launch> {
        if !valid_session(id) || id != id.to_ascii_lowercase() {
            return Err(invalid("Invalid Claude session identity"));
        }
        let cwd = self.directory(options.cwd.as_deref())?;
        let project: String = cwd.to_str().ok_or_else(||invalid("Invalid Claude workspace"))?
            .chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '-' }).collect();
        if project.len()>200 { return Err(invalid("Long Claude project path requires native discovery")); }
        let projects = direct_dir(&self.config_dir.join("projects"))?;
        let transcript_dir = direct_dir(&projects.join(project))?;
        let previous = native_history::locate(&self.config_dir, id)?;
        if previous.as_ref().is_some_and(|p| p.parent() != Some(transcript_dir.as_path())) {
            return Err(invalid("Claude session belongs to another project"));
        }
        let model = options.model.filter(|v| !v.is_empty() && v != "default");
        // Resolve all filesystem identities on the Linux server, never from a
        // phone-side RuntimeEnvironment or an arbitrary executable in a request.
        let provider_config = serde_json::from_value(json!({
            "host_config":self.config_dir, "guest_config":self.config_dir
        }))?;
        // Give Claude the existing shared upload mount and the legacy
        // per-session directory, without introducing another upload service.
        let legacy=direct_dir(&direct_dir(&direct_dir(&self.home.join(".antigem"))?.join("claude-attachments"))?.join(id))?;
        let attachments=serde_json::from_value(json!({"host_dir":legacy,"guest_dir":legacy}))?;
        Ok(Launch {
            argv_prefix:vec![self.binary.to_str().ok_or_else(||invalid("Invalid Claude binary"))?.into()],
            cwd, env:self.env.clone(), resume:previous.is_some(),
            fork_from:options.fork_from, resume_session_at:options.resume_session_at,
            model, permission_mode:options.permission_mode,
            effort:options.effort.filter(|v| !v.is_empty() && v != "default"), thinking:options.thinking,
            transcript_dir:Some(transcript_dir), attachments:Some(attachments), shared_dirs:vec![self.uploads.clone()],
            execution_id:None,host_execution_id:None,provider_config:Some(provider_config),
            mcp_config:None,
            system_prompt:options.system_prompt,
            disallowed_tools:options.disallowed_tools,
            disable_slash_commands:options.disable_slash_commands,
            setting_sources:options.setting_sources,
            fallback_model:None,
            forward_subagent_text:false,
            exclude_dynamic_system_prompt_sections:false,
            hide_token_from_sandbox:false,
            callback_port:None,
            include_hook_events:false,
        })
    }
}

#[derive(Deserialize)]
struct Options {
    cwd: Option<PathBuf>, model: Option<String>, permission_mode:Option<String>,
    effort:Option<String>, thinking:Option<String>, fork_from:Option<String>, resume_session_at:Option<String>,
    #[serde(default)] system_prompt: Option<String>,
    #[serde(default)] disallowed_tools: Vec<String>,
    #[serde(default)] disable_slash_commands: bool,
    #[serde(default)] setting_sources: Option<String>,
}

async fn prepare_impl(host:Host, config:Config, id:String, options:Options) -> io::Result<Value> {
    if !valid_session(&id) { return Err(invalid("Invalid Claude session id")); }
    if *host.shutdown.borrow() || host.sealed.load(Ordering::Acquire) || host.cleanup_unknown.load(Ordering::Acquire) {
        return Err(invalid("Remote Claude owner unavailable or cleanup unconfirmed"));
    }
    let current = host.sessions.lock().await.get(&id).cloned();
    if let Some(instance) = current {
        if !*instance.reaped.borrow() {
            let s = instance.stream.lock().await;
            if !s.live || *instance.stop.borrow() { return Err(invalid("Claude previous process not reaped")); }
            // The existing generation owns its launch options. Model changes
            // use its native controls or an explicit idle restart.
            let mut snapshot=s.snapshot(instance.generation,false);
            snapshot["success"]=json!(true);
            snapshot["newGeneration"]=json!(false);
            return Ok(snapshot);
        }
    }
    let session = id.clone();
    let plan = tokio::task::spawn_blocking(move || config.plan(&session,options)).await
        .map_err(|_|invalid("Claude plan stopped"))??;
    let mut snapshot = host.bind(id,plan).await?;
    snapshot["newGeneration"]=json!(true);
    Ok(snapshot)
}

async fn prepare(State(host):State<Host>, axum::Extension(config):axum::Extension<Config>,
    Path(id):Path<String>, Json(options):Json<Options>) -> Response {
    let result = tokio::spawn(prepare_impl(host, config, id, options)).await;
    match result {
        Ok(Ok(snapshot)) => response(StatusCode::OK,snapshot),
        Ok(Err(error)) => fail(StatusCode::CONFLICT,&error.to_string()),
        _ => fail(StatusCode::CONFLICT,"Remote Claude preparation outcome unknown"),
    }
}

pub(crate) fn routes<S:Clone+Send+Sync+'static>(core:PathBuf,binary:PathBuf,home:PathBuf,projects:PathBuf,shutdown:watch::Receiver<bool>)
    -> io::Result<(Router<S>,tokio::task::JoinHandle<io::Result<()>>)> {
    let (router, _handle, cleanup) = routes_with_handle(core, binary, home, projects, shutdown)?;
    Ok((router, cleanup))
}

pub(crate) fn routes_with_handle<S:Clone+Send+Sync+'static>(core:PathBuf,binary:PathBuf,home:PathBuf,projects:PathBuf,shutdown:watch::Receiver<bool>)
    -> io::Result<(Router<S>,RemoteHandle,tokio::task::JoinHandle<io::Result<()>>)> {
    if !core.is_absolute() || !core.is_file() { return Err(invalid("Invalid Runtime Core")); }
    let config=Config::new(binary,home,projects)?;
    let host=Host::new(core,shutdown.clone());
    let (controls,gate)=control::remote_routes_with_host(host.control().clone(),config.clone());
    let handle=RemoteHandle { host: host.clone(), config: config.clone() };
    let owner=host.clone();
    let cleanup=tokio::spawn(async move {
        crate::wait_for_shutdown(shutdown).await;
        let sessions={
            let sessions=owner.sessions.lock().await;
            owner.sealed.store(true,Ordering::Release);
            sessions.values().cloned().collect::<Vec<_>>()
        };
        for instance in &sessions {instance.stop.send_replace(true);}
        let stopped=futures_util::future::join_all(sessions.iter().map(Instance::stop)).await;
        let _permit=gate.acquire().await.map_err(|_|invalid("Claude control cleanup unconfirmed"))?;
        if owner.cleanup_unknown.load(Ordering::Acquire) || stopped.iter().any(Result::is_err) {
            return Err(invalid("Claude cleanup unconfirmed"));
        }
        Ok(())
    });
    let router=Router::new()
        .route("/api/claude/sessions/{id}/prepare",post(prepare))
        .route("/api/claude/sessions/{id}/binding",get(binding))
        .route("/api/claude/sessions/{id}/socket",get(socket))
        .route("/api/claude/sessions/{id}/control",post(session_control))
        .route("/api/claude/sessions/{id}/stop",post(stop))
        .route("/api/claude/sessions/{id}/restart-native",post(restart))
        .layer(DefaultBodyLimit::max(256*1024))
        .layer(axum::Extension(config.clone()))
        .merge(native_history::remote_routes(config.clone()))
        .merge(native_storage::remote_routes(config))
        .with_state(host)
        .merge(controls);
    Ok((router,handle,cleanup))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn remote_plan_uses_server_executable_and_home() {
        let tmp=tempfile::tempdir().unwrap();
        let binary=tmp.path().join("claude");
        std::fs::write(&binary,b"fixture").unwrap();
        std::fs::set_permissions(&binary,std::fs::Permissions::from_mode(0o700)).unwrap();
        let config=Config::new(binary.clone(),tmp.path().to_owned(),tmp.path().join("projects")).unwrap();
        let plan=config.plan("12345678-1234-1234-1234-123456789abc",
            serde_json::from_value(json!({"model":"default","effort":"default"})).unwrap()).unwrap();
        assert_eq!(plan.argv_prefix,vec![binary.to_str().unwrap()]);
        assert_eq!(plan.cwd,tmp.path().canonicalize().unwrap());
        assert!(!plan.resume && plan.model.is_none() && plan.effort.is_none());
        let frame:Value=serde_json::from_slice(&plan.frame("12345678-1234-1234-1234-123456789abc",None).unwrap()).unwrap();
        let argv=frame["argv"].as_array().unwrap();
        assert!(argv.iter().any(|arg| arg=="--setting-sources=user,project,local"));
        assert!(!argv.iter().any(|arg| arg=="--mcp-config"));
        assert_eq!(frame["env"]["CLAUDE_CONFIG_DIR"].as_str(),config.config_dir.to_str());
        assert!(config.directory(Some(FsPath::new("relative"))).is_err());
    }
}
