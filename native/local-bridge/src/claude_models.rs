//! Port of the existing Go provider discovery, diagnostics and explicit test.
//! Credentials stay in the selected provider's origin; never follow redirects.
use super::*;
use reqwest::{Client,Response as HttpResponse,Url};
use futures_util::StreamExt;
use std::time::Instant;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Request {
    config_dir:PathBuf,
    id:Option<String>,
    provider:Option<Value>,
    #[serde(default)] free_only:bool,
    model:Option<String>,
}
fn val<'a>(v:&'a Value,k:&str)->&'a str {v[k].as_str().unwrap_or("").trim()}
fn lookup<'a>(v:&'a Value,path:&str)->&'a Value{
    if path.is_empty(){return v;}
    path.split('.').fold(v,|a,k|&a[k])
}
fn string(v:&Value)->String{
    match v{Value::String(s)=>s.trim().into(),Value::Number(n)=>n.to_string(),Value::Bool(b)=>b.to_string(),_=>String::new()}
}
fn number(v:&Value)->u64{v.as_u64().or_else(||v.as_str().and_then(|s|s.trim().parse().ok())).unwrap_or(0)}
fn pick(v:&Value,m:&Value,key:&str,defaults:&[&str])->(String,String){
    let path=val(m,key);
    if !path.is_empty(){return (string(lookup(v,path)),path.into());}
    defaults.iter().find_map(|p|{let s=string(lookup(v,p));(!s.is_empty()).then(||(s,(*p).into()))}).unwrap_or_default()
}
fn num(v:&Value,m:&Value,key:&str,defaults:&[&str])->u64{
    let path=val(m,key);
    if !path.is_empty(){return number(lookup(v,path));}
    defaults.iter().map(|p|number(lookup(v,p))).find(|n|*n>0).unwrap_or(0)
}
fn sample(v:&Value)->String{
    match v{Value::Array(a)=>format!("[{} items]",a.len()),Value::Object(_)=>"{…}".into(),Value::Null=>"null".into(),_=>string(v).chars().take(48).collect()}
}
fn keys(v:&Value,prefix:&str,depth:usize,out:&mut Vec<Value>){
    if let Some(obj)=v.as_object(){for (k,v) in obj{
        if out.len()>=60{break;}
        let p=format!("{prefix}{k}");
        if v.is_object()&&depth<2{keys(v,&format!("{p}."),depth+1,out);}
        else{out.push(json!({"path":p,"sample":sample(v)}));}
    }}
}
fn shape(v:&Value,path:&str,depth:usize,out:&mut Vec<Value>){
    if out.len()>=6{return;}
    if let Some(a)=v.as_array(){
        if let Some(first)=a.first().filter(|x|x.is_object()||x.is_string()){
            let mut fields=Vec::new();keys(first,"",0,&mut fields);
            out.push(json!({"path":path,"count":a.len(),"strings":first.is_string(),"keys":fields}));
        }
    }else if depth<3{if let Some(obj)=v.as_object(){for(k,v)in obj{
        shape(v,&if path.is_empty(){k.clone()}else{format!("{path}.{k}")},depth+1,out);
    }}}
}
fn entries<'a>(v:&'a Value,m:&Value,lists:&[Value])->io::Result<&'a Vec<Value>>{
    let path=val(m,"list_path");
    if !path.is_empty(){return lookup(v,path).as_array().ok_or_else(||invalid("Configured model list path not found"));}
    v.as_array().or_else(||["data","models","items","results","result","list","model_list"].iter().find_map(|k|v[*k].as_array()))
        .or_else(||v.as_object().and_then(|o|o.values().find_map(|v|v.as_array().filter(|a|!a.is_empty()))))
        .or_else(||lists.first().and_then(|l|lookup(v,val(l,"path")).as_array())).ok_or_else(||invalid("No model list in provider response"))
}
fn model(v:&Value,m:&Value,free:bool)->Option<Value>{
    let item=if v.is_string(){json!({"id":v})}else{v.clone()};
    let (id,field)=pick(&item,m,"id_field",&["id","model","name","slug","model_id","modelId"]);
    let prefix=val(m,"strip_prefix");
    let prefix=if prefix.is_empty()&&field=="name"{"models/"}else{prefix};
    let id=id.strip_prefix(prefix).unwrap_or(&id).trim();
    if !model_id(id){return None;}
    let params=item["supported_parameters"].as_array();
    if free&&(!(id.ends_with(":free")||(string(&item["pricing"]["prompt"])=="0"&&string(&item["pricing"]["completion"])=="0"))
        ||params.is_some_and(|a|!a.iter().any(|v|v=="tools"))){return None;}
    let (name,_)=pick(&item,m,"name_field",&["display_name","displayName","name","title"]);
    let context=num(&item,m,"context_field",&["context_length","max_input_tokens","context_window","contextWindow","max_context_length","context_size","input_token_limit","inputTokenLimit","max_model_len","top_provider.context_length"]);
    let mut output=num(&item,m,"max_output_field",&["max_output_tokens","max_completion_tokens","output_token_limit","outputTokenLimit","top_provider.max_completion_tokens"]);
    if output==0&&val(m,"max_output_field").is_empty()&&number(&item["max_input_tokens"])>0{output=number(&item["max_tokens"]);}
    Some(json!({"id":id,"name":if name==id||name==format!("models/{id}"){String::new()}else{name},"context_length":context,
        "max_output_tokens":output,"can_think":params.is_some_and(|a|a.iter().any(|v|v=="reasoning"||v=="include_reasoning"))}))
}
fn url(s:&str)->io::Result<Url>{
    let u=Url::parse(s).map_err(|_|invalid("Invalid provider URL"))?;
    if u.host_str().is_none()||!u.username().is_empty()||u.password().is_some()||u.fragment().is_some()
        || !(u.scheme()=="https"||(u.scheme()=="http"&&matches!(u.host_str(),Some("localhost"|"127.0.0.1"|"[::1]")))){
        return Err(invalid("Provider requires HTTPS or loopback HTTP"));
    }
    Ok(u)
}
fn set_query(u:&mut Url,k:&str,v:&str){
    if k.is_empty()||v.is_empty(){return;}
    let pairs=u.query_pairs().filter(|(key,_)|key!=k).map(|(k,v)|(k.into_owned(),v.into_owned())).collect::<Vec<_>>();
    u.query_pairs_mut().clear().extend_pairs(pairs).append_pair(k,v);
}
fn next(v:&Value,m:&Value,current:&Url,base:&Url)->io::Result<(Option<Url>,String)>{
    let mode=val(m,"pagination");
    let mode=if !mode.is_empty(){mode}else if val(v,"next").starts_with("http"){"next_url"}
        else if v["has_more"]==true&&!val(v,"last_id").is_empty(){"cursor"}
        else if !val(v,"next_page_token").is_empty()||!val(v,"nextPageToken").is_empty(){"token"}else{"none"};
    let mut u=current.clone();
    match mode{
        "none"=>return Ok((None,mode.into())),
        "cursor"=>{
            let more=val(m,"more_field");if lookup(v,if more.is_empty(){"has_more"}else{more})!=&json!(true){return Ok((None,mode.into()));}
            let (cursor,_)=pick(v,m,"next_field",&["last_id"]);if cursor.is_empty(){return Ok((None,mode.into()));}
            let p=val(m,"page_param");set_query(&mut u,if p.is_empty(){"after_id"}else{p},&cursor);
            if number(&m["page_size"])==0&&v.get("first_id").is_some(){set_query(&mut u,"limit","1000");}
        },
        "token"=>{
            let (token,path)=pick(v,m,"next_field",&["next_page_token","nextPageToken"]);if token.is_empty(){return Ok((None,mode.into()));}
            let p=val(m,"page_param");set_query(&mut u,if !p.is_empty(){p}else if path=="nextPageToken"{"pageToken"}else{"page_token"},&token);
        },
        "next_url"=>{
            let (n,_)=pick(v,m,"next_field",&["next","next_url","links.next"]);if n.is_empty(){return Ok((None,mode.into()));}
            let joined=base.join(&n).map_err(|_|invalid("Invalid next page URL"))?;
            u=url(joined.as_str())?;
        },
        _=>return Err(invalid("Unknown model pagination mode")),
    }
    if u.origin()!=base.origin(){return Err(invalid("Provider pagination changed origin; credentials not forwarded"));}
    Ok((Some(u),mode.into()))
}
fn provider(req:&Request)->io::Result<Value>{
    let dir=root(&req.config_dir)?;
    let (catalog,_)=catalog(&dir)?;
    let id=req.id.as_deref().or_else(||req.provider.as_ref().and_then(|p|p["id"].as_str())).unwrap_or("");
    let saved=catalog["providers"].as_array().unwrap().iter().find(|p|p["id"]==id);
    let mut p=req.provider.clone().or_else(||saved.cloned()).ok_or_else(||invalid("Unknown provider"))?;
    if let Some(old)=saved{
        let same_origin=url(val(&p,"base_url"))?.origin()==url(val(old,"base_url"))?.origin()
            && val(&p,"models_url")==val(old,"models_url");
        if val(&p,"api_key").is_empty(){
            if !same_origin{return Err(invalid("Enter a key for the changed provider endpoint"));}
            p["api_key"]=old["api_key"].clone();
        }
        for field in ["headers","extra_env"]{
            let mut merged=if same_origin{old[field].as_object().cloned().unwrap_or_default()}else{serde_json::Map::new()};
            if let Some(map)=p[field].as_object(){for(k,v)in map{if v.as_str().is_some_and(|s|!s.is_empty()){merged.insert(k.clone(),v.clone());}}}
            p[field]=Value::Object(merged);
        }
    }
    if val(&p,"api_key").is_empty(){return Err(invalid("Enter provider API key first"));}
    endpoint(val(&p,"base_url"))?;
    Ok(p)
}
fn headers(p:&Value,listing:bool,router:bool)->io::Result<reqwest::header::HeaderMap>{
    use reqwest::header::{HeaderMap,HeaderName,HeaderValue};
    let mut map=HeaderMap::new();
    let key=val(p,"api_key");
    let mut add=|k:&str,v:&str|->io::Result<()>{
        let name=HeaderName::from_bytes(k.as_bytes()).map_err(|_|invalid("Invalid provider header"))?;
        let mut value=HeaderValue::from_str(v).map_err(|_|invalid("Invalid provider header value"))?;
        if matches!(k.to_ascii_lowercase().as_str(),"authorization"|"x-api-key"){value.set_sensitive(true);}
        map.insert(name,value);Ok(())
    };
    if listing||p["auth_mode"]!="x-api-key"{add("authorization",&format!("Bearer {key}"))?;}
    if (listing&&!router)||(!listing&&p["auth_mode"]=="x-api-key"){add("x-api-key",key)?;}
    if !listing||!router{add("anthropic-version","2023-06-01")?;}
    if let Some(headers)=p["headers"].as_object(){for(k,v)in headers{
        if matches!(k.to_ascii_lowercase().as_str(),"authorization"|"x-api-key"|"host"|"content-length"|"transfer-encoding"){return Err(invalid("Conflicting provider header"));}
        add(k,v.as_str().ok_or_else(||invalid("Invalid provider header value"))?)?;
    }}
    Ok(map)
}
fn client(seconds:u64)->io::Result<Client>{
    Client::builder().timeout(Duration::from_secs(seconds)).redirect(reqwest::redirect::Policy::none()).build().map_err(|_|invalid("Provider HTTP client unavailable"))
}
async fn body(resp:HttpResponse,max:usize)->io::Result<Vec<u8>>{
    let mut stream=resp.bytes_stream();let mut out=Vec::new();
    while let Some(chunk)=stream.next().await{
        let chunk=chunk.map_err(|_|invalid("Provider response interrupted"))?;
        if chunk.len()>max.saturating_sub(out.len()){return Err(invalid("Provider response exceeds limit"));}
        out.extend_from_slice(&chunk);
    }Ok(out)
}
fn redact(p:&Value,s:&str)->String{
    let mut s=s.to_owned();
    let mut secrets=vec![val(p,"api_key")];
    if let Some(h)=p["headers"].as_object(){secrets.extend(h.values().filter_map(Value::as_str));}
    for secret in secrets{if !secret.is_empty(){s=s.replace(secret,"[redacted]");}}
    s
}
fn safe_url(u:&Url)->String{let mut u=u.clone();u.set_query(None);u.to_string()}
async fn fetch(req:Request)->io::Result<Value>{
    let p=provider(&req)?;
    let mut base=val(&p,"models_url").to_owned();
    if base.is_empty()&&url(val(&p,"base_url"))?.host_str()==Some("openrouter.ai"){base="https://openrouter.ai/api/v1/models".into();}
    let base=url(&base)?;
    let m=&p["models_map"];let mut page=base.clone();
    if number(&m["page_size"])>0{let k=val(m,"limit_param");set_query(&mut page,if k.is_empty(){"limit"}else{k},&number(&m["page_size"]).to_string());}
    let h=headers(&p,true,base.host_str()==Some("openrouter.ai"))?;
    let http=client(90)?;
    let mut raw=json!({"url":safe_url(&base),"request_headers":h.keys().map(|k|format!("{k}: [redacted]")).collect::<Vec<_>>(),
        "entries":0,"kept":0,"pages":0,"pagination":"","lists":[],"top_keys":[]});
    let mut all=BTreeMap::new();let mut seen=BTreeSet::new();let mut visited=BTreeSet::new();
    for index in 1..=100{
        if !visited.insert(page.to_string()){raw["paging_error"]=json!("Repeated pagination URL");break;}
        let result=async{
            let resp=http.get(page.clone()).headers(h.clone()).send().await.map_err(|_|invalid("Cannot reach provider"))?;
            let status=resp.status();let bytes=body(resp,32*1024*1024).await?;
            if index==1{
                raw["status"]=json!(status.as_u16());
                let shown=serde_json::from_slice::<Value>(&bytes).ok().and_then(|v|serde_json::to_string_pretty(&v).ok()).unwrap_or_else(||String::from_utf8_lossy(&bytes).into_owned());
                let shown=redact(&p,&shown);let truncated=shown.len()>256*1024;
                let mut end=shown.len().min(256*1024);while !shown.is_char_boundary(end){end-=1;}
                raw["body"]=json!(&shown[..end]);raw["truncated"]=json!(truncated);
            }
            if !status.is_success(){return Err(io::Error::other(format!("Provider HTTP {}",status.as_u16())));}
            let doc:Value=serde_json::from_slice(&bytes)?;
            let mut lists=Vec::new();shape(&doc,"",0,&mut lists);
            if index==1{
                let mut top=Vec::new();keys(&doc,"",2,&mut top);
                raw["lists"]=json!(&lists);raw["top_keys"]=json!(top);
                // Redact diagnostics including samples, not just the HTTP body.
                raw["lists"]=serde_json::from_str(&redact(&p,&raw["lists"].to_string())).unwrap_or(json!([]));
                raw["top_keys"]=serde_json::from_str(&redact(&p,&raw["top_keys"].to_string())).unwrap_or(json!([]));
            }
            let rows=entries(&doc,m,&lists)?;
            raw["entries"]=json!(raw["entries"].as_u64().unwrap_or(0)+rows.len() as u64);
            let mut fresh=0;
            for row in rows{
                if let Some(item)=model(row,m,false){
                    let id=item["id"].as_str().unwrap().to_owned();
                    if seen.insert(id.clone()){
                        fresh+=1;
                        if !req.free_only||model(row,m,true).is_some(){all.insert(id,item);}
                    }
                    if seen.len()>=20000{break;}
                }
            }
            raw["pages"]=json!(index);
            let (next,mode)=next(&doc,m,&page,&base)?;
            if index==1{raw["pagination"]=json!(mode);}
            if next.is_some()&&(fresh==0||index==100||seen.len()>=20000){
                raw["paging_error"]=json!("Pagination stopped at configured safety limit or no new models");return Ok(None);
            }
            Ok::<_,io::Error>(next)
        }.await;
        match result{
            Ok(Some(n))=>page=n,Ok(None)=>break,
            Err(e) if index==1=>return Ok(json!({"success":false,"error":redact(&p,&e.to_string()),"raw":raw})),
            Err(e)=>{raw["paging_error"]=json!(redact(&p,&e.to_string()));break;}
        }
    }
    let mut models=all.into_values().collect::<Vec<_>>();
    models.sort_by_key(|v|val(v,"id").to_lowercase());
    raw["kept"]=json!(models.len());
    Ok(json!({"success":true,"models":models,"raw":raw}))
}
async fn test(req:Request)->io::Result<Value>{
    let p=provider(&req)?;
    let model=req.model.as_deref().filter(|s|!s.trim().is_empty()).or_else(||p["models"].as_array().and_then(|a|a.first()).and_then(|v|v["id"].as_str())).unwrap_or("").trim();
    if !model_id(model){return Err(invalid("Enter model id first"));}
    let u=url(&format!("{}/v1/messages",val(&p,"base_url").trim_end_matches('/')))?;
    let mut result=json!({"ok":false,"model":model,"url":safe_url(&u)});
    let h=headers(&p,false,false)?;
    let seconds=number(&p["timeout_sec"]);let http=client(if seconds==0{30}else{seconds.min(120)})?;
    let start=Instant::now();
    let reply=http.post(u).headers(h).json(&json!({"model":model,"max_tokens":32,"messages":[{"role":"user","content":"Reply with the single word: ok"}]})).send().await;
    result["latency_ms"]=json!(start.elapsed().as_millis() as u64);
    let resp=match reply{Ok(v)=>v,Err(_)=>{result["error"]=json!("Cannot reach provider");result["error_code"]=json!("CLAUDE_PROVIDER_UNREACHABLE");return Ok(result);}};
    let status=resp.status();result["status"]=json!(status.as_u16());
    let bytes=body(resp,1024*1024).await?;
    let doc:Value=serde_json::from_slice(&bytes).unwrap_or(Value::Null);
    if status.is_success()&&doc["content"].as_array().is_some_and(|a|!a.is_empty())&&doc["error"].is_null(){
        result["ok"]=json!(true);
        result["reply"]=json!(redact(&p,doc["content"].as_array().unwrap().iter().find_map(|v|v["text"].as_str()).unwrap_or("")).chars().take(1024).collect::<String>());
    }else{
        let error=doc["error"]["message"].as_str().or_else(||doc["error"].as_str()).unwrap_or("Not a successful Anthropic-style response");
        result["error"]=json!(format!("HTTP {}: {}",status.as_u16(),redact(&p,error).chars().take(300).collect::<String>()));
        let (error_code, hint_key, hint) = match status.as_u16() {
            401 | 403 => ("CLAUDE_PROVIDER_AUTH_FAILED", "claude_provider.hint.auth", "Check key and authentication mode."),
            404 => ("CLAUDE_PROVIDER_NOT_FOUND", "claude_provider.hint.not_found", "Check base URL and model id."),
            429 => ("CLAUDE_PROVIDER_RATE_LIMITED", "claude_provider.hint.rate_limited", "Rate limited or out of credit."),
            400 | 422 => ("CLAUDE_PROVIDER_INVALID_REQUEST", "claude_provider.hint.invalid_request", "Check model and experimental beta support."),
            _ => ("CLAUDE_PROVIDER_INCOMPATIBLE", "claude_provider.hint.incompatible", "Check provider compatibility."),
        };
        result["error_code"]=json!(error_code);
        result["hint_key"]=json!(hint_key);
        result["hint"]=json!(hint);
    }
    Ok(result)
}
async fn fetch_route(State(_):State<Host>,Json(req):Json<Request>)->Response{
    let data=match timeout(Duration::from_secs(90),fetch(req)).await{
        Ok(Ok(v))=>v,
        Ok(Err(e))=>json!({"success":false,"error_code":"CLAUDE_DISCOVERY_FAILED","error":e.to_string()}),
        Err(_)=>json!({"success":false,"error_code":"CLAUDE_DISCOVERY_TIMEOUT","error":"Provider discovery timed out"})
    };
    response(StatusCode::OK,json!({"success":true,"data":data}))
}
async fn test_route(State(_):State<Host>,Json(req):Json<Request>)->Response{
    let result=test(req).await.unwrap_or_else(|e|json!({"ok":false,"error":e.to_string()}));
    response(StatusCode::OK,json!({"success":true,"result":result}))
}
async fn import_route(State(host):State<Host>,Json(req):Json<Location>)->Response{
    outcome(tokio::spawn(async move{
        let _guard=host.sessions.lock().await;
        if *host.shutdown.borrow(){return Err(invalid("Bridge stopping"));}
        tokio::task::spawn_blocking(move||{
            let dir=root(&req.config_dir)?;
            let path=dir.join("settings.json");
            let bytes=file_bytes(&path)?.ok_or_else(||invalid("Claude settings missing"))?;
            let expected=revision(Some(&bytes));
            let mut settings:Value=serde_json::from_slice(&bytes)?;
            let env=&settings["env"];
            let base=val(env,"ANTHROPIC_BASE_URL").trim_end_matches('/');
            let u=endpoint(base)?;
            let bearer=val(env,"ANTHROPIC_AUTH_TOKEN");
            let (key,auth)=if bearer.is_empty(){(val(env,"ANTHROPIC_API_KEY"),"x-api-key")}else{(bearer,"bearer")};
            let model=val(env,"ANTHROPIC_MODEL");
            let configured=val(&settings,"model");
            let model=if model.is_empty()&&!configured.starts_with("claude-")&&!matches!(configured,"default"|"opus"|"sonnet"|"haiku"|"opusplan"|"best"){configured}else{model};
            let name=if u.host_str()==Some("openrouter.ai"){"OpenRouter"}else{u.host_str().unwrap_or("Imported")};
            let (mut cat,rev)=catalog(&dir)?;
            let id=format!("imported-{}",generation());
            let p=json!({"id":id,"name":name,"base_url":base,"api_key":key,"auth_mode":auth,"small_model":val(env,"ANTHROPIC_SMALL_FAST_MODEL"),
                "models":if model.is_empty(){vec![]}else{vec![json!({"id":model})]}});
            validate_provider(&p)?;
            let selected_model=model.to_owned();
            cat["providers"].as_array_mut().unwrap().push(p.clone());
            write_revision(&dir.join("agy_providers.json"),&rev,&serde_json::to_vec_pretty(&cat)?)?;
            // Save the credential before clearing global settings, as in Go.
            let env=settings["env"].as_object_mut().ok_or_else(||invalid("Invalid settings environment"))?;
            for k in ["ANTHROPIC_BASE_URL","ANTHROPIC_AUTH_TOKEN","ANTHROPIC_API_KEY","ANTHROPIC_MODEL","ANTHROPIC_SMALL_FAST_MODEL","ANTHROPIC_DEFAULT_HAIKU_MODEL","ANTHROPIC_DEFAULT_SONNET_MODEL","ANTHROPIC_DEFAULT_OPUS_MODEL"]{env.remove(k);}
            if env.is_empty(){settings.as_object_mut().unwrap().remove("env");}
            if !selected_model.is_empty()&&settings["model"]==selected_model{settings.as_object_mut().unwrap().remove("model");}
            write_revision(&path,&expected,&serde_json::to_vec_pretty(&settings)?)
                .map_err(|_|invalid("Provider saved but global settings changed; review before retrying"))?;
            Ok(json!({"success":true,"provider":view(&p)}))
        }).await.map_err(|_|invalid("Provider import stopped"))?
    }).await)
}
async fn restart_route(State(host):State<Host>,Json(req):Json<Request>)->Response{
    let result=tokio::spawn(async move{
        let dir=root(&req.config_dir)?;
        let id=req.id.as_deref().filter(|s|provider_id(s)).ok_or_else(||invalid("Provider id required"))?;
        let (cat,_)=catalog(&dir)?;
        let prefix=format!("@{id}/");
        let sessions=host.sessions.lock().await;
        let mut restarted=0;let mut busy=0;
        for (sid,i) in sessions.iter(){
            if *i.reaped.borrow()||!cat["sessions"][sid].as_str().is_some_and(|s|s.starts_with(&prefix)){continue;}
            if i.restart_idle().await.is_ok(){restarted+=1;}else{busy+=1;}
        }
        Ok::<_,io::Error>(json!({"success":true,"restarted":restarted,"busy":busy}))
    }).await;
    outcome(result)
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RemoteModelRequest{
    id:Option<String>,provider:Option<Value>,#[serde(default)] free_only:bool,model:Option<String>
}
async fn remote_models(State(host):State<Host>,
    axum::Extension(config):axum::Extension<super::super::remote::Config>,
    Path(operation):Path<String>,Json(req):Json<RemoteModelRequest>)->Response{
    let request=Request{config_dir:config.config_dir,id:req.id,provider:req.provider,free_only:req.free_only,model:req.model};
    match operation.as_str(){
        "fetch"=>fetch_route(State(host),Json(request)).await,
        "test"=>test_route(State(host),Json(request)).await,
        "restart"=>restart_route(State(host),Json(request)).await,
        "import"=>import_route(State(host),Json(Location{config_dir:request.config_dir})).await,
        _=>fail(StatusCode::NOT_FOUND,"Unknown provider operation"),
    }
}
pub(super) fn remote_routes()->Router<Host>{
    Router::new().route("/api/claude/manage/models/{operation}",post(remote_models))
}
pub(super) fn routes()->Router<Host>{
    Router::new()
        .route("/api/local/claude/storage/providers/fetch",post(fetch_route))
        .route("/api/local/claude/storage/providers/test",post(test_route))
        .route("/api/local/claude/storage/providers/import",post(import_route))
        .route("/api/local/claude/storage/providers/restart",post(restart_route))
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test] fn models_mapping_and_free_filter(){
        let row=json!({"name":"models/demo:free","inputTokenLimit":8192,"supported_parameters":["tools","reasoning"]});
        let m=model(&row,&json!({}),true).unwrap();
        assert_eq!(m["id"],"demo:free");assert_eq!(m["context_length"],8192);assert_eq!(m["can_think"],true);
    }
    #[test] fn foreign_page_rejected(){
        let base=Url::parse("https://example.com/models").unwrap();
        assert!(next(&json!({"next":"https://other.example/models"}),&json!({}),&base,&base).is_err());
    }
}
