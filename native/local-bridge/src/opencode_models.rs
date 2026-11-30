//! Model discovery port of Go opencode/{providers,capabilities}. No model execution.
use futures_util::{stream, StreamExt};
use reqwest::{Client, RequestBuilder};
use serde_json::{json, Value};
use std::{collections::{BTreeMap, HashMap}, fs, io::{self, Read}, os::unix::fs::OpenOptionsExt, path::{Path, PathBuf}, time::{Duration, SystemTime}};
const CATALOG_LIMIT: u64 = 64 * 1024 * 1024;
const CATALOG_MAX_AGE: Duration = Duration::from_secs(86400);
const IMAGE: &[&str] = &["image","images","vision","image_input"];
const REASON: &[&str] = &["reasoning","thinking","include_reasoning","reasoning_effort"];
const TOOLS: &[&str] = &["tools","tool_use","tool-use","tool_calls","tool_call","tool-calling","tool_calling","function_calling","function-calling"];
#[derive(Default, Clone, Copy)]
struct Caps { images: Option<bool>, reasoning: Option<bool>, tools: Option<bool>, context: u64, output: u64 }
impl Caps {
    fn fill(&mut self, other: Caps) -> bool {
        let detected = (self.images.is_none() && other.images.is_some()) ||
            (self.reasoning.is_none() && other.reasoning.is_some()) || (self.tools.is_none() && other.tools.is_some());
        self.images = self.images.or(other.images);
        self.reasoning = self.reasoning.or(other.reasoning);
        self.tools = self.tools.or(other.tools);
        if self.context == 0 { self.context = other.context; }
        if self.output == 0 { self.output = other.output; }
        detected
    }
}
fn strings(v: &Value) -> Option<Vec<String>> {
    v.as_array().map(|a| a.iter().filter_map(|v| v.as_str().map(|s| s.trim().to_ascii_lowercase())).collect())
}
fn has(list: &[String], words: &[&str]) -> bool { list.iter().any(|s| words.contains(&s.as_str())) }
fn first_bool(v: &Value, keys: &[&str]) -> Option<bool> { keys.iter().find_map(|k| v[*k].as_bool()) }
fn first_int(v: &Value, keys: &[&str]) -> u64 {
    keys.iter().find_map(|k| v[*k].as_u64().or_else(|| v[*k].as_str()?.parse().ok()).filter(|n| *n>0)).unwrap_or(0)
}
fn modalities(v: &Value) -> Option<bool> {
    if let Some(a) = strings(v).filter(|a| !a.is_empty()) { return Some(has(&a, &["image","images","vision"])); }
    v.as_str().filter(|s| !s.is_empty()).map(|s| s.split("->").next().unwrap_or("").to_ascii_lowercase().contains("image"))
}
fn endpoint(d: &Value) -> Caps {
    let arch = &d["architecture"];
    let top = &d["top_provider"];
    let mut c = Caps::default();
    c.images = [&arch["input_modalities"],&d["input_modalities"],&d["supported_input_modalities"],&d["modalities"]["input"],&d["modalities"],&arch["modality"]]
        .into_iter().find_map(modalities).or_else(|| first_bool(d,&["supports_vision","supports_image_input","supports_images","vision"]))
        .or_else(|| match d["type"].as_str().unwrap_or("").to_ascii_lowercase().as_str() { "vlm"=>Some(true), "llm"=>Some(false), _=>None });
    let cv=&d["capabilities"];
    if cv.is_object() {
        c.images=c.images.or_else(|| first_bool(cv,&["vision","image_input","images","supports_vision"]));
        c.reasoning=first_bool(cv,&["reasoning","thinking"]);
        c.tools=first_bool(cv,&["function_calling","tools","tool_call","tool_calling","tool_use"]);
    } else if let Some(a)=strings(cv) {
        if c.images.is_none() && has(&a,IMAGE) { c.images=Some(true); }
        if has(&a,REASON) { c.reasoning=Some(true); }
        if has(&a,TOOLS) { c.tools=Some(true); }
    }
    if let Some(params)=strings(&d["supported_parameters"]).filter(|a| !a.is_empty()) {
        c.reasoning=c.reasoning.or(Some(has(&params,&["reasoning","include_reasoning"])));
        c.tools=c.tools.or(Some(has(&params,&["tools","tool_choice"])));
    }
    c.reasoning=c.reasoning.or_else(|| first_bool(d,&["supports_reasoning","reasoning"]));
    c.tools=c.tools.or_else(|| first_bool(d,&["supports_tools","supports_function_calling","function_calling","tool_call"]));
    c.context=first_int(d,&["context_length","max_context_length","context_window","max_model_len","max_input_tokens","input_token_limit","inputTokenLimit"]);
    if c.context==0 { c.context=first_int(top,&["context_length"]); }
    c.output=first_int(top,&["max_completion_tokens"]);
    if c.output==0 { c.output=first_int(d,&["max_output_tokens","max_completion_tokens","output_token_limit","outputTokenLimit"]); }
    c
}
#[derive(Default)]
struct Catalog { exact: HashMap<String,Vec<Caps>>, last: HashMap<String,Vec<Caps>> }
fn catalog_caps(v:&Value)->Caps {
    Caps { images: modalities(&v["modalities"]["input"]).or(Some(v["attachment"].as_bool()==Some(true))),
        reasoning:Some(v["reasoning"].as_bool()==Some(true)), tools:v["tool_call"].as_bool(),
        context:first_int(&v["limit"],&["context"]),output:first_int(&v["limit"],&["output"]) }
}
fn parse_catalog(v:&Value)->Option<Catalog> {
    let mut c=Catalog::default();
    for provider in v.as_object()?.values() {
        if let Some(models)=provider["models"].as_object() {
            for (id, model) in models {
                let id=id.trim().to_ascii_lowercase();
                if id.is_empty() { continue; }
                let cap=catalog_caps(model);
                c.exact.entry(id.clone()).or_default().push(cap);
                c.last.entry(id.rsplit('/').next().unwrap_or(&id).to_owned()).or_default().push(cap);
            }
        }
    }
    (!c.exact.is_empty()).then_some(c)
}
fn most_common(values: impl Iterator<Item=u64>)->u64 {
    let mut counts=BTreeMap::<u64,usize>::new();
    for v in values.filter(|n| *n>0) { *counts.entry(v).or_default()+=1; }
    let mut best=(0,0);
    for (n,count) in counts { if count>best.1 {best=(n,count);} }
    best.0
}
fn majority(values: impl Iterator<Item=Option<bool>>)->Option<bool> {
    let (mut yes,mut total)=(0,0);
    for v in values.flatten() { total+=1; if v { yes+=1; } }
    (total>0).then_some(yes*2>=total)
}
impl Catalog {
    fn lookup(&self,id:&str)->Option<Caps> {
        let id=id.trim().to_ascii_lowercase();
        let mut keys=vec![id.as_str()];
        for sep in [':','@'] { if let Some((k,_))=id.split_once(sep) { if !k.is_empty() && !keys.contains(&k) { keys.push(k); } } }
        let found=keys.iter().find_map(|k| self.exact.get(*k)).or_else(|| keys.iter().find_map(|k| self.last.get(k.rsplit('/').next().unwrap_or(k))))?;
        Some(Caps { images:majority(found.iter().map(|c|c.images)),reasoning:majority(found.iter().map(|c|c.reasoning)),tools:majority(found.iter().map(|c|c.tools)),
            context:most_common(found.iter().map(|c|c.context)), output:most_common(found.iter().map(|c|c.output)) })
    }
}
fn paths(dir:&Path)->Vec<PathBuf> {
    let mut p=vec![dir.join("models_catalog.json")];
    if let Some(home)=dir.parent().and_then(Path::parent) { p.push(home.join(".cache/opencode/models.json")); }
    p
}
fn read_catalog(path:&Path,fresh:bool)->Option<Value> {
    if path.canonicalize().ok()?.as_path()!=path { return None; }
    let f=fs::OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW|libc::O_NONBLOCK).open(path).ok()?;
    let meta=f.metadata().ok()?;
    if !meta.is_file()||meta.len()>CATALOG_LIMIT {return None;}
    if fresh && SystemTime::now().duration_since(meta.modified().ok()?).ok()?>CATALOG_MAX_AGE {return None;}
    let mut bytes=Vec::new();
    f.take(CATALOG_LIMIT+1).read_to_end(&mut bytes).ok()?;
    if bytes.len() as u64>CATALOG_LIMIT {return None;}
    serde_json::from_slice(&bytes).ok()
}
pub(crate) fn reserved_provider(dir:&Path,id:&str)->bool {
    paths(dir).iter().filter_map(|p| read_catalog(p,false)).any(|v| v.get(id).is_some())
}
fn error(message:&'static str)->io::Error { io::Error::new(io::ErrorKind::InvalidData,message) }
async fn response_json(request:RequestBuilder, limit:u64)->io::Result<Value> {
    let mut resp=request.send().await.map_err(|_| error("Model discovery connection failed"))?;
    if !resp.status().is_success() {return Err(io::Error::new(io::ErrorKind::InvalidData,format!("Model discovery HTTP {}",resp.status().as_u16())));}
    if resp.content_length().is_some_and(|n|n>limit) {return Err(error("Model discovery response too large"));}
    let mut body=Vec::new();
    while let Some(chunk)=resp.chunk().await.map_err(|_|error("Model discovery response interrupted"))? {
        if body.len() as u64+chunk.len() as u64>limit {return Err(error("Model discovery response too large"));}
        body.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&body).map_err(|_|error("Model discovery response is not JSON"))
}
async fn catalog(http:&Client,dir:&Path)->Option<Catalog> {
    for path in paths(dir) { if let Some(c)=read_catalog(&path,true).as_ref().and_then(parse_catalog) {return Some(c);} }
    if let Ok(v)=response_json(http.get("https://models.dev/api.json").timeout(Duration::from_secs(12)),CATALOG_LIMIT).await {
        if let Some(c)=parse_catalog(&v) {
            let _=super::opencode_config::write_json_limit(&dir.join("models_catalog.json"),&v,CATALOG_LIMIT);
            return Some(c);
        }
    }
    paths(dir).iter().find_map(|p|read_catalog(p,false).as_ref().and_then(parse_catalog))
}
struct Found { id:String, name:String, caps:Caps, from:Vec<&'static str> }
impl Found {
    fn fill(&mut self,c:Caps,source:&'static str) {if self.caps.fill(c) { self.from.push(source); }}
    fn public(&self)->Value {
        json!({"id":self.id,"name":self.name,"context_length":self.caps.context,"max_output_tokens":self.caps.output,
            "images":self.caps.images==Some(true),"reasoning":self.caps.reasoning==Some(true),"no_tools":self.caps.tools==Some(false),"detected":self.from.join(" + ")})
    }
}
fn request_key(request:RequestBuilder,key:&str,anthropic:bool)->RequestBuilder {
    if key.is_empty() {request} else if anthropic {request.header("x-api-key",key).header("anthropic-version","2023-06-01")} else {request.bearer_auth(key)}
}
pub(crate) async fn discover(dir:PathBuf,base:String,key:String,anthropic:bool)->io::Result<Value> {
    let http=Client::builder().redirect(reqwest::redirect::Policy::none()).connect_timeout(Duration::from_secs(8)).build()
        .map_err(|_|error("Model discovery client unavailable"))?;
    let (list,cat)=tokio::join!(
        response_json(request_key(http.get(format!("{base}/models")).timeout(Duration::from_secs(20)),&key,anthropic),16*1024*1024),
        catalog(&http,&dir));
    let list=list?;
    if !list.is_object() {return Err(error("Invalid model list"));}
    let entries=list["data"].as_array().map(Vec::as_slice).unwrap_or_default();
    let native=list["models"].as_array().map(Vec::as_slice).unwrap_or_default();
    let ollama=!anthropic&&(!native.is_empty()||url::Url::parse(&base).ok().and_then(|u|u.port())==Some(11434)||
        entries.iter().any(|d|matches!(d["owned_by"].as_str().unwrap_or("").to_ascii_lowercase().as_str(),"library"|"ollama")));
    let mut found=Vec::new();
    for d in entries {
        let id=d["id"].as_str().unwrap_or("").trim();
        if id.is_empty(){continue;}
        let name=d["display_name"].as_str().filter(|s|!s.is_empty()).or_else(||d["name"].as_str()).unwrap_or("");
        let mut f=Found{id:id.to_owned(),name:name.to_owned(),caps:Caps::default(),from:vec![]};
        f.fill(endpoint(d),"endpoint");
        found.push(f);
    }
    for d in native {
        let id=d["model"].as_str().filter(|s|!s.is_empty()).or_else(||d["name"].as_str()).unwrap_or("");
        if !id.is_empty(){found.push(Found{id:id.to_owned(),name:d["name"].as_str().unwrap_or("").to_owned(),caps:Caps::default(),from:vec![]});}
    }
    if ollama {
        let root=base.strip_suffix("/v1").or_else(||base.strip_suffix("/api")).unwrap_or(&base);
        let jobs=stream::iter(found.iter().take(64).map(|f|f.id.clone()).collect::<Vec<_>>()).map(|id|{
            let http=&http;let key=&key;
            async move {
                let v=response_json(request_key(http.post(format!("{root}/api/show")).json(&json!({"model":id})).timeout(Duration::from_secs(6)),key,false),4*1024*1024).await.ok()?;
                let a=strings(&v["capabilities"]).filter(|a|!a.is_empty())?;
                Some((id,Caps{images:Some(has(&a,&["vision"])),reasoning:Some(has(&a,&["thinking"])),tools:Some(has(&a,&["tools"])),..Caps::default()}))
            }
        }).buffer_unordered(6);
        futures_util::pin_mut!(jobs);
        let mut shown=HashMap::new();
        let _=tokio::time::timeout(Duration::from_secs(15),async {
            while let Some(entry)=jobs.next().await {if let Some((id,c))=entry{shown.insert(id,c);}}
        }).await;
        for f in &mut found {if let Some(c)=shown.get(&f.id){f.fill(*c,"ollama");}}
    }
    if let Some(cat)=cat {
        for f in &mut found {
            if let Some(mut c)=cat.lookup(&f.id) {
                if ollama { c.context=0;c.output=0; }
                f.fill(c,"models.dev");
            }
        }
    }
    found.sort_by(|a,b|a.id.cmp(&b.id));
    Ok(json!({"success":true,"models":found.iter().map(Found::public).collect::<Vec<_>>()}))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn explicit_false_and_limits_win_over_catalog() {
        let mut c=endpoint(&json!({"architecture":{"input_modalities":["text"]},"supported_parameters":["tools"],"context_length":100}));
        c.fill(Caps{images:Some(true),reasoning:Some(true),tools:Some(false),context:999,output:20});
        assert_eq!(c.images,Some(false));assert_eq!(c.reasoning,Some(false));assert_eq!(c.tools,Some(true));assert_eq!(c.context,100);assert_eq!(c.output,20);
    }
    #[test]
    fn catalog_matches_gateway_suffix_and_majority() {
        let c=parse_catalog(&json!({"one":{"models":{"m":{"reasoning":true,"limit":{"context":30}}}},"two":{"models":{"m":{"reasoning":false,"limit":{"context":20}}}}})).unwrap();
        let v=c.lookup("gateway/m:free").unwrap();assert_eq!(v.reasoning,Some(true));assert_eq!(v.context,20);
    }
}
