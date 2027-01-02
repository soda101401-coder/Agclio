//! Single environment-scoped component readback and selection. No guest execution or downloads on inspection.
use super::{ALL_CLI_TOOLS,ALL_SHARED_TOOLS,extract::read_cli_elf,import::ExistingCli,store::{self,CliReleaseQuery}};
use serde::{Deserialize,Serialize};use serde_json::{Value,json};
use std::{collections::{BTreeMap,VecDeque},fs::{self,File},io::{self,Read,Write},os::unix::fs::{MetadataExt,PermissionsExt},path::{Path,PathBuf}};
const LOCAL:&str="/opt/agclio/kernel-tools";
const SDK:&str="/opt/agclio/sdk-components/.sdk-views";
const AGENT_DATA: &str = "/opt/agclio/agent-data";
const COMPONENTS: &str = "/opt/agclio/components";
const HOME_BINS:&[&str]=&[".local/bin",".codex/packages/standalone/current/bin",".opencode/bin",".gemini/bin",".bun/bin",".npm-global/bin"];
const SYSTEM:&[&str]=&["/usr/local/sbin","/usr/local/bin","/usr/sbin","/usr/bin","/sbin","/bin"];
#[derive(Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]pub(super) struct Request{
 runtime_id:String,root:PathBuf,abi:String,libc:String,#[serde(default)]crest_backing:bool,#[serde(default)]exact:Option<Exact>,#[serde(default)]activation:Option<Activation>,
 #[serde(default)]commands:Vec<String>,
 #[serde(default)]agent_data_root:Option<PathBuf>,
 #[serde(default)]components_root:Option<PathBuf>,
}
#[derive(Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]struct Exact{tool:String,path:String}
#[derive(Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]struct Activation{tool:String,version:String}
#[derive(Serialize,Clone)]#[serde(rename_all="camelCase")]struct Status{tool_id:String,installed:bool,path:Option<String>,host_path:Option<PathBuf>,version:Option<String>,compatible:bool,managed_import:bool}
impl Status{fn missing(tool:&str)->Self{Self{tool_id:tool.into(),installed:false,path:None,host_path:None,version:None,compatible:false,managed_import:false}}}
fn invalid(msg:&str)->io::Error{io::Error::new(io::ErrorKind::InvalidData,msg)}
fn regular(path:&Path)->bool{fs::symlink_metadata(path).is_ok_and(|m|m.file_type().is_file())}
fn executable(path:&Path)->bool{fs::metadata(path).is_ok_and(|m|m.is_file()&&m.permissions().mode()&0o111!=0)}
fn small_text(path:&Path,max:usize)->Option<String>{if !regular(path){return None;}let mut f=File::open(path).ok()?;if f.metadata().ok()?.len()>max as u64{return None;}let mut s=String::new();f.read_to_string(&mut s).ok()?;Some(s)}
// Guest absolute symlinks are resolved *inside* root. The actual Crest .l2s backing store is accepted only when the trusted Android host identifies the active executor and the direct backing file exists in this same root.
fn resolve(root: &Path, guest: &str, crest: bool) -> Option<PathBuf> {
    resolve_bound(root, guest, crest, None, None)
}

fn bound_path(
    root: &Path,
    guest: &Path,
    agent_data: Option<&Path>,
    components: Option<&Path>,
) -> Option<PathBuf> {
    if let Some(bound) = agent_data {
        if let Ok(suffix) = guest.strip_prefix(AGENT_DATA) {
            return Some(bound.join(suffix));
        }
    }
    if let Some(bound) = components {
        if let Ok(suffix) = guest.strip_prefix(COMPONENTS) {
            return Some(bound.join(suffix));
        }
    }
    Some(root.join(guest.strip_prefix("/").ok()?))
}

fn resolve_bound(
    root: &Path,
    guest: &str,
    crest: bool,
    agent_data: Option<&Path>,
    components: Option<&Path>,
) -> Option<PathBuf> {
    if !guest.starts_with('/') || guest.contains('\0') { return None; }
    let mut pending: VecDeque<String> = guest.split('/').map(str::to_owned).collect();
    let mut current = PathBuf::from("/");
    let mut links = 0;
    let mut steps = 0;
    while let Some(part) = pending.pop_front() {
        steps += 1;
        if steps > 1024 { return None; }
        match part.as_str() {
            "" | "." => {},
            ".." => { if current != Path::new("/") { current.pop(); } },
            _ => {
                let guest_candidate = current.join(part);
                let candidate = bound_path(root, &guest_candidate, agent_data, components)?;
                let meta = match fs::symlink_metadata(&candidate) {
                    Ok(meta) => meta,
                    // The Android owner creates these parents when mounting agent-data or components.
                    // Inspection can follow those known mounts without creating directories.
                    Err(error) if error.kind() == io::ErrorKind::NotFound && !pending.is_empty()
                        && ((agent_data.is_some() && Path::new(AGENT_DATA).starts_with(&guest_candidate))
                            || (components.is_some() && Path::new(COMPONENTS).starts_with(&guest_candidate))) => {
                        current = guest_candidate;
                        continue;
                    }
                    Err(_) => return None,
                };
                if meta.file_type().is_symlink() {
                    links += 1;
                    if links > 40 { return None; }
                    let target = fs::read_link(candidate).ok()?;
                    let store = root.join(".l2s");
                    let backing = crest && target.is_absolute() && target.parent() == Some(store.as_path())
                        && target.file_name().and_then(|v| v.to_str()).and_then(|v| v.strip_prefix(".l2s."))
                            .is_some_and(|v| !v.is_empty() && v.bytes().all(|b| b.is_ascii_digit()))
                        && fs::symlink_metadata(&store).is_ok_and(|m| m.is_dir()) && regular(&target);
                    if target.is_absolute() { current = PathBuf::from("/"); }
                    let target = if backing { target.strip_prefix(root).ok()? } else { target.as_path() };
                    for part in target.to_str()?.split('/').rev() { pending.push_front(part.into()); }
                } else {
                    if !pending.is_empty() && !meta.is_dir() { return None; }
                    current = guest_candidate;
                }
            }
        }
    }
    let physical = bound_path(root, &current, agent_data, components)?;
    (physical.canonicalize().ok().as_ref() == Some(&physical)).then_some(physical)
}
fn guest(root:&Path,host:&Path)->Option<String>{Some(format!("/{}",host.strip_prefix(root).ok()?.to_str()?))}
fn direct_dir(root:&Path,name:&str,crest:bool)->Option<PathBuf>{let p=resolve(root,name,crest)?;(guest(root,&p)?.as_str()==name&&p.is_dir()).then_some(p)}
fn query(req:&Request)->CliReleaseQuery{CliReleaseQuery{abi:req.abi.clone(),libc:req.libc.clone(),allow_glibc_loader:false,version:None}}
fn managed(root:&Path,tool:&str,p:&Path)->Option<(String,PathBuf)>{
 let base=root.join("root/.local/share/agclio/cli").join(tool);let mut it=p.strip_prefix(&base).ok()?.components();let version=it.next()?.as_os_str().to_str()?;let generation=it.next()?.as_os_str().to_str()?;
 if !store::is_valid_segment(version)||generation.len()!=36||!generation.bytes().all(|c|c.is_ascii_hexdigit()||c==b'-'){return None;}
 let release=base.join(version).join(generation);let package=release.join("package");let payload=package.join(store::entrypoint_for(tool));
 let payload=if regular(&payload){payload}else{package.join(tool)};if p!=payload&&p!=release.join("launcher"){return None;}if !regular(&payload)||!executable(&payload)||payload.canonicalize().ok().as_ref()!=Some(&payload){return None;}Some((version.to_owned(),payload))
}
fn managed_guest(
    root: &Path,
    tool: &str,
    guest_path: &str,
    crest: bool,
    components: Option<&Path>,
) -> Option<(String, String, PathBuf)> {
    let prefix = format!("/root/.local/share/agclio/cli/{tool}/");
    let resolved_guest = if guest_path.starts_with(&prefix) {
        guest_path.to_owned()
    } else {
        let alias_host = root.join(guest_path.strip_prefix('/')?);
        let link = fs::read_link(&alias_host).ok()?;
        let link_str = link.to_str()?;
        if link_str.starts_with(&prefix) {
            link_str.to_owned()
        } else if let Some(rel) = link_str.strip_prefix(&format!("../share/agclio/cli/{tool}/")) {
            if guest_path == format!("/root/.local/bin/{tool}") {
                format!("{prefix}{rel}")
            } else {
                return None;
            }
        } else {
            return None;
        }
    };
    let rest = resolved_guest.strip_prefix(&prefix)?;
    let mut parts = rest.split('/');
    let version = parts.next()?;
    let generation = parts.next()?;
    if !store::is_valid_segment(version)
        || generation.len() != 36
        || !generation.bytes().all(|c| c.is_ascii_hexdigit() || c == b'-')
    {
        return None;
    }
    let release_dir = root.join("root/.local/share/agclio/cli").join(tool).join(version).join(generation);
    if !fs::symlink_metadata(&release_dir).is_ok_and(|m| m.is_dir())
        || release_dir.canonicalize().ok().as_ref() != Some(&release_dir)
    {
        return None;
    }
    let entry_buf = store::entrypoint_for(tool);
    let entry_rel = entry_buf.to_str()?;
    let primary = format!("{prefix}{version}/{generation}/package/{entry_rel}");
    let fallback = format!("{prefix}{version}/{generation}/package/{tool}");
    let launcher = format!("{prefix}{version}/{generation}/launcher");
    let (guest_payload, host_payload) = if let Some(host) = resolve_bound(root, &primary, crest, None, components)
        .filter(|p| regular(p) && executable(p))
    {
        (primary, host)
    } else if let Some(host) = resolve_bound(root, &fallback, crest, None, components)
        .filter(|p| regular(p) && executable(p))
    {
        (fallback, host)
    } else {
        return None;
    };
    if resolved_guest != guest_payload && resolved_guest != launcher {
        return None;
    }
    Some((version.to_owned(), guest_payload, host_payload))
}
fn portable(root:&Path,tool:&str,req:&Request,components:Option<&Path>)->Option<(String,String,PathBuf)>{
 if req.libc!="glibc"||store::is_sdk_package(tool)||tool=="android-build-tools"{return None;}let dir=direct_dir(root,&format!("{LOCAL}/{tool}"),req.crest_backing)?;
 let version=small_text(&dir.join("selected"),128)?.trim().to_owned();if !store::is_valid_segment(&version){return None;}
 let guest_root=format!("{LOCAL}/{tool}/{version}");
 let entry_buf=store::entrypoint_for(tool);
 let entry_rel=entry_buf.to_str()?;
 let guest_entry=format!("{guest_root}/{entry_rel}");
 let path=resolve_bound(root,&guest_entry,req.crest_backing,None,components)?;
 if !regular(&path)||!executable(&path){return None;}
 let entry=ExistingCli{path:path.clone(),executable:guest_entry,version:Some(version.clone())};if !entry.compatible(tool,&query(req),false){return None;}Some((version,guest_root,path))
}
fn native_package(root:&Path,tool:&str,req:&Request)->Option<(String,PathBuf)>{
 let name=match tool{"node"=>"node","git"=>"git","python"=>"python3",_=>return None};let path=format!("/usr/bin/{name}");let marker=root.join("root/.local/share/agclio/native-tools").join(tool);if marker.canonicalize().ok().as_ref()!=Some(&marker){return None;}let value=small_text(&marker,2048)?;let rows:Vec<_>=value.lines().collect();if rows.len()!=4||rows[0]!=path||rows[1].is_empty(){return None;}
 let file=resolve(root,&path,req.crest_backing)?;let meta=fs::metadata(&file).ok()?;let millis=meta.mtime().checked_mul(1000)?.checked_add(meta.mtime_nsec()/1_000_000)?;if rows[2].parse::<u64>().ok()!=Some(meta.len())||rows[3].parse::<i64>().ok()!=Some(millis)||!read_cli_elf(&file).ok()?.compatible(&req.abi,&req.libc,false){return None;}Some((rows[1].into(),file))
}
fn status(root:&Path,req:&Request,components:Option<&Path>,tool:&str,p:&Path,path:String,version:Option<String>,managed:bool)->Status{
 let probe=ExistingCli{path:p.to_owned(),executable:path.clone(),version:version.clone()};
 let owned=p.starts_with(root)||components.is_some_and(|c|p.starts_with(c));
 Status{tool_id:tool.into(),installed:true,path:Some(path),host_path:Some(p.to_owned()),version,compatible:probe.compatible(tool,&query(req),false)&&owned,managed_import:managed}
}
fn cli(root:&Path,req:&Request,components:Option<&Path>,tool:&str,path:&[String])->Status{
 for dir in path {
    let candidate=format!("{dir}/{tool}");
    if let Some((version,guest_payload,host_payload))=managed_guest(root,tool,&candidate,req.crest_backing,components){
        return status(root,req,components,tool,&host_payload,guest_payload,Some(version),true);
    }
    let Some(file)=resolve_bound(root,&candidate,req.crest_backing,None,components).filter(|p|executable(p))else{continue;};
    if let Some((version,payload))=managed(root,tool,&file){
        let Some(guest_payload)=guest(root,&payload)else{continue;};
        return status(root,req,components,tool,&payload,guest_payload,Some(version),true);
    }
    // A legacy tool.version marker is not tied to this specific external executable.
    return status(root,req,components,tool,&file,candidate,None,false);
 }
 Status::missing(tool)
}
/// Inspect the same guest PATH that is returned to the launch planner, without executing a shell.
fn executable_on_path(
    root: &Path, path: &[String], command: &str, crest: bool, agent_data: Option<&Path>, components: Option<&Path>,
) -> Option<String> {
    if command.is_empty() || command.len() > 4096 || command.contains('\0') {
        return None;
    }
    let exists = |candidate: &str| {
        resolve_bound(root, candidate, crest, agent_data, components).is_some_and(|file| executable(&file))
    };
    if command.starts_with('/') {
        return exists(command).then(|| command.to_owned());
    }
    // Explicit relative paths use the same guest home as the settings/ACP launcher.
    if command.contains('/') {
        let candidate = format!("/root/{command}");
        return exists(&candidate).then_some(candidate);
    }
    path.iter().map(|dir| format!("{dir}/{command}")).find(|candidate| exists(candidate))
}
fn sdk(root:&Path,req:&Request,components:Option<&Path>)->Option<Value>{if req.libc!="glibc"{return None;}let dir=direct_dir(root,SDK,req.crest_backing)?;let id=small_text(&dir.join("selected"),64)?;if !store::is_valid_sha256(&id){return None;}let guest_root=format!("{SDK}/{id}");let p=direct_dir(root,&guest_root,req.crest_backing)?;let build_tools=format!("{guest_root}/build-tools/36.0.0");if !resolve_bound(root,&format!("{build_tools}/aapt2"),req.crest_backing,None,components).is_some_and(|p|executable(&p))||!resolve_bound(root,&format!("{build_tools}/lib/d8.jar"),req.crest_backing,None,components).is_some_and(|p|regular(&p)){return None;}let ndk=format!("{guest_root}/ndk/28.2.13676358");let build=resolve_bound(root,&ndk,req.crest_backing,None,components).is_some_and(|p|p.is_dir());let compiler=format!("{guest_root}/ndk-compiler/28.2.13676358");let has_compiler=resolve_bound(root,&compiler,req.crest_backing,None,components).is_some_and(|p|p.is_dir());Some(json!({"hostRoot":p,"guestRoot":guest_root,"guestNdkCompiler":if build{Some(ndk.clone())}else if has_compiler{Some(compiler)}else{None},"guestNdkBuild":build.then_some(ndk)}))}
fn activate(root:&Path,req:&Request,components:Option<&Path>,activation:&Activation)->io::Result<()>{
 if !ALL_SHARED_TOOLS.contains(&activation.tool.as_str())||store::is_sdk_package(&activation.tool)||activation.tool=="android-build-tools"{return Err(invalid("Not a selectable environment tool"));}
 let name=format!("{LOCAL}/{}",activation.tool);let dir=root.join(name.trim_start_matches('/'));
 if activation.version=="@native"{if native_package(root,&activation.tool,req).is_none(){return Err(invalid("Native execution receipt missing or stale"));}let mut current=root.to_owned();for part in name.trim_start_matches('/').split('/'){current.push(part);match fs::create_dir(&current){Ok(())=>{},Err(e) if e.kind()==io::ErrorKind::AlreadyExists=>{},Err(e)=>return Err(e)}if !fs::symlink_metadata(&current)?.is_dir()||current.canonicalize()?!=current{return Err(invalid("Redirected native selection directory"));}}}else{if !store::is_valid_segment(&activation.version){return Err(invalid("Invalid portable version"));}let entry_buf=store::entrypoint_for(&activation.tool);let entry_rel=entry_buf.to_str().ok_or_else(||invalid("Invalid tool path"))?;let guest_entry=format!("{name}/{}/{}",activation.version,entry_rel);let file=resolve_bound(root,&guest_entry,req.crest_backing,None,components).ok_or_else(||invalid("Portable release is not executable in this environment"))?;let probe=ExistingCli{path:file.clone(),executable:guest_entry,version:Some(activation.version.clone())};if !regular(&file)||!executable(&file)||!probe.compatible(&activation.tool,&query(req),false){return Err(invalid("Portable release is not executable in this environment"));}}
 if direct_dir(root,&name,req.crest_backing).as_ref()!=Some(&dir){return Err(invalid("Redirected environment tool directory"));}let mut f=tempfile::NamedTempFile::new_in(&dir)?;f.write_all(activation.version.as_bytes())?;f.as_file().sync_all()?;f.persist(dir.join("selected")).map_err(|e|e.error)?;Ok(())
}
pub(super) fn inspect(req:Request)->io::Result<Value>{
 if !req.runtime_id.starts_with("app:linux:")||!matches!(req.libc.as_str(),"glibc"|"musl")||!matches!(req.abi.as_str(),"arm64-v8a"|"x86_64"){return Err(invalid("Invalid environment scope"));}
 let root=req.root.canonicalize()?;if root!=req.root||!fs::symlink_metadata(&root)?.is_dir(){return Err(invalid("Invalid guest root"));}
 let components = req.components_root.as_deref();
 if let Some(bound) = components {
     if bound.canonicalize()? != bound || !fs::symlink_metadata(bound)?.is_dir() {
         return Err(invalid("Invalid components scope"));
     }
 }
 if let Some(a)=req.activation.as_ref(){activate(&root,&req,components,a)?;}
 if let Some(exact)=req.exact.as_ref(){if !ALL_CLI_TOOLS.contains(&exact.tool.as_str()){return Err(invalid("Invalid CLI"));}let version=managed_guest(&root,&exact.tool,&exact.path,req.crest_backing,components).map(|(v,_,_)|v).or_else(||resolve(&root,&exact.path,req.crest_backing).and_then(|p|managed(&root,&exact.tool,&p)).map(|(v,_)|v));return Ok(json!({"runtimeId":req.runtime_id,"version":version}));}
 let mut statuses=Vec::new();
 let mut portable_paths=BTreeMap::new();
 let mut native_paths=BTreeMap::new();
 let mut prefixes=Vec::new();
 // Resolve selected portable releases first; inventory and launch use
 // exactly the same order (including executables supplied by another package).
 let mut portable_status=BTreeMap::new();
 for &tool in ALL_SHARED_TOOLS {
     if let Some((version,guest_root,file))=portable(&root,tool,&req,components){
         portable_status.insert(tool,(version,file));
         prefixes.push(format!("{guest_root}/bin"));
         portable_paths.insert(tool,guest_root);
     }
 }
 let sdk=sdk(&root,&req,components);
 if let Some(layout)=sdk.as_ref(){
     if let Some(path)=layout["guestRoot"].as_str(){
         let build=format!("{path}/build-tools/36.0.0");prefixes.push(build.clone());
         let p=format!("{build}/aapt2");
         if let Some(file)=resolve_bound(&root,&p,req.crest_backing,None,components).filter(|p|executable(p)){
             statuses.push(status(&root,&req,components,"android-build-tools",&file,p,None,true));
         }
     }
 }
 if !statuses.iter().any(|s|s.tool_id=="android-build-tools"){statuses.push(Status::missing("android-build-tools"));}
 prefixes.extend(HOME_BINS.iter().map(|dir|format!("/root/{dir}")));
 prefixes.extend(SYSTEM.iter().map(|s|s.to_string()));
 for &tool in ALL_SHARED_TOOLS {
     if store::is_sdk_package(tool)||tool=="android-build-tools"{continue;}
     let selected=portable_status.remove(tool);
     let native=if selected.is_none(){native_package(&root,tool,&req)}else{None};
     if native.is_some(){
         let name=if tool=="python"{"python3"}else{tool};
         native_paths.insert(tool,format!("/usr/bin/{name}"));
     }
     // Receipts are bound to the real executable; an earlier PATH entry
     // must not inherit a managed release or native package's version.
     let exe=store::entrypoint_for(tool).file_name().and_then(|v|v.to_str()).unwrap_or(tool).to_owned();
     let names=if tool=="python"{vec![exe,"python3".into(),"python".into()]}else{vec![exe]};
     let found=names.iter().find_map(|name|{
         let path=executable_on_path(&root,&prefixes,name,req.crest_backing,None,components)?;
         let file=resolve_bound(&root,&path,req.crest_backing,None,components)?;
         let version=selected.as_ref().filter(|(_,selected_file)|selected_file==&file).map(|(v,_)|v.clone())
             .or_else(||native.as_ref().filter(|(_,native_file)|native_file==&file).map(|(v,_)|v.clone()));
         Some(status(&root,&req,components,tool,&file,path,version.clone(),version.is_some()))
     });
     statuses.push(found.unwrap_or_else(||Status::missing(tool)));
 }
 for tool in ALL_CLI_TOOLS{statuses.push(cli(&root,&req,components,tool,&prefixes));}
 let agent_data = req.agent_data_root.as_deref();
 if let Some(bound) = agent_data {
     if bound.canonicalize()? != bound || !fs::symlink_metadata(bound)?.is_dir() {
         return Err(invalid("Invalid agent-data scope"));
     }
 }
 let executables: BTreeMap<&str, String> = req.commands.iter().filter_map(|command| {
     executable_on_path(&root, &prefixes, command, req.crest_backing, agent_data, components)
         .map(|path| (command.as_str(), path))
 }).collect();
 Ok(json!({"runtimeId":req.runtime_id,"tools":statuses,"executables":executables,"portablePaths":portable_paths,"nativePaths":native_paths,"path":prefixes.join(":"),"sdk":sdk}))
}
/// Lightweight, zero-subprocess read-only view of an installed Android Linux rootfs
/// used by `/api/v2/preflight` to report authoritative CLI and tool presence without
/// spawning any guest process.
pub(crate) struct AndroidRuntimePreflightView {
    root: PathBuf,
    components: Option<PathBuf>,
    req: Request,
    prefixes: Vec<String>,
}

impl AndroidRuntimePreflightView {
    pub(crate) fn open(files_dir: &Path, runtime_id: &str) -> Option<Self> {
        let distro = runtime_id.strip_prefix("app:linux:")?;
        if !distro.starts_with("agclio-")
            || distro.len() > 80
            || !distro
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        {
            return None;
        }
        let root = files_dir
            .join("linux-runtimes")
            .join(distro)
            .join("rootfs")
            .canonicalize()
            .ok()?;
        if !root.is_dir() {
            return None;
        }
        let components = files_dir
            .join("components")
            .canonicalize()
            .ok()
            .filter(|p| p.is_dir());
        let crest_backing = root.join(".l2s").is_dir();
        let abi = if cfg!(target_arch = "x86_64") {
            "x86_64"
        } else {
            "arm64-v8a"
        };
        let libc = if distro.contains("alpine")
            || root.join("lib/ld-musl-aarch64.so.1").exists()
            || root.join("lib/ld-musl-x86_64.so.1").exists()
        {
            "musl"
        } else {
            "glibc"
        };
        let req = Request {
            runtime_id: runtime_id.to_owned(),
            root: root.clone(),
            abi: abi.to_owned(),
            libc: libc.to_owned(),
            crest_backing,
            exact: None,
            activation: None,
            commands: Vec::new(),
            agent_data_root: None,
            components_root: components.clone(),
        };
        let mut prefixes = Vec::new();
        for &tool in ALL_SHARED_TOOLS {
            if let Some((_, guest_root, _)) =
                portable(&root, tool, &req, components.as_deref())
            {
                prefixes.push(format!("{guest_root}/bin"));
            }
        }
        prefixes.extend(HOME_BINS.iter().map(|dir| format!("/root/{dir}")));
        prefixes.extend(SYSTEM.iter().map(|s| (*s).to_owned()));
        Some(Self {
            root,
            components,
            req,
            prefixes,
        })
    }

    pub(crate) fn cli_installed(&self, tool: &str) -> bool {
        let st = cli(
            &self.root,
            &self.req,
            self.components.as_deref(),
            tool,
            &self.prefixes,
        );
        st.installed && st.compatible
    }

    pub(crate) fn tool_path(&self, tool: &str) -> Option<String> {
        if ALL_CLI_TOOLS.contains(&tool) {
            let st = cli(
                &self.root,
                &self.req,
                self.components.as_deref(),
                tool,
                &self.prefixes,
            );
            return (st.installed && st.compatible).then_some(st.path).flatten();
        }
        executable_on_path(
            &self.root,
            &self.prefixes,
            tool,
            self.req.crest_backing,
            None,
            self.components.as_deref(),
        )
    }
}

// Pure registry route selection from official ACP distribution data. The host performs actual native extraction/npm/uv, never silently installs a different architecture.
pub(super) fn acp_route(v:&Value)->io::Result<Value>{let libc=v["libc"].as_str().ok_or_else(||invalid("Missing ACP target libc"))?;let abi=v["abi"].as_str().unwrap_or("");let platforms=match (abi,libc){("arm64-v8a","musl")=>vec!["linux-aarch64-musl"],("arm64-v8a","glibc")=>vec!["linux-aarch64","linux-aarch64-musl"],("x86_64","musl")=>vec!["linux-x86_64-musl"],("x86_64","glibc")=>vec!["linux-x86_64","linux-x86_64-musl"],_=>vec![]};
 if let Some(rows)=v["binaries"].as_array(){for platform in platforms{if let Some((index,_))=rows.iter().enumerate().find(|(_,r)|r["platform"]==platform&&r["archiveUrl"].as_str().is_some_and(|s|s.starts_with("https://"))){return Ok(json!({"kind":"binary","index":index,"bucket":platform}));}}}
 if v["npx"]==true{return Ok(json!({"kind":"npx","bucket":"npx"}));}if v["uvx"]==true{return Ok(json!({"kind":"uvx","bucket":format!("uvx-{libc}")}));}Err(invalid("Registry has no distribution compatible with this runtime"))}
#[cfg(test)]mod tests{use super::*;fn req(root:&Path,id:&str)->Request{Request{runtime_id:format!("app:linux:{id}"),root:root.into(),abi:"arm64-v8a".into(),libc:"glibc".into(),crest_backing:false,exact:None,activation:None,commands:Vec::new(),agent_data_root:None,components_root:None}}
 fn executable_fixture(path:&Path){fs::create_dir_all(path.parent().unwrap()).unwrap();fs::write(path,b"#!/bin/sh\nexit 0\n").unwrap();fs::set_permissions(path,fs::Permissions::from_mode(0o700)).unwrap();}
 #[test]fn guest_plan_uses_selected_version_not_repository_or_other_runtime(){let a=tempfile::tempdir().unwrap();let b=tempfile::tempdir().unwrap();let path=a.path().join("opt/agclio/kernel-tools/node/v1/bin/node");executable_fixture(&path);fs::write(a.path().join("opt/agclio/kernel-tools/node/selected"),"v1").unwrap();let view=inspect(req(a.path(),"one")).unwrap();assert!(view["path"].as_str().unwrap().starts_with("/opt/agclio/kernel-tools/node/v1/bin:"));assert_eq!(view["portablePaths"]["node"],"/opt/agclio/kernel-tools/node/v1");let other=inspect(req(b.path(),"two")).unwrap();assert!(other["portablePaths"]["node"].is_null());assert!(!other["path"].as_str().unwrap().contains("kernel-tools/node"));}
 #[test]fn guest_absolute_symlink_and_exact_generation_are_real(){let a=tempfile::tempdir().unwrap();let p=a.path().join("root/.local/share/agclio/cli/opencode/v2/01234567-1234-1234-1234-012345678901/package/opencode");executable_fixture(&p);fs::create_dir_all(a.path().join("root/.local/bin")).unwrap();std::os::unix::fs::symlink(guest(a.path(),&p).unwrap(),a.path().join("root/.local/bin/opencode")).unwrap();let view=inspect(req(a.path(),"one")).unwrap();let row=view["tools"].as_array().unwrap().iter().find(|r|r["toolId"]=="opencode").unwrap();assert_eq!(row["version"],"v2");assert_eq!(row["compatible"],true);assert_eq!(row["path"].as_str(),guest(a.path(),&p).as_deref());}
 #[test]
 fn inventory_uses_actual_launch_path_for_cli_and_external_tools() {
     let root=tempfile::tempdir().unwrap();
     let store=tempfile::tempdir().unwrap();
     let portable=store.path().join("node/linux-arm64/v26");
     executable_fixture(&portable.join("bin/node"));
     executable_fixture(&portable.join("bin/claude"));
     let selected=root.path().join("opt/agclio/kernel-tools/node");
     fs::create_dir_all(&selected).unwrap();
     std::os::unix::fs::symlink("/opt/agclio/components/node/linux-arm64/v26",selected.join("v26")).unwrap();
     fs::write(selected.join("selected"),"v26").unwrap();
     executable_fixture(&root.path().join("usr/bin/claude"));
     executable_fixture(&root.path().join("root/.npm-global/bin/claude"));
     executable_fixture(&root.path().join("bin/uv"));
     let mut query=req(root.path(),"path");
     query.components_root=Some(store.path().into());
     query.commands=vec!["node".into(),"claude".into(),"uv".into()];
     let view=inspect(query).unwrap();
     let row=|tool:&str|view["tools"].as_array().unwrap().iter().find(|r|r["toolId"]==tool).unwrap();
     assert_eq!(row("node")["hostPath"],portable.join("bin/node").to_str().unwrap());
     assert_eq!(row("node")["path"],view["executables"]["node"]);
     assert_eq!(row("claude")["path"],view["executables"]["claude"]);
     assert_eq!(row("claude")["hostPath"],portable.join("bin/claude").to_str().unwrap());
     assert_eq!(row("uv")["path"],view["executables"]["uv"]);
     assert_eq!(row("uv")["path"],"/bin/uv");
 }
 #[test]
 fn at_rest_inventory_resolves_actual_paths_without_running_payloads() {
     let root = tempfile::tempdir().unwrap();
     let other = tempfile::tempdir().unwrap();
     let launcher = root.path().join("root/.local/bin/npm");
     executable_fixture(&launcher);
     fs::write(&launcher, b"#!/bin/sh\nexit 99\n").unwrap();
     executable_fixture(&root.path().join("bin/npx"));
     executable_fixture(&root.path().join("root/kit/custom-acp"));
     let mut query = req(root.path(), "one");
     query.commands = vec!["npm".into(), "npx".into(), "./kit/custom-acp".into(),
         "/usr/bin/npm".into(), other.path().join("executable").display().to_string()];
     executable_fixture(&other.path().join("executable"));
     let view = inspect(query).unwrap();
     assert_eq!(view["runtimeId"], "app:linux:one");
     assert_eq!(view["executables"], json!({
         "npm": "/root/.local/bin/npm", "npx": "/bin/npx",
         "./kit/custom-acp": "/root/./kit/custom-acp",
     }));
     let mut query = req(other.path(), "two");
     query.commands = vec!["npm".into(), "npx".into(), "./kit/custom-acp".into()];
     assert_eq!(inspect(query).unwrap()["executables"], json!({}));
 }
 #[test]
 fn observes_mounted_acp_install_and_uninstall_in_the_right_root() {
     let root = tempfile::tempdir().unwrap();
     let mount = tempfile::tempdir().unwrap();
     let file = mount.path().join("acp-tools/tool/releases/one/native");
     executable_fixture(&file);
     let relative = mount.path().join("acp-tools/tool/releases/one/bin");
     fs::create_dir(&relative).unwrap();
     std::os::unix::fs::symlink("../native", relative.join("command")).unwrap();
     let command = "/opt/agclio/agent-data/acp-tools/tool/releases/one/bin/command";
     let mut query = req(root.path(), "one");
     query.agent_data_root = Some(mount.path().to_owned());
     query.commands = vec![command.to_owned()];
     assert_eq!(inspect(query).unwrap()["executables"][command], command);
     fs::remove_file(&file).unwrap();
     let mut query = req(root.path(), "one");
     query.agent_data_root = Some(mount.path().to_owned());
     query.commands = vec![command.to_owned()];
     assert_eq!(inspect(query).unwrap()["executables"], json!({}));
 }
 #[test]
 fn external_replacement_does_not_inherit_an_unbound_version_marker() {
     let root = tempfile::tempdir().unwrap();
     executable_fixture(&root.path().join("root/.local/bin/opencode"));
     let marker = root.path().join("root/.local/share/agclio/installed/opencode.version");
     fs::create_dir_all(marker.parent().unwrap()).unwrap();
     fs::write(marker, "1.2.3").unwrap();
     let view = inspect(req(root.path(), "replacement")).unwrap();
     let row = view["tools"].as_array().unwrap().iter().find(|row| row["toolId"] == "opencode").unwrap();
     assert_eq!(row["installed"], true);
     assert!(row["version"].is_null());
 }
 #[test]
 fn publishing_shared_release_keeps_each_guest_selection_and_pinned_path() {
     let tmp = tempfile::tempdir().unwrap();
     let store_root = tmp.path().join("components");
     fs::create_dir(&store_root).unwrap();
     let store_root = store_root.canonicalize().unwrap();
     let repo = store::Store::new(store_root.clone());
     let a = tmp.path().join("ubuntu");
     let b = tmp.path().join("debian");
     fs::create_dir(&a).unwrap();
     fs::create_dir(&b).unwrap();
     let a = a.canonicalize().unwrap();
     let b = b.canonicalize().unwrap();
     let publish = |version: &str| {
         let stage = store_root.join(format!(".stage-{version}"));
         executable_fixture(&stage.join("bin/node"));
         fs::write(stage.join(".agclio-source-sha256"), "a".repeat(64)).unwrap();
         repo.publish(&store::Key { name: "node".into(), target: store::TOOL_TARGET.into(), version: version.into() }, &stage).unwrap();
     };
     let import = |root: &Path, id: &str, version: &str| {
         let directory = root.join("opt/agclio/kernel-tools/node");
         fs::create_dir_all(&directory).unwrap();
         std::os::unix::fs::symlink(format!("/opt/agclio/components/node/linux-arm64/{version}"), directory.join(version)).unwrap();
         let mut request = req(root, id);
         request.components_root = Some(store_root.clone());
         request.activation = Some(Activation { tool: "node".into(), version: version.into() });
         inspect(request).unwrap()
     };
     publish("v1");
     let first = import(&a, "ubuntu", "v1");
     let v1 = first["portablePaths"]["node"].as_str().unwrap().to_owned();
     publish("v2");
     let second = import(&b, "debian", "v2");
     assert_eq!(second["portablePaths"]["node"], "/opt/agclio/kernel-tools/node/v2");
     assert_eq!(repo.active("node", store::TOOL_TARGET).unwrap(), store_root.join("node/linux-arm64/v2/bin/node"));
     let mut revisit = req(&a, "ubuntu");
     revisit.components_root = Some(store_root.clone());
     revisit.commands = vec!["node".into()];
     let view = inspect(revisit).unwrap();
     assert_eq!(view["portablePaths"]["node"], v1);
     assert_eq!(view["executables"]["node"], format!("{v1}/bin/node"));
     // Both the old launch path and B's new path resolve to distinct retained
     // store files. Updating A's selection must not invalidate its old path.
     import(&a, "ubuntu", "v2");
     let old = resolve_bound(&a, &format!("{v1}/bin/node"), false, None, Some(&store_root)).unwrap();
     assert_eq!(old, store_root.join("node/linux-arm64/v1/bin/node"));
     assert!(executable(&old));
 }
 #[test]
 fn zero_copy_store_symlinks_resolve_portable_tools_and_sdk() {
     let root_dir = tempfile::tempdir().unwrap();
     let store_dir = tempfile::tempdir().unwrap();
     let root = root_dir.path().canonicalize().unwrap();
     let store = store_dir.path().canonicalize().unwrap();
     let node_bin = store.join("node/linux-arm64/v26/bin/node");
     executable_fixture(&node_bin);
     let tool_dir = root.join("opt/agclio/kernel-tools/node");
     fs::create_dir_all(&tool_dir).unwrap();
     std::os::unix::fs::symlink("/opt/agclio/components/node/linux-arm64/v26", tool_dir.join("v26")).unwrap();
     let mut query = req(&root, "zero");
     query.components_root = Some(store.clone());
     query.activation = Some(Activation { tool: "node".into(), version: "v26".into() });
     query.commands = vec!["node".into()];
     let view = inspect(query).unwrap();
     assert_eq!(view["portablePaths"]["node"], "/opt/agclio/kernel-tools/node/v26");
     assert_eq!(view["executables"]["node"], "/opt/agclio/kernel-tools/node/v26/bin/node");
     let node_row = view["tools"].as_array().unwrap().iter().find(|r| r["toolId"] == "node").unwrap();
     assert_eq!(node_row["installed"], true);
     assert_eq!(node_row["compatible"], true);
     assert_eq!(node_row["version"], "v26");

     let aapt2 = store.join("android-build-tools/linux-arm64/platform-tools-36.0.0/bin/aapt2");
     let d8 = store.join("android-java-tools/linux-arm64/v36/build-tools/36.0.0/lib/d8.jar");
     executable_fixture(&aapt2);
     executable_fixture(&d8);
     let hash = "a".repeat(64);
     let sdk_view = root.join("opt/agclio/sdk-components/.sdk-views").join(&hash);
     fs::create_dir_all(sdk_view.join("build-tools/36.0.0/lib")).unwrap();
     std::os::unix::fs::symlink("/opt/agclio/components/android-build-tools/linux-arm64/platform-tools-36.0.0/bin/aapt2", sdk_view.join("build-tools/36.0.0/aapt2")).unwrap();
     std::os::unix::fs::symlink("/opt/agclio/components/android-java-tools/linux-arm64/v36/build-tools/36.0.0/lib/d8.jar", sdk_view.join("build-tools/36.0.0/lib/d8.jar")).unwrap();
     fs::write(root.join("opt/agclio/sdk-components/.sdk-views/selected"), &hash).unwrap();
     let mut sdk_query = req(&root, "zero");
     sdk_query.components_root = Some(store.clone());
     let sdk_out = inspect(sdk_query).unwrap();
     assert_eq!(sdk_out["sdk"]["guestRoot"], format!("/opt/agclio/sdk-components/.sdk-views/{hash}"));
     let bt_row = sdk_out["tools"].as_array().unwrap().iter().find(|r| r["toolId"] == "android-build-tools").unwrap();
     assert_eq!(bt_row["installed"], true);
     assert_eq!(bt_row["compatible"], true);

     let agy_bin = store.join("agy/linux-arm64/1.6.5/agy");
     executable_fixture(&agy_bin);
     let gen_id = "01234567-1234-1234-1234-012345678901";
     let agy_gen = root.join("root/.local/share/agclio/cli/agy/1.6.5").join(gen_id);
     fs::create_dir_all(&agy_gen).unwrap();
     std::os::unix::fs::symlink("/opt/agclio/components/agy/linux-arm64/1.6.5", agy_gen.join("package")).unwrap();
     fs::create_dir_all(root.join("root/.local/bin")).unwrap();
     std::os::unix::fs::symlink(
         format!("../share/agclio/cli/agy/1.6.5/{gen_id}/package/agy"),
         root.join("root/.local/bin/agy"),
     ).unwrap();
     let mut cli_query = req(&root, "zero");
     cli_query.components_root = Some(store.clone());
     let cli_out = inspect(cli_query).unwrap();
     let agy_row = cli_out["tools"].as_array().unwrap().iter().find(|r| r["toolId"] == "agy").unwrap();
     assert_eq!(agy_row["installed"], true);
     assert_eq!(agy_row["compatible"], true);
     assert_eq!(agy_row["managedImport"], true);
     assert_eq!(agy_row["version"], "1.6.5");
     assert_eq!(agy_row["path"], format!("/root/.local/share/agclio/cli/agy/1.6.5/{gen_id}/package/agy"));
     assert_eq!(agy_row["hostPath"], agy_bin.to_str().unwrap());

     let mut exact_query = req(&root, "zero");
     exact_query.components_root = Some(store.clone());
     exact_query.exact = Some(Exact {
         tool: "agy".into(),
         path: format!("/root/.local/share/agclio/cli/agy/1.6.5/{gen_id}/package/agy"),
     });
     assert_eq!(inspect(exact_query).unwrap()["version"], "1.6.5");
 }
 #[test]
 fn android_preflight_view_reports_exact_cli_presence_without_subprocess() {
     let files = tempfile::tempdir().unwrap();
     assert!(AndroidRuntimePreflightView::open(files.path(), "app:linux:agclio-ubuntu").is_none());
     let rootfs = files.path().join("linux-runtimes/agclio-ubuntu/rootfs");
     fs::create_dir_all(rootfs.join("root/.local/bin")).unwrap();
     let empty_view = AndroidRuntimePreflightView::open(files.path(), "app:linux:agclio-ubuntu").unwrap();
     assert!(!empty_view.cli_installed("dsh"));
     assert!(!empty_view.cli_installed("codex"));
     assert_eq!(empty_view.tool_path("dsh"), None);

     executable_fixture(&rootfs.join("root/.local/bin/dsh"));
     let installed_view = AndroidRuntimePreflightView::open(files.path(), "app:linux:agclio-ubuntu").unwrap();
     assert!(installed_view.cli_installed("dsh"));
     assert!(!installed_view.cli_installed("codex"));
     assert_eq!(installed_view.tool_path("dsh").as_deref(), Some("/root/.local/bin/dsh"));
 }
 #[test]fn acp_route_never_falls_back_to_wrong_arch(){let v=json!({"libc":"musl","abi":"arm64-v8a","binaries":[{"platform":"linux-x86_64","archiveUrl":"https://example.com/x"},{"platform":"linux-aarch64","archiveUrl":"https://example.com/a"}],"npx":true});assert_eq!(acp_route(&v).unwrap()["kind"],"npx");let mut no=v;no["npx"]=json!(false);assert!(acp_route(&no).is_err());}
}
