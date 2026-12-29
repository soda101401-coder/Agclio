//! Scoped IDE language servers. Android supplies a real Runtime Core launch ticket;
//! the bridge owns LSP protocol, document versions, diagnostics, and process lifetime.
use super::lsp_rpc::Rpc;
use crate::{runtime_stdio, session_runtime::host_requests::HostRequests};
use axum::{extract::{DefaultBodyLimit, Query, State, ws::{WebSocket, WebSocketUpgrade, Message}},
    http::StatusCode,response::{IntoResponse,Response},routing::{get,post},Json,Router};
use serde::Deserialize;
use serde_json::{json,Value};
use std::{collections::{BTreeMap,HashMap},io,path::{Path,PathBuf},
    sync::{Arc,Mutex as ShortMutex,atomic::{AtomicBool,AtomicI64,AtomicU8,Ordering}},time::Duration};
use tokio::{io::AsyncReadExt,sync::{Mutex,watch}};
use url::Url;

fn err(message: impl Into<String>) -> io::Error { io::Error::other(message.into()) }
fn failed(error: io::Error) -> Response { (StatusCode::CONFLICT,Json(json!({"success":false,"error":error.to_string()}))).into_response() }
fn ok(payload: Value) -> Response { Json(payload).into_response() }
fn path_uri(path:&Path) -> io::Result<String> { Url::from_file_path(path).map(String::from).map_err(|_|err("Invalid workspace file URI")) }

#[derive(Clone, Debug, Eq, PartialEq, Hash)]
struct Scope { profile:String,runtime:String,stamp:String,root:PathBuf,guest:PathBuf,argv:Vec<String>,cwd:PathBuf,env:BTreeMap<String,String> }
#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
struct Bind {
    profile:String,runtime_id:String,owner_generation:String,install_identity:String,executor_revision:u64,
    workspace:String,path:String,guest_root:String,language_id:String,execution_id:String,
    argv:Vec<String>,cwd:String,env:BTreeMap<String,String>,
}
#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
struct Owner { server_id:String,document_id:String }
#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
struct Edit { #[serde(flatten)] owner:Owner,text:String,version:i64 }
#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
struct Position { #[serde(flatten)] owner:Owner,line:u32,character:u32,version:i64 }

// Reservation starts only after native initialize and document binding have completed.
// Allow ample time for the initial didOpen (existing 30s transport budget) and WS handshake.
const OBSERVATION_RESERVATION:Duration=Duration::from_secs(60);
const PENDING_OBSERVATION:u8=0;
const OBSERVING:u8=1;
const EXPIRED_OBSERVATION:u8=2;

struct Document {
    uri:String, language:String,
    opened:AtomicBool, closed:AtomicBool, version:AtomicI64, observation:AtomicU8,
    text:Mutex<String>,
    diagnostics:watch::Sender<Value>,
}
impl Document {
    fn new(uri:String,language:String)->Arc<Self>{
        Arc::new(Self{uri,language,opened:AtomicBool::new(false),closed:AtomicBool::new(false),
            version:AtomicI64::new(0),observation:AtomicU8::new(PENDING_OBSERVATION),text:Mutex::new(String::new()),diagnostics:watch::channel(json!({"diagnostics":[]})).0})
    }
    fn claim_observation(&self)->bool{
        !self.closed.load(Ordering::Acquire) &&
            self.observation.compare_exchange(PENDING_OBSERVATION,OBSERVING,Ordering::AcqRel,Ordering::Acquire).is_ok()
    }
}
async fn expired_reservation(doc:std::sync::Weak<Document>,delay:Duration)->Option<Arc<Document>>{
    tokio::time::sleep(delay).await;
    let doc=doc.upgrade()?;
    (!doc.closed.load(Ordering::Acquire) &&
        doc.observation.compare_exchange(PENDING_OBSERVATION,EXPIRED_OBSERVATION,Ordering::AcqRel,Ordering::Acquire).is_ok()).then_some(doc)
}
/// A delayed close must never remove a replacement using the same document ID.
fn take_document(docs:&mut HashMap<String,Arc<Document>>,id:&str,expected:Option<&Arc<Document>>)->Option<Arc<Document>>{
    if expected.is_some_and(|old|!docs.get(id).is_some_and(|current|Arc::ptr_eq(current,old))){return None;}
    docs.remove(id)
}
struct Server {
    scope:Scope, id:String, stamp:Value, rpc:Arc<Rpc>,
    docs:Arc<ShortMutex<HashMap<String,Arc<Document>>>>,
    caps:Value, idle_epoch:std::sync::atomic::AtomicU64,
}
impl Server {
    fn stop(&self){self.rpc.stop.notify_one();}
}
impl Drop for Server { fn drop(&mut self){self.stop();} }
struct Inner {
    core:PathBuf,projects:PathBuf,host:HostRequests,work:crate::session_runtime::work_admission::NativeWorkAdmission,
    servers:ShortMutex<HashMap<String,Arc<Server>>>,
    start:ShortMutex<HashMap<Scope,std::sync::Weak<Mutex<()>>>>,
}
#[derive(Clone)]
struct Lsp(Arc<Inner>);

pub(super) fn routes<S:Clone+Send+Sync+'static>(projects:PathBuf,broker:Option<HostRequests>,work:crate::session_runtime::work_admission::NativeWorkAdmission)->Router<S>{
    let (Some(core),Some(host))=(crate::bootstrap::runtime_core(),broker.filter(|h|h.has_android_binding())) else{return Router::new()};
    let state=Lsp(Arc::new(Inner{core:PathBuf::from(core),projects,host,work,
        servers:ShortMutex::new(HashMap::new()),start:ShortMutex::new(HashMap::new())}));
    Router::new().route("/api/local/lsp/bind",post(bind))
        .route("/api/local/lsp/retire",post(retire)).route("/api/local/lsp/abandon",post(abandon))
        .route("/api/lsp/open",post(open)).route("/api/lsp/change",post(change))
        .route("/api/lsp/close",post(close)).route("/api/lsp/stop",post(stop))
        .route("/api/lsp/hover",post(hover)).route("/api/lsp/definition",post(definition))
        .route("/api/lsp/completion",post(completion))
        .route("/api/lsp/diagnostics/ws",get(diagnostics))
        .layer(DefaultBodyLimit::max(8*1024*1024)).with_state(state)
}

impl Lsp {
    fn valid(&self,srv:&Server)->io::Result<()>{
        if !srv.rpc.alive.load(Ordering::Acquire){return Err(err("Language server exited"))}
        self.0.host.with_selected_runtime_stamp(&srv.stamp,||Ok(()))
    }
    fn server(&self,id:&str)->io::Result<Arc<Server>>{
        self.0.servers.lock().unwrap_or_else(|e|e.into_inner()).get(id).cloned().ok_or_else(||err("LSP server closed"))
    }
    fn doc(&self,owner:&Owner,require_current:bool)->io::Result<(Arc<Server>,Arc<Document>)>{
        let srv=self.server(&owner.server_id)?;
        if require_current {self.valid(&srv)?;}
        let doc=srv.docs.lock().unwrap_or_else(|e|e.into_inner()).get(&owner.document_id).cloned()
            .filter(|d|!d.closed.load(Ordering::Acquire)).ok_or_else(||err("LSP document owner changed"))?;
        Ok((srv,doc))
    }
    async fn bind(&self,req:&Bind)->io::Result<Value>{
        let stamp=self.0.host.selected_runtime_stamp(&req.profile,&req.runtime_id).await.map_err(|_|err("Android runtime is not current"))?;
        if stamp["ownerGeneration"]!=req.owner_generation || stamp["installIdentity"]!=req.install_identity ||
            stamp["executorRevision"].as_u64()!=Some(req.executor_revision) {
            return Err(err("Android LSP runtime owner changed"));
        }
        let root=self.0.projects.canonicalize()?;
        let workspace=PathBuf::from(&req.workspace).canonicalize()?;
        let path=PathBuf::from(&req.path).canonicalize()?;
        if !workspace.is_dir() || !path.is_file() || !workspace.starts_with(&root) || !path.starts_with(&workspace){
            return Err(err("LSP file is outside the selected shared workspace"));
        }
        let guest_root=PathBuf::from(&req.guest_root);
        if guest_root!=root && guest_root!=Path::new("/opt/agclio/projects") {return Err(err("Unrecognized shared project mount"))}
        let guest=guest_root.join(workspace.strip_prefix(&root).map_err(io::Error::other)?);
        let guest_file=guest.join(path.strip_prefix(&workspace).map_err(io::Error::other)?);
        let uri=path_uri(&guest_file)?;
        if req.language_id.is_empty() || req.language_id.chars().any(char::is_control) ||
            !req.argv.first().is_some_and(|arg|Path::new(arg).is_absolute()) || !Path::new(&req.cwd).is_absolute() ||
            req.argv.iter().any(|arg|arg.contains('\0')) || req.env.iter().any(|(k,v)|k.is_empty()||k.contains('=')||k.contains('\0')||v.contains('\0')){
            return Err(err("Invalid supervised LSP launch plan"));
        }
        let scope=Scope{profile:req.profile.clone(),runtime:req.runtime_id.clone(),stamp:stamp.to_string(),
            root:workspace,guest,argv:req.argv.clone(),cwd:PathBuf::from(&req.cwd),env:req.env.clone()};
        let gate={
            let mut locks=self.0.start.lock().unwrap_or_else(|e|e.into_inner());
            locks.retain(|_,v|v.strong_count()>0);
            if let Some(gate)=locks.get(&scope).and_then(std::sync::Weak::upgrade){gate}
            else {let gate=Arc::new(Mutex::new(()));locks.insert(scope.clone(),Arc::downgrade(&gate));gate}
        };
        let _admission=gate.lock().await;
        let existing={self.0.servers.lock().unwrap_or_else(|e|e.into_inner()).values().find(|s|s.scope==scope && self.valid(s).is_ok()).cloned()};
        let server=match existing {
            Some(s)=>{
                // Retrying the same ticket is idempotent; all other reused tickets are sealed by Runtime Core.
                let already=s.docs.lock().unwrap_or_else(|e|e.into_inner()).contains_key(&req.execution_id);
                if s.id!=req.execution_id && !already {
                    runtime_stdio::seal_unused_execution(&self.0.core,&req.execution_id).await?;
                }
                s
            },
            None=>self.start_server(scope,stamp,&req.execution_id).await?,
        };
        self.valid(&server)?;
        server.idle_epoch.fetch_add(1,Ordering::AcqRel);
        let (old,reserved)={
            let mut docs=server.docs.lock().unwrap_or_else(|e|e.into_inner());
            if let Some(doc)=docs.get(&req.execution_id) {
                if doc.uri!=uri || doc.language!=req.language_id{return Err(err("LSP binding replay scope changed"))}
                (None,None)
            } else {
                let old=docs.iter().find(|(_,d)|d.uri==uri).map(|(key,_)|key.clone()).and_then(|id|docs.remove(&id));
                let reserved=Document::new(uri.clone(),req.language_id.clone());
                docs.insert(req.execution_id.clone(),reserved.clone());
                (old,Some(reserved))
            }
        };
        if let Some(old)=old {
            let _guard=old.text.lock().await;
            old.closed.store(true,Ordering::Release);
            if old.opened.swap(false,Ordering::AcqRel){let _=server.rpc.notify("textDocument/didClose",json!({"textDocument":{"uri":old.uri}})).await;}
        }
        if let Some(reserved)=reserved {
            let state=Arc::downgrade(&self.0);
            let weak=Arc::downgrade(&reserved);
            let owner=Owner{server_id:server.id.clone(),document_id:req.execution_id.clone()};
            tokio::spawn(async move{
                if let Some(expired)=expired_reservation(weak,OBSERVATION_RESERVATION).await{
                    if let Some(state)=state.upgrade(){
                        // An abandoned editor has no live diagnostics subscriber. Close only its original document.
                        let _=Lsp(state).close_matching(owner,true,Some(&expired)).await;
                    }
                }
            });
        }
        Ok(json!({"success":true,"serverId":server.id,"documentId":req.execution_id,"executionId":server.id,
            "runtimeId":req.runtime_id,"profile":req.profile,"uri":uri,"workspaceUri":path_uri(&server.scope.guest)?,
            "capabilities":server.caps}))
    }

    async fn start_server(&self,scope:Scope,stamp:Value,id:&str)->io::Result<Arc<Server>>{
        let work=self.0.work.acquire_io()?;
        let record=runtime_stdio::fresh_execution_record(id)?;
        let frame=serde_json::to_vec(&json!({"argv":scope.argv,"env":scope.env,"owned_tree":true})).map_err(io::Error::other)?;
        if frame.len()>256*1024{return Err(err("LSP launch plan too large"))}
        let (mut child,writer,reader,mut stderr)=runtime_stdio::launch_runtime_admitted(
            &self.0.core,&scope.cwd,&frame,Some(&record),||self.0.host.with_selected_runtime_stamp(&stamp,||Ok(()))).await?;
        let rpc=Rpc::new(writer);
        let docs=Arc::new(ShortMutex::new(HashMap::<String,Arc<Document>>::new()));
        let diagnostics_docs=docs.clone();
        let root_uri=path_uri(&scope.guest)?;
        let reader_task=tokio::spawn(rpc.clone().read(reader,root_uri.clone(),move |params| {
            let Some(uri)=params["uri"].as_str() else{return};
            let docs=diagnostics_docs.lock().unwrap_or_else(|e|e.into_inner());
            for doc in docs.values().filter(|d|d.uri==uri && d.opened.load(Ordering::Acquire) && !d.closed.load(Ordering::Acquire)) {
                if params["version"].as_i64().is_some_and(|v|v!=doc.version.load(Ordering::Acquire)){continue;}
                if params["diagnostics"].is_array(){doc.diagnostics.send_replace(params.clone());}
            }
        }));
        // Do not block the protocol on stderr, and never retain arbitrary workspace/server logs.
        let stderr_task=tokio::spawn(async move { let mut buffer=[0u8;4096]; while stderr.read(&mut buffer).await.unwrap_or(0)>0 {} });
        let monitor_rpc=rpc.clone();let monitor_docs=docs.clone();let weak=Arc::downgrade(&self.0);let monitor_id=id.to_owned();
        tokio::spawn(async move {
            let _work=work;
            tokio::select!{_ = child.wait()=>{},_ = monitor_rpc.stop.notified()=>{let _=runtime_stdio::terminate(&mut child).await;}}
            monitor_rpc.disconnected().await;
            for doc in monitor_docs.lock().unwrap_or_else(|e|e.into_inner()).values(){
                doc.closed.store(true,Ordering::Release);
                doc.diagnostics.send_replace(json!({"closed":true,"diagnostics":[]}));
            }
            reader_task.abort();stderr_task.abort();
            if let Some(state)=weak.upgrade(){state.servers.lock().unwrap_or_else(|e|e.into_inner()).remove(&monitor_id);}
        });
        let initialize=rpc.request("initialize",json!({"processId":null,"rootUri":root_uri,"workspaceFolders":[{"uri":root_uri,"name":"workspace"}],
            "capabilities":{"general":{"positionEncodings":["utf-16"]},"workspace":{"configuration":true,"workspaceFolders":true,"applyEdit":false},
            "textDocument":{"publishDiagnostics":{"versionSupport":true},"completion":{"completionItem":{"snippetSupport":false,"insertReplaceSupport":false}}}}}),Duration::from_secs(20)).await;
        let result=match initialize{Ok(v)=>v,Err(e)=>{rpc.stop.notify_one();return Err(e);}};
        let caps=result["capabilities"].clone();
        if !caps.is_object() || caps["positionEncoding"].as_str().is_some_and(|encoding|encoding!="utf-16"){
            rpc.stop.notify_one();return Err(err("Language server did not negotiate UTF-16 LSP capabilities"))
        }
        if let Err(e)=rpc.notify("initialized",json!({})).await{rpc.stop.notify_one();return Err(e);}
        let server=Arc::new(Server{scope,id:id.to_owned(),stamp,rpc,docs,caps,idle_epoch:std::sync::atomic::AtomicU64::new(0)});
        self.0.servers.lock().unwrap_or_else(|e|e.into_inner()).insert(id.to_owned(),server.clone());
        Ok(server)
    }

    async fn edit(&self,request:Edit,is_open:bool)->io::Result<Value>{
        let (srv,doc)=self.doc(&request.owner,true)?;
        let mut old=doc.text.lock().await;
        self.valid(&srv)?;
        if doc.closed.load(Ordering::Acquire){return Err(err("LSP document closed"))}
        let current=doc.version.load(Ordering::Acquire);
        if is_open && doc.opened.load(Ordering::Acquire) && current==request.version && *old==request.text{return Ok(json!({"success":true,"version":current}));}
        if request.version<=current || (is_open==doc.opened.load(Ordering::Acquire)){return Err(err("Unexpected LSP document version"))}
        let sync=&srv.caps["textDocumentSync"];
        let kind=sync.as_i64().or_else(||sync["change"].as_i64()).unwrap_or(0);
        if !is_open && kind==0{return Err(err("Language server does not support document changes"));}
        doc.version.store(request.version,Ordering::Release);
        doc.opened.store(true,Ordering::Release);
        doc.diagnostics.send_replace(json!({"uri":doc.uri,"version":request.version,"diagnostics":[]}));
        let result=if is_open{srv.rpc.notify("textDocument/didOpen",json!({"textDocument":{"uri":doc.uri,"languageId":doc.language,"version":request.version,"text":request.text}})).await}
        else{
            let changed=if kind==2 {let (line,column)=end_position(&old);
                json!({"range":{"start":{"line":0,"character":0},"end":{"line":line,"character":column}},"text":request.text})}
                else{json!({"text":request.text})};
            srv.rpc.notify("textDocument/didChange",json!({"textDocument":{"uri":doc.uri,"version":request.version},"contentChanges":[changed]})).await
        };
        if let Err(error)=result{srv.stop();return Err(error);}
        *old=request.text;
        Ok(json!({"success":true,"version":request.version}))
    }

    async fn query(&self,req:Position,method:&str,capability:&str)->io::Result<Value>{
        let (srv,doc)=self.doc(&req.owner,true)?;
        if srv.caps[capability].is_null()||srv.caps[capability]==false{return Err(err("Native language server does not advertise this capability"));}
        {let _text=doc.text.lock().await;
        if !doc.opened.load(Ordering::Acquire)||doc.version.load(Ordering::Acquire)!=req.version {return Err(err("LSP document revision changed"));}}
        let value=srv.rpc.request(method,json!({"textDocument":{"uri":doc.uri},"position":{"line":req.line,"character":req.character}}),Duration::from_secs(8)).await?;
        self.valid(&srv)?;
        if doc.closed.load(Ordering::Acquire)||doc.version.load(Ordering::Acquire)!=req.version{return Err(err("LSP document revision changed"));}
        Ok(json!({"success":true,"result":value,"version":req.version}))
    }
    async fn close(&self,owner:Owner,stop_server:bool)->io::Result<Value>{
        self.close_matching(owner,stop_server,None).await
    }
    async fn close_matching(&self,owner:Owner,stop_server:bool,expected:Option<&Arc<Document>>)->io::Result<Value>{
        let srv=self.server(&owner.server_id)?;
        let doc={take_document(&mut srv.docs.lock().unwrap_or_else(|e|e.into_inner()),&owner.document_id,expected)};
        if let Some(doc)=doc{
            let _text=doc.text.lock().await;
            doc.closed.store(true,Ordering::Release);
            if doc.opened.swap(false,Ordering::AcqRel){let _=srv.rpc.notify("textDocument/didClose",json!({"textDocument":{"uri":doc.uri}})).await;}
            doc.diagnostics.send_replace(json!({"closed":true,"diagnostics":[]}));
            let no_docs=srv.docs.lock().unwrap_or_else(|e|e.into_inner()).is_empty();
            if no_docs{
                if stop_server {srv.stop();}
                else {
                    let weak=Arc::downgrade(&srv);
                    let epoch=srv.idle_epoch.load(Ordering::Acquire);
                    tokio::spawn(async move{
                        tokio::time::sleep(Duration::from_secs(15)).await;
                        if let Some(s)=weak.upgrade(){
                            if s.idle_epoch.load(Ordering::Acquire)==epoch && s.docs.lock().unwrap_or_else(|e|e.into_inner()).is_empty(){s.stop();}
                        }
                    });
                }
            }
        }
        Ok(json!({"success":true}))
    }
}

fn end_position(text:&str)->(usize,usize){
    let mut lines=text.split('\n');let first=lines.next().unwrap_or("");let mut last=first;let mut line=0;
    for current in lines{last=current;line+=1;}
    (line,last.strip_suffix('\r').unwrap_or(last).encode_utf16().count())
}
async fn bind(State(s):State<Lsp>,Json(req):Json<Bind>)->Response{
    match s.bind(&req).await{Ok(v)=>ok(v),Err(e)=>{runtime_stdio::seal_failed_unstarted(&s.0.core,&req.execution_id).await;failed(e)}}
}
#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
struct Execution{execution_id:String}
async fn retire(State(s):State<Lsp>,Json(req):Json<Execution>)->Response{
    if let Ok(server)=s.server(&req.execution_id){server.stop();}
    ok(json!({"success":true}))
}
async fn abandon(State(s):State<Lsp>,Json(req):Json<Execution>)->Response{
    let owner={s.0.servers.lock().unwrap_or_else(|e|e.into_inner()).values().find_map(|srv|
        srv.docs.lock().unwrap_or_else(|e|e.into_inner()).contains_key(&req.execution_id).then(||Owner{server_id:srv.id.clone(),document_id:req.execution_id.clone()}))};
    if let Some(owner)=owner{let _=s.close(owner,true).await;}
    else if let Ok(server)=s.server(&req.execution_id){server.stop();}
    else {runtime_stdio::seal_failed_unstarted(&s.0.core,&req.execution_id).await;}
    ok(json!({"success":true}))
}
async fn open(State(s):State<Lsp>,Json(req):Json<Edit>)->Response{match s.edit(req,true).await{Ok(v)=>ok(v),Err(e)=>failed(e)}}
async fn change(State(s):State<Lsp>,Json(req):Json<Edit>)->Response{match s.edit(req,false).await{Ok(v)=>ok(v),Err(e)=>failed(e)}}
async fn close(State(s):State<Lsp>,Json(owner):Json<Owner>)->Response{match s.close(owner,false).await{Ok(v)=>ok(v),Err(e)=>failed(e)}}
async fn stop(State(s):State<Lsp>,Json(owner):Json<Owner>)->Response{match s.close(owner,true).await{Ok(v)=>ok(v),Err(e)=>failed(e)}}
async fn hover(State(s):State<Lsp>,Json(req):Json<Position>)->Response{match s.query(req,"textDocument/hover","hoverProvider").await{Ok(v)=>ok(v),Err(e)=>failed(e)}}
async fn definition(State(s):State<Lsp>,Json(req):Json<Position>)->Response{match s.query(req,"textDocument/definition","definitionProvider").await{Ok(v)=>ok(v),Err(e)=>failed(e)}}
async fn completion(State(s):State<Lsp>,Json(req):Json<Position>)->Response{match s.query(req,"textDocument/completion","completionProvider").await{Ok(v)=>ok(v),Err(e)=>failed(e)}}
async fn diagnostics(State(s):State<Lsp>,Query(owner):Query<Owner>,ws:WebSocketUpgrade)->Response{
    match s.doc(&owner,true){Ok((srv,doc))=>ws.on_upgrade(move|socket|stream_diagnostics(s,srv,doc,owner,socket)).into_response(),Err(e)=>failed(e)}
}
async fn stream_diagnostics(s:Lsp,srv:Arc<Server>,doc:Arc<Document>,owner:Owner,mut socket:WebSocket){
    // Only a successful upgrade claims the existing document reservation.
    // A late/duplicate socket cannot retire the actual observing owner.
    if !doc.claim_observation(){return;}
    let mut rx=doc.diagnostics.subscribe();
    loop{
        if s.valid(&srv).is_err()||doc.closed.load(Ordering::Acquire){break;}
        let value=rx.borrow_and_update().clone();
        if socket.send(Message::Text(value.to_string().into())).await.is_err(){break;}
        tokio::select!{result=rx.changed()=>{if result.is_err(){break;}},message=socket.recv()=>{if message.is_none()||matches!(message,Some(Ok(Message::Close(_)))|Some(Err(_))){break;}}}
    }
    let _=s.close_matching(owner,false,Some(&doc)).await;
}
#[cfg(test)]
mod tests{
    use super::*;
    #[tokio::test]
    async fn unobserved_reservation_expires_once_but_attached_or_closed_doc_does_not(){
        let abandoned=Document::new("file:///work/a.rs".into(),"rust".into());
        let attached=Document::new("file:///work/b.rs".into(),"rust".into());
        let closed=Document::new("file:///work/c.rs".into(),"rust".into());
        assert!(attached.claim_observation());
        assert!(!attached.claim_observation());
        closed.closed.store(true,Ordering::Release);
        let delay=Duration::from_millis(1);
        assert!(Arc::ptr_eq(&expired_reservation(Arc::downgrade(&abandoned),delay).await.unwrap(),&abandoned));
        assert!(!abandoned.claim_observation());
        assert!(expired_reservation(Arc::downgrade(&abandoned),delay).await.is_none());
        assert!(expired_reservation(Arc::downgrade(&attached),delay).await.is_none());
        assert!(expired_reservation(Arc::downgrade(&closed),delay).await.is_none());
    }
    #[test]
    fn delayed_reservation_close_never_removes_replacement_or_other_document(){
        let old=Document::new("file:///work/a.rs".into(),"rust".into());
        let replacement=Document::new("file:///work/a.rs".into(),"rust".into());
        let other=Document::new("file:///work/b.rs".into(),"rust".into());
        let mut docs=HashMap::from([("same".into(),replacement.clone()),("other".into(),other.clone())]);
        assert!(take_document(&mut docs,"same",Some(&old)).is_none());
        assert!(Arc::ptr_eq(&docs["same"],&replacement));
        assert!(Arc::ptr_eq(&take_document(&mut docs,"same",Some(&replacement)).unwrap(),&replacement));
        assert!(Arc::ptr_eq(&docs["other"],&other));
    }
    #[test]fn utf16_crlf_end_and_uri(){assert_eq!(end_position("a\r\n🚀"),(1,2));assert_eq!(end_position("x\n"),(1,0));assert_eq!(path_uri(Path::new("/opt/agclio/projects/a b/中.rs")).unwrap(),"file:///opt/agclio/projects/a%20b/%E4%B8%AD.rs");}
    #[tokio::test] async fn framed_utf8_and_duplicate_length(){
        let msg=json!({"jsonrpc":"2.0","id":1,"result":"中"}).to_string();
        let raw=format!("Content-Length: {}\r\n\r\n{}",msg.len(),msg);
        let mut good=tokio::io::BufReader::new(raw.as_bytes());
        assert_eq!(super::super::lsp_rpc::read_frame(&mut good).await.unwrap()["result"],"中");
        let mut bad=tokio::io::BufReader::new(&b"Content-Length: 4\r\nContent-Length: 4\r\n\r\nnull"[..]);
        assert!(super::super::lsp_rpc::read_frame(&mut bad).await.is_err());
    }
}
