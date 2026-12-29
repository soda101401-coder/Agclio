//! The shared catalog uses the same native OpenCode configuration owner and
//! lock as the ordinary settings editor; Android only resolves its real scope.
use super::*;
use crate::session_runtime::{
    driver::{DriverContext, DriverError},
    shared_mcp_native::{NativeMcpIntent, NativeMcpRows, observation, workflow_builtin_name},
    types::ProviderId,
};

#[derive(Clone)]
struct Scope {
    directory: PathBuf,
    identity: (u64, u64),
    runtime: String,
    profile: String,
    selected: bool,
    generation: Option<String>,
}

impl Scope {
    fn capture(
        proxy: &OpenCodeProxy,
        ctx: &DriverContext,
        intent: &NativeMcpIntent,
    ) -> Result<Self, DriverError> {
        let runtime = ctx
            .runtime_id
            .clone()
            .ok_or_else(|| DriverError::bad_request("Missing OpenCode runtime"))?;
        let conf = &intent.host_metadata["opencodeConfig"];
        let directory = PathBuf::from(
            conf["directory"]
                .as_str()
                .ok_or_else(|| DriverError::conflict("Native OpenCode directory unavailable"))?,
        );
        let canonical = directory
            .canonicalize()
            .map_err(|_| DriverError::conflict("Native OpenCode directory unavailable"))?;
        let expected = crate::bootstrap::android()
            .ok_or_else(|| DriverError::conflict("Native OpenCode storage unavailable"))?
            .files_dir
            .join("agent-data/profiles")
            .join(&ctx.profile)
            .join("xdg/config/opencode-agclio");
        if canonical != expected
            || profile_for_config_directory(&canonical).as_deref() != Some(ctx.profile.as_str())
        {
            return Err(DriverError::conflict(
                "Native OpenCode configuration owner changed",
            ));
        }
        let meta = canonical
            .metadata()
            .map_err(|_| DriverError::conflict("Native OpenCode directory unavailable"))?;
        let generation = proxy.generation_for_runtime(&runtime);
        let scope = Self {
            directory: canonical,
            identity: (meta.dev(), meta.ino()),
            runtime: runtime.clone(),
            profile: ctx.profile.clone(),
            selected: conf["selectedRuntimeId"].as_str() == Some(runtime.as_str()),
            generation,
        };
        scope.current(proxy)?;
        Ok(scope)
    }
    fn owner(&self) -> String {
        // A stopped instance still has its actual physical configuration owner.
        format!(
            "{}:{}:{}",
            self.identity.0,
            self.identity.1,
            self.generation.as_deref().unwrap_or("offline")
        )
    }
    fn current(&self, proxy: &OpenCodeProxy) -> Result<(), DriverError> {
        let meta = self
            .directory
            .metadata()
            .map_err(|_| DriverError::conflict("OpenCode configuration owner disappeared"))?;
        if self.directory.canonicalize().ok().as_deref() != Some(self.directory.as_path())
            || (meta.dev(), meta.ino()) != self.identity
            || proxy.generation_for_runtime(&self.runtime) != self.generation
            || self.generation.as_ref().is_some_and(|generation| {
                proxy.profile_for_generation(generation).as_deref() != Some(self.profile.as_str())
            })
        {
            return Err(DriverError::conflict(
                "OpenCode configuration or connection owner changed",
            ));
        }
        Ok(())
    }
    fn headers(&self) -> Result<HeaderMap, DriverError> {
        let mut headers = HeaderMap::new();
        if let Some(generation) = &self.generation {
            headers.insert(
                "x-agclio-opencode-generation",
                generation
                    .parse()
                    .map_err(|_| DriverError::conflict("Invalid OpenCode owner"))?,
            );
        }
        Ok(headers)
    }
}

fn project(
    config: &Map<String, Value>,
    intent: &NativeMcpIntent,
    owner: &str,
    live: &[Value],
) -> Result<Value, DriverError> {
    let (name, legacy) = intent.names()?;
    let expected = intent.expected(ProviderId::Opencode)?;
    let servers = config.get("mcp").and_then(|mcp| mcp.get("servers"));
    let names = [name.as_str(), legacy.as_str()];
    let workflow=workflow_builtin_name(intent.definition["id"].as_str().unwrap_or_default(),intent.definition["name"].as_str().unwrap_or_default()).is_some();
    let covered=|value:&Value|workflow&&matches_shared_mcp(&expected,value)&&value.as_object().is_some_and(|fields|
        fields.iter().all(|(key,actual)|expected.get(key)==Some(actual)||(key=="enabled"&&actual==true)));
    if let Some((found, value)) = names
        .iter()
        .find_map(|name| servers.and_then(|v| v.get(*name)).map(|v| (*name, v)))
    {
        let matching = matches_shared_mcp(&expected, value);
        let mut result=observation(true, matching, matching&&(!workflow||covered(value)), Some(found), owner);
        if workflow{
            result["enabled"]=json!(value.get("enabled").and_then(Value::as_bool));
            result["coveredNative"]=json!(covered(value));
        }
        return Ok(result);
    }
    if let Some((name,value))=servers.and_then(Value::as_object).into_iter().flatten().find(|(_,actual)|
        workflow&&actual["url"].as_str().is_some()&&actual["url"]==expected["url"]){
        // Preserve the explicit native endpoint under any alias. Exact
        // coverage is read-only; different credentials/role are a conflict,
        // not permission to add an unrestricted second attachment.
        let mut result=observation(true,false,false,Some(name),owner);
        result["coveredNative"]=json!(covered(value));
        result["enabled"]=json!(value.get("enabled").and_then(Value::as_bool));
        return Ok(result)
    }
    let found = names
        .into_iter()
        .find(|name| live.iter().any(|row| row["name"].as_str() == Some(name)));
    Ok(observation(found.is_some(), false, false, found, owner))
}

fn apply(
    config: &mut Map<String, Value>,
    intent: &NativeMcpIntent,
    owner: &str,
    live: &[Value],
) -> Result<(), DriverError> {
    let before = project(config, intent, owner, live)?;
    intent.validate_observation(before["name"].as_str(), owner)?;
    let native_name = intent.names()?.0;
    let expected = intent.expected(ProviderId::Opencode)?;
    match intent.operation.as_str() {
        "attach" if before["present"] == false => {
            let servers = object_field(
                object_field(config, "mcp")
                    .map_err(|_| DriverError::conflict("Invalid OpenCode MCP configuration"))?,
                "servers",
            )
            .map_err(|_| DriverError::conflict("Invalid OpenCode MCP configuration"))?;
            servers.insert(
                native_name,
                update_mcp_server(None, expected)
                    .map_err(|_| DriverError::bad_request("Invalid native OpenCode MCP config"))?,
            );
        }
        "detach" if before["matching"] == true && before["removable"] == true => {
            let servers = object_field(
                object_field(config, "mcp")
                    .map_err(|_| DriverError::conflict("Invalid OpenCode MCP configuration"))?,
                "servers",
            )
            .map_err(|_| DriverError::conflict("Invalid OpenCode MCP configuration"))?;
            servers.remove(
                before["name"]
                    .as_str()
                    .ok_or_else(|| DriverError::conflict("OpenCode MCP name changed"))?,
            );
        }
        _ => {
            return Err(DriverError::conflict(
                "Native OpenCode MCP configuration changed",
            ));
        }
    }
    Ok(())
}

// Atomic native settings replacement changes the file identity. Also reject
// in-place edits while the one live-inventory request was outstanding.
fn config_stamp(directory:&Path)->Result<Option<(u64,u64,u64,i64,i64)>,DriverError>{
    match directory.join(CONFIG).metadata(){
        Ok(meta)=>Ok(Some((meta.dev(),meta.ino(),meta.len(),meta.mtime(),meta.mtime_nsec()))),
        Err(e) if e.kind()==std::io::ErrorKind::NotFound=>Ok(None),
        Err(_)=>Err(DriverError::unavailable("OpenCode configuration identity unavailable")),
    }
}

fn unknown(message: &str) -> DriverError {
    let mut error = DriverError::unavailable(message);
    error.outcome = Some("unknown");
    error
}

impl ConfigState {
    async fn scoped_config<T: Send + 'static>(
        &self,
        scope: &Scope,
        proxy: &OpenCodeProxy,
        lease: &Arc<(File, File)>,
        action: impl FnOnce(&Path, &mut Map<String, Value>) -> Result<T, DriverError> + Send + 'static,
    ) -> Result<T, DriverError> {
        let (state, scope, proxy, lease) =
            (self.clone(), scope.clone(), proxy.clone(), lease.clone());
        tokio::task::spawn_blocking(move || {
            let _lease = lease;
            let _lock = state
                .lock
                .lock()
                .map_err(|_| DriverError::unavailable("OpenCode config lock unavailable"))?;
            scope.current(&proxy)?;
            let mut config = load(&scope.directory)
                .map_err(|_| DriverError::internal("OpenCode config read failed"))?;
            action(&scope.directory, &mut config)
        })
        .await
        .map_err(|_| unknown("OpenCode configuration task unconfirmed"))?
    }
    async fn scoped_projection(
        &self,
        scope: &Scope,
        proxy: &OpenCodeProxy,
        lease: &Arc<(File, File)>,
        intent: &NativeMcpIntent,
        live: Vec<Value>,
    ) -> Result<Value, DriverError> {
        let (intent, owner) = (intent.clone(), scope.owner());
        self.scoped_config(scope, proxy, lease, move |_, config| {
            project(config, &intent, &owner, &live)
        })
        .await
    }
    pub(crate) async fn shared_mcp_batch(
        &self, proxy: &OpenCodeProxy, ctx: &DriverContext, intents: Vec<NativeMcpIntent>,
    ) -> Result<NativeMcpRows, DriverError> {
        let first=intents.first().ok_or_else(||DriverError::bad_request("Empty MCP batch"))?;
        let scope=Scope::capture(proxy,ctx,first)?;
        let leases=crate::bootstrap::persistence_lease_root()
            .ok_or_else(||DriverError::unavailable("OpenCode runtime lease unavailable"))?;
        let environment=scope.runtime.strip_prefix("app:linux:").unwrap_or("termux");
        let lease=Arc::new(crate::services::runtime_storage_lease::lock_runtime_use(&leases,environment)
            .map_err(|_|DriverError::conflict("OpenCode runtime storage is unavailable"))?);
        let (config,stamp)=self.scoped_config(&scope,proxy,&lease,|directory,config|{
            Ok((config.clone(),config_stamp(directory)?))
        }).await?;
        let owner=scope.owner();
        let missing=intents.iter().any(|intent|project(&config,intent,&owner,&[]).is_ok_and(|row|row["present"]==false));
        let live=if missing {
            if !scope.selected||ctx.host_requests.as_ref().and_then(|host|host.current_binding())
                .is_some_and(|binding|binding.profile!=scope.profile||binding.runtime_id!=scope.runtime) {
                Err(DriverError::conflict("OpenCode selected runtime changed"))
            }else if scope.generation.is_some(){
                proxy.mcp_status(&scope.headers()?,false,Some(&scope.profile),&json!({"runtimeId":scope.runtime,"directory":null})).await
                    .map_err(|_|DriverError::unavailable("Native OpenCode MCP inventory unavailable"))
            }else{Ok(Vec::new())}
        }else{Ok(Vec::new())};
        scope.current(proxy)?;
        if config_stamp(&scope.directory)?!=stamp{return Err(DriverError::conflict("OpenCode configuration changed during snapshot"))}
        Ok(intents.iter().map(|intent|{
            let row=project(&config,intent,&owner,&[])?;
            if row["present"]==true{return Ok(row)}
            match &live{
                Ok(list)=>project(&config,intent,&owner,list),
                Err(error)=>Err(error.clone()),
            }
        }).collect())
    }
    pub(crate) async fn shared_mcp(
        &self,
        proxy: &OpenCodeProxy,
        ctx: &DriverContext,
        intent: NativeMcpIntent,
    ) -> Result<Value, DriverError> {
        let scope = Scope::capture(proxy, ctx, &intent)?;
        let leases = crate::bootstrap::persistence_lease_root()
            .ok_or_else(|| DriverError::unavailable("OpenCode runtime lease unavailable"))?;
        let environment = scope.runtime.strip_prefix("app:linux:").unwrap_or("termux");
        // Same physical lease as APP configuration and other native storage operations.
        let lease = Arc::new(
            crate::services::runtime_storage_lease::lock_runtime_use(&leases, environment)
                .map_err(|_| DriverError::conflict("OpenCode runtime storage is unavailable"))?,
        );
        let owner = scope.owner();
        let headers = scope.headers()?;
        let mut observed = self
            .scoped_projection(&scope, proxy, &lease, &intent, Vec::new())
            .await?;
        let mut live = Vec::new();
        if observed["present"] == false && intent.operation != "detach" {
            // Same original global-inventory semantics: a missing saved name
            // may be an inherited/native live MCP; never replace that row.
            if !scope.selected
                || ctx
                    .host_requests
                    .as_ref()
                    .and_then(|host| host.current_binding())
                    .is_some_and(|binding| {
                        binding.profile != scope.profile || binding.runtime_id != scope.runtime
                    })
            {
                return Err(DriverError::conflict("OpenCode selected runtime changed"));
            }
            if scope.generation.is_some() {
                live = proxy
                    .mcp_status(
                        &headers,
                        false,
                        Some(&scope.profile),
                        &json!({"runtimeId":scope.runtime,"directory":null}),
                    )
                    .await
                    .map_err(|_| {
                        DriverError::unavailable("Native OpenCode MCP inventory unavailable")
                    })?;
                observed = self
                    .scoped_projection(&scope, proxy, &lease, &intent, live.clone())
                    .await?;
            }
        }
        if intent.operation == "observe" {
            return Ok(observed);
        }
        // User and shared editor hold exactly the same lock and re-evaluate
        // both names immediately before mutating the saved file. The blocking
        // operation retains the real storage lease even if the caller drops.
        let edit_intent = intent.clone();
        self.scoped_config(&scope, proxy, &lease, move |directory, config| {
            apply(config, &edit_intent, &owner, &live)?;
            write_json(&directory.join(CONFIG), config)
                .map_err(|_| unknown("OpenCode MCP config write unconfirmed"))
        })
        .await?;
        scope
            .current(proxy)
            .map_err(|_| unknown("OpenCode owner changed after MCP write"))?;
        if scope.generation.is_some() {
            proxy
                .reload(&headers)
                .await
                .map_err(|_| unknown("OpenCode MCP reload unconfirmed"))?;
            scope
                .current(proxy)
                .map_err(|_| unknown("OpenCode owner changed after MCP reload"))?;
        }
        self.scoped_projection(&scope, proxy, &lease, &intent, Vec::new())
            .await
            .map_err(|_| unknown("OpenCode MCP readback unconfirmed"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn intent(op: &str) -> NativeMcpIntent {
        NativeMcpIntent {
            definition: json!({"id":"1234567890abcdef1234567890abcdef","name":"fixture","url":"https://example.invalid/mcp","headers":{"Authorization":"dummy"}}),
            operation: op.into(),
            expected_name: None,
            expected_owner: Some("owner".into()),
            prepare: false,
            host_metadata: Value::Null,
        }
    }
    #[test]
    fn canonical_workflow_config_is_covered_without_role_or_disabled_drift(){
        let mut i=intent("observe");
        i.definition=json!({"id":crate::session_runtime::shared_mcp_native::NOVEL_BUILTIN_ID,"name":"agclio-novel-memory",
            "url":"http://127.0.0.1:12121/api/mcp/novel-memory","headers":{"X-Bridge":"1"}});
        assert_eq!(i.names().unwrap(),("agclio-novel-memory".into(),"agclio-novel-memory".into()));
        let mut row=i.expected(ProviderId::Opencode).unwrap();
        let project_row=|row:Value|project(json!({"mcp":{"servers":{"agclio-novel-memory":row}}}).as_object().unwrap(),&i,"g",&[]).unwrap();
        assert_eq!(project_row(row.clone())["coveredNative"],true);
        let external=project(json!({"mcp":{"servers":{"old-user-native-name":row.clone()}}}).as_object().unwrap(),&i,"g",&[]).unwrap();
        assert_eq!(external["coveredNative"],true);assert_eq!(external["removable"],false);assert_eq!(external["matching"],false);
        row["headers"]["X-Agclio-Novel-Role"]=json!("review");
        assert_eq!(project_row(row.clone())["coveredNative"],false);
        let role_alias=project(json!({"mcp":{"servers":{"role-only":row.clone()}}}).as_object().unwrap(),&i,"g",&[]).unwrap();
        assert_eq!(role_alias["present"],true);assert_eq!(role_alias["coveredNative"],false);assert_eq!(role_alias["removable"],false);
        row["headers"]=json!({"X-Bridge":"1"});row["enabled"]=json!(false);
        assert_eq!(project_row(row.clone())["coveredNative"],false);
        row["enabled"]=json!(true);row["customTimeout"]=json!(9000);
        assert_eq!(project_row(row.clone())["removable"],false,"unknown native user fields are not erased during rotation");
        let absent=project(&Map::new(),&i,"g",&[json!({"name":"agclio-novel-memory"})]).unwrap();
        assert_eq!(absent["present"],true);assert_ne!(absent["coveredNative"],true);
    }

    #[test]
    fn snapshot_stamp_detects_native_file_replacement(){
        let temp=tempfile::tempdir().unwrap();let directory=temp.path();
        assert_eq!(config_stamp(directory).unwrap(),None);
        std::fs::write(directory.join(CONFIG),b"{}").unwrap();
        let before=config_stamp(directory).unwrap();
        std::fs::write(directory.join("replacement"),b"{ }").unwrap();
        std::fs::rename(directory.join("replacement"),directory.join(CONFIG)).unwrap();
        assert_ne!(config_stamp(directory).unwrap(),before);
    }
    #[test]
    fn shared_row_preserves_sibling_native_config_and_owner() {
        let mut config=json!({"mcp":{"servers":{"other":{"type":"local","command":["keep"],"unknown":true}}},"other":1}).as_object().unwrap().clone();
        let original = config.clone();
        let attach = intent("attach");
        apply(&mut config, &attach, "owner", &[]).unwrap();
        let name = attach.names().unwrap().0;
        assert_eq!(
            project(&config, &attach, "owner", &[]).unwrap()["matching"],
            true
        );
        assert_eq!(
            config["mcp"]["servers"]["other"],
            original["mcp"]["servers"]["other"]
        );
        let mut detach = intent("detach");
        detach.expected_name = Some(name);
        assert!(apply(&mut config, &detach, "other", &[]).is_err());
        apply(&mut config, &detach, "owner", &[]).unwrap();
        assert_eq!(config, original);
    }
    #[test]
    fn live_or_legacy_name_is_not_overwritten() {
        let attach = intent("attach");
        let (_, legacy) = attach.names().unwrap();
        let mut config = json!({"mcp":{"servers":{}}}).as_object().unwrap().clone();
        assert!(apply(&mut config, &attach, "owner", &[json!({"name":legacy})]).is_err());
        config["mcp"]["servers"][&legacy] =
            json!({"type":"remote","url":"https://foreign.invalid"});
        assert!(apply(&mut config, &attach, "owner", &[]).is_err());
    }
    #[tokio::test]
    async fn same_config_state_reads_back_actual_offline_disk_edit() {
        let tmp = tempfile::tempdir().unwrap();
        let directory = tmp.path().join("config");
        std::fs::create_dir(&directory).unwrap();
        let meta = directory.metadata().unwrap();
        let scope = Scope {
            directory: directory.clone(),
            identity: (meta.dev(), meta.ino()),
            runtime: "app:termux".into(),
            profile: "default".into(),
            selected: true,
            generation: None,
        };
        let owner = scope.owner();
        let proxy = OpenCodeProxy::managed().unwrap();
        let leases = tmp.path().join("lease-root");
        let environment = leases.join("termux");
        std::fs::create_dir_all(&environment).unwrap();
        File::create(environment.join("owner.lock")).unwrap();
        File::create(environment.join("use.lock")).unwrap();
        let lease = Arc::new(
            crate::services::runtime_storage_lease::lock_runtime_use(&leases, "termux").unwrap(),
        );
        let state = ConfigState::local(tmp.path().into());
        let mut request = intent("attach");
        request.expected_owner = Some(owner.clone());
        assert_eq!(
            state
                .scoped_projection(&scope, &proxy, &lease, &request, vec![])
                .await
                .unwrap()["present"],
            false
        );
        let edit = request.clone();
        let expected_owner = owner.clone();
        state
            .scoped_config(&scope, &proxy, &lease, move |path, config| {
                apply(config, &edit, &expected_owner, &[])?;
                write_json(&path.join(CONFIG), config)
                    .map_err(|_| DriverError::internal("fixture write"))
            })
            .await
            .unwrap();
        let result = state
            .scoped_projection(&scope, &proxy, &lease, &request, vec![])
            .await
            .unwrap();
        assert_eq!(result["matching"], true);
        assert_eq!(result["nativeOwner"], owner);
        assert!(!result.to_string().contains("dummy"));
    }
}
