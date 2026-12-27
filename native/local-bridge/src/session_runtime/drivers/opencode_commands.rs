use super::*;
use super::super::opencode_approvals::{legacy_location, session_directory};

fn native_interaction_reply(pending: &crate::session_runtime::types::ApprovalItem, result: Option<&Value>, error: Option<&Value>) -> Result<Option<(&'static str, Value)>, DriverError> {
    let id=&pending.request_id;
    let body=result.unwrap_or(&Value::Null);
    match pending.kind.as_str() {
        "form.created" => {
            if error.is_some() || matches!(body["action"].as_str(), Some("cancel"|"decline")) { return Ok(Some(("form_cancel",json!({"formId":id})))); }
            if body.get("action").is_some()&&body["action"]!="accept" {return Err(DriverError::bad_request("Invalid OpenCode form action"));}
            let answer=body.get("answer").or_else(||body.get("content")).filter(|v|v.is_object()).ok_or_else(||DriverError::bad_request("OpenCode form requires an answer object"))?;
            let fields=pending.payload["fields"].as_array().ok_or_else(||DriverError::conflict("OpenCode form fields are unavailable"))?;
            let keys:std::collections::HashSet<&str>=fields.iter().filter_map(|f|f["key"].as_str()).collect();
            if keys.len()!=fields.len()||answer.as_object().unwrap().keys().any(|k|!keys.contains(k.as_str())){return Err(DriverError::bad_request("OpenCode form answer fields changed"));}
            return Ok(Some(("form_reply",json!({"formId":id,"answer":answer}))));
        }
        "question.asked" => {
            if error.is_some(){return Ok(Some(("question_reject",json!({"questionId":id}))));}
            let questions=pending.payload["questions"].as_array().ok_or_else(||DriverError::conflict("OpenCode questions are unavailable"))?;
            let mut ids=std::collections::HashSet::new();
            let ordered=if let Some(raw)=body["answers"].as_array(){raw.clone()}else{
                let answers=body["answers"].as_object().ok_or_else(||DriverError::bad_request("OpenCode question requires answers"))?;
                let mut rows=Vec::with_capacity(questions.len());
                for (index,q) in questions.iter().enumerate(){
                    let fallback=format!("q_{}",index+1); let qid=q["id"].as_str().filter(|id|!id.is_empty()).unwrap_or(&fallback);
                    if !ids.insert(qid.to_owned()){return Err(DriverError::conflict("OpenCode question IDs are ambiguous"));}
                    rows.push(answers.get(qid).ok_or_else(||DriverError::bad_request("OpenCode question ID changed"))?.clone());
                }
                if answers.len()!=rows.len(){return Err(DriverError::bad_request("OpenCode question contains unknown answers"));}
                rows
            };
            if questions.len()!=ordered.len()||!ordered.iter().all(|r|r.as_array().is_some_and(|row|row.iter().all(Value::is_string))){return Err(DriverError::bad_request("OpenCode question requires ordered answer arrays"));}
            Ok(Some(("question_reply",json!({"questionId":id,"answers":ordered}))))
        }
        "permission.asked"|"permission.updated"=>Ok(None),
        _=>Err(DriverError::conflict("Unknown OpenCode native pending request type")),
    }
}

#[cfg(test)]
mod unified_response_tests {
    use super::*;
    use crate::session_runtime::types::ApprovalItem;
    fn pending(kind:&str,payload:Value)->ApprovalItem{ ApprovalItem{request_id:"r".into(),kind:kind.into(),title:"Request".into(),preview:None,options:vec![],payload} }
    #[test] fn question_answers_follow_native_order_not_map_order(){
        let p=pending("question.asked",json!({"questions":[{"id":"z"},{"id":"a"}]}));
        let r=json!({"answers":{"a":["2"],"z":["1"]}});
        assert_eq!(native_interaction_reply(&p,Some(&r),None).unwrap(),Some(("question_reply",json!({"questionId":"r","answers":[["1"],["2"]]}))));
        assert!(native_interaction_reply(&p,Some(&json!({"answers":{"wrong":["1"],"a":["2"]}})),None).is_err());
        let p=pending("question.asked",json!({"questions":[{},{}]}));
        assert!(native_interaction_reply(&p,Some(&json!({"answers":{"q_1":["first"],"q_2":["second"]}})),None).is_ok());
    }
    #[test] fn form_uses_native_keys_and_cancel_is_not_permission(){
        let p=pending("form.created",json!({"fields":[{"key":"choice"}]}));
        assert_eq!(native_interaction_reply(&p,Some(&json!({"action":"accept","content":{"choice":true}})),None).unwrap(),Some(("form_reply",json!({"formId":"r","answer":{"choice":true}}))));
        assert!(native_interaction_reply(&p,Some(&json!({"action":"accept","content":{"other":true}})),None).is_err());
        assert_eq!(native_interaction_reply(&p,Some(&json!({"action":"cancel"})),None).unwrap(),Some(("form_cancel",json!({"formId":"r"}))));
    }
}

impl OpenCodeDriver {
    async fn read_observed_config(&self,key:&SessionKey,base:&str,auth:&OpenCodeAuth,client:&Client)->Result<OpenCodeSessionConfig,DriverError>{
        let directory=self.store.inspect_snapshot(key,|snap|session_directory(snap).map(str::to_owned)).flatten();
        let url=append_directory_query(&format!("{base}/session/{}",encode_seg(&key.conversation_id)),directory.as_deref());
        let (status,body)=Self::request_json(client,Method::GET,url,auth,None,Duration::from_secs(15)).await?;
        ensure_ok(status,&body,"read native session controls")?;
        let info=unwrap_data(&body);
        if info["id"].as_str()!=Some(key.conversation_id.as_str()){return Err(DriverError::conflict("OpenCode control read returned another session"))}
        let agent=info["agent"].as_str().map(str::to_owned);
        let mut model=info["model"]["providerID"].as_str().zip(info["model"]["id"].as_str()).map(|(p,m)|format!("{p}/{m}"));
        if info["model"].get("variant").is_some_and(|v|!v.is_null()&&!v.is_string()){return Err(DriverError::internal("OpenCode returned invalid native model variant"));}
        let mut variant=info["model"]["variant"].as_str().map(str::to_owned);
        if model.is_none()&&!info["model"].is_null(){return Err(DriverError::internal("OpenCode returned invalid native model"));}
        if model.is_none()&&info["model"].is_null(){
            let default_url=append_directory_query(&format!("{base}/model/default"),directory.as_deref());
            if let Ok((status,body))=Self::request_json(client,Method::GET,default_url,auth,None,Duration::from_secs(15)).await{if status.is_success(){let native=unwrap_data(&body);model=native["providerID"].as_str().zip(native["id"].as_str()).map(|(p,m)|format!("{p}/{m}"));if model.is_some(){if native.get("variant").is_some_and(|v|!v.is_null()&&!v.is_string()){return Err(DriverError::internal("OpenCode returned invalid native default variant"));}variant=native["variant"].as_str().map(str::to_owned);}}}
        }
        let rules=info.get("permissions").filter(|v|!v.is_null()).cloned().unwrap_or_else(||json!([]));
        let permission_mode=opencode_perms::MODES.iter().find(|mode|json!(opencode_perms::session_rules(mode,agent.as_deref().unwrap_or("")).unwrap_or_default())==rules).map(|mode|(*mode).to_owned());
        Ok(OpenCodeSessionConfig{model,variant,agent,permission_mode})
    }
    fn stage_offline_config(
        &self,
        key: &SessionKey,
        obj: &serde_json::Map<String, Value>,
        patch: &Value,
    ) -> Result<Value, DriverError> {
        let mut cfg = self.stored_config(key).unwrap_or_default();
        let mut pending = self
            .store
            .snapshot(key)
            .and_then(|s| s.native_ext.get("pendingConfig").cloned())
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let mut handled_session_field = false;

        if let Some(model_val) = obj.get("model") {
            handled_session_field = true;
            let variant = match obj.get("variant") {
                Some(value) => value.as_str().map(str::to_owned),
                None => cfg.variant.clone(),
            };
            let (model_ref, model_id_str) = build_model_ref(model_val, variant.as_deref())?;
            cfg.model = Some(model_id_str.clone());
            cfg.variant = model_ref["variant"].as_str().map(str::to_owned);
            pending.insert("model".to_owned(), Value::String(model_id_str));
            if obj.contains_key("variant")||cfg.variant.is_some(){pending.insert("variant".into(),json!(cfg.variant));}
        } else if let Some(variant_val) = obj.get("variant") {
            handled_session_field = true;
            cfg.variant = variant_val
                .as_str()
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            pending.insert("variant".to_owned(), variant_val.clone());
        }

        if let Some(agent) = obj.get("agent").and_then(Value::as_str) {
            handled_session_field = true;
            cfg.agent = Some(agent.to_owned());
            pending.insert("agent".to_owned(), Value::String(agent.to_owned()));
        }

        if let Some(mode) = obj.get("permissionMode").and_then(Value::as_str) {
            handled_session_field = true;
            if !opencode_perms::is_valid_mode(mode) {
                return Err(DriverError::bad_request(format!(
                    "Unknown OpenCode permission mode: {mode}"
                )));
            }
            cfg.permission_mode = Some(mode.to_owned());
            pending.insert("permissionMode".to_owned(), Value::String(mode.to_owned()));
        } else if let Some(perms) = obj.get("permissions") {
            handled_session_field = true;
            pending.insert("permissions".to_owned(), perms.clone());
        }

        let runtime_patch = if let Some(rt) = obj.get("runtimeConfig").filter(|v| v.is_object()) {
            Some(rt.clone())
        } else if !handled_session_field {
            Some(patch.clone())
        } else {
            None
        };
        if let Some(rt_patch) = runtime_patch {
            pending.insert("runtimeConfig".to_owned(), rt_patch);
            if obj.get("reload").and_then(Value::as_bool) == Some(true) {
                pending.insert("reload".to_owned(), Value::Bool(true));
            }
        }

        let merged = Value::Object(pending);
        self.store.apply_delta(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({ "pendingConfig": merged.clone() }),
            },
        );
        Ok(merged)
    }

    async fn flush_pending_config(
        &self,
        key: &SessionKey,
        base: &str,
        password: &OpenCodeAuth,
        client: &Client,
        override_pending: Option<Value>,
    ) {
        let pending = override_pending.or_else(|| {
            self.store
                .snapshot(key)
                .and_then(|s| s.native_ext.get("pendingConfig").cloned())
        });
        let Some(obj) = pending.and_then(|v| v.as_object().cloned()).filter(|m| !m.is_empty()) else {
            return;
        };
        let sid = encode_seg(&key.conversation_id);
        let Ok(mut cfg)=self.read_observed_config(key,base,password,client).await else{return};
        let mut all_ok = true;

        if let Some(model_val) = obj.get("model") {
            let variant=match obj.get("variant"){Some(v)=>v.as_str().map(str::to_owned),None=>cfg.variant.clone()};
            if let Ok((model_ref, model_id_str)) = build_model_ref(model_val, variant.as_deref()) {
                cfg.model = Some(model_id_str);
                cfg.variant = model_ref["variant"].as_str().map(str::to_owned);
                match Self::request_json(
                    client,
                    Method::POST,
                    format!("{base}/session/{sid}/model"),
                    password,
                    Some(&json!({ "model": model_ref })),
                    Duration::from_secs(15),
                )
                .await
                {
                    Ok((status, body)) if ensure_ok(status, &body, "set model").is_ok() => {}
                    _ => all_ok = false,
                }
            }else{all_ok=false;}
        } else if let Some(variant_val) = obj.get("variant") {
            cfg.variant = variant_val
                .as_str()
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            if let Some(model) = cfg.model.clone() {
                if let Ok((model_ref, _)) = build_model_ref(&json!(model), cfg.variant.as_deref()) {
                    match Self::request_json(
                        client,
                        Method::POST,
                        format!("{base}/session/{sid}/model"),
                        password,
                        Some(&json!({ "model": model_ref })),
                        Duration::from_secs(15),
                    )
                    .await
                    {
                        Ok((status, body)) if ensure_ok(status, &body, "set variant").is_ok() => {}
                        _ => all_ok = false,
                    }
                }else{all_ok=false;}
            }else{all_ok=false;}
        }

        if let Some(agent) = obj.get("agent").and_then(Value::as_str) {
            cfg.agent = Some(agent.to_owned());
            match Self::request_json(
                client,
                Method::POST,
                format!("{base}/session/{sid}/agent"),
                password,
                Some(&json!({ "agent": agent })),
                Duration::from_secs(15),
            )
            .await
            {
                Ok((status, body)) if ensure_ok(status, &body, "set agent").is_ok() => {}
                _ => all_ok = false,
            }
        }

        if let Some(mode) = obj.get("permissionMode").and_then(Value::as_str) {
            cfg.permission_mode = Some(mode.to_owned());
            let rules = opencode_perms::session_rules(mode, cfg.agent.as_deref().unwrap_or(""))
                .unwrap_or_default();
            match Self::request_json(
                client,
                Method::PATCH,
                format!("{base}/session/{sid}"),
                password,
                Some(&json!({ "permissions": rules })),
                Duration::from_secs(15),
            )
            .await
            {
                Ok((status, body)) if ensure_ok(status, &body, "set permissions").is_ok() => {}
                _ => all_ok = false,
            }
        } else if let Some(perms) = obj.get("permissions") {
            match Self::request_json(
                client,
                Method::PATCH,
                format!("{base}/session/{sid}"),
                password,
                Some(&json!({ "permissions": perms })),
                Duration::from_secs(15),
            )
            .await
            {
                Ok((status, body)) if ensure_ok(status, &body, "set permissions").is_ok() => {}
                _ => all_ok = false,
            }
        }

        if let Some(rt_patch) = obj.get("runtimeConfig").filter(|v| v.is_object()) {
            match Self::request_json(
                client,
                Method::PATCH,
                format!("{base}/config"),
                password,
                Some(rt_patch),
                Duration::from_secs(15),
            )
            .await
            {
                Ok((status, body)) if ensure_ok(status, &body, "config patch").is_ok() => {}
                _ => all_ok = false,
            }
        }

        if let Ok(actual)=self.read_observed_config(key,base,password,client).await{
            if (obj.contains_key("model")&&actual.model!=cfg.model)||(obj.contains_key("variant")&&actual.variant!=cfg.variant)||(obj.contains_key("agent")&&actual.agent!=cfg.agent)||(obj.contains_key("permissionMode")&&actual.permission_mode!=cfg.permission_mode){all_ok=false;}
            self.configs.lock().unwrap().insert(key.clone(),actual.clone());self.emit_config_options(key,&actual);
        }else{all_ok=false;}
        if all_ok {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "pendingConfig": Value::Null }),
                },
            );
        }
    }
}

fn native_turn_receipt(
    status: StatusCode,
    body: Value,
    route: &str,
    session_id: &str,
) -> Result<Value, DriverError> {
    if route == "command" && status == StatusCode::NO_CONTENT {
        // Unlike prompt admission, this native command contract acknowledges in the status.
        return Ok(json!({ "accepted": true }));
    }
    if route == "prompt" && status == StatusCode::OK {
        let admitted = unwrap_data(&body);
        // Both V2 admission representations identify the durable native input and its
        // owning session. Neither a generic ok object nor an empty 2xx is that receipt.
        if admitted["sessionID"].as_str() == Some(session_id)
            && admitted["id"].as_str().is_some_and(|id| !id.trim().is_empty())
        {
            return Ok(body);
        }
    }
    if status.is_success() {
        return Err(DriverError::internal(format!(
            "OpenCode {route} did not return a native admission receipt (HTTP {status})"
        )));
    }
    let mut error = error_from_status(status, &body, route);
    error.status = status;
    // Only definite pre-execution native rejections may release the submission.
    // A timeout, conflict or an intermediary failure is not proof of non-delivery.
    if !matches!(status.as_u16(), 400 | 401 | 403 | 404 | 405 | 415 | 422) {
        error.outcome = None;
    }
    Err(error)
}

impl ProviderDriver for OpenCodeDriver {
    fn install_native_plugin<'a>(&'a self,ctx:&'a DriverContext,directory:&'a str,spec:&'a str)->BoxFuture<'a,Result<Value,DriverError>>{
        Box::pin(async move{self.install_plugin(ctx,directory,spec).await})
    }

    fn pin_voice_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey,params:&'a Value)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
        let mut pinned=self.resolved_context_with_host(ctx,Some(key)).await?;
        if !self.proxy.requires_generation(){self.upstream(&pinned,Some(key))?;pinned.host_requests=None;pinned.team_dispatch=false;pinned.voice_pinned=true;return Ok(pinned);}
        let runtime=self.store.inspect_snapshot(key,|s|s.native_ext["openCodeRuntimeId"].as_str().map(str::to_owned)).flatten().ok_or_else(||DriverError::conflict("OpenCode voice owner unavailable"))?;
        pinned.runtime_id=Some(runtime);
        let already=self.owners.lock().unwrap().get(key).is_some_and(|o|Some(o.generation.as_str())==pinned.opencode_generation.as_deref()&&self.owner_is_live(o));
        if !already {if ctx.voice_pinned{return Err(DriverError::conflict("OpenCode voice native generation lost"));}self.resume_session(&pinned,key,json!({})).await?;}
        pinned=self.pin_dispatch_owner(&pinned,key).await?;pinned.team_dispatch=false;pinned.voice_pinned=true;Ok(pinned)
    })}

    fn id(&self) -> ProviderId {
        ProviderId::Opencode
    }

    fn pin_dispatch_owner<'a>(&'a self,ctx:&'a DriverContext,key:&'a SessionKey)->BoxFuture<'a,Result<DriverContext,DriverError>>{Box::pin(async move{
       if ctx.profile!=key.profile || key.provider!=ProviderId::Opencode{return Err(DriverError::conflict("OpenCode Team session scope changed"));}
       let runtime=self.store.inspect_snapshot(key,|s|s.native_ext["openCodeRuntimeId"].as_str().map(str::to_owned)).flatten().ok_or_else(||DriverError::conflict("OpenCode Team owner unavailable"))?;
       if ctx.runtime_selection()!=Some(runtime.as_str())||ctx.opencode_generation.is_none(){return Err(DriverError::conflict("OpenCode Team runtime or generation changed"));}
       let mut pinned=self.resolved_context(ctx,Some(key))?;pinned.runtime_id=Some(runtime);pinned.host_requests=None;pinned.team_dispatch=true;self.upstream(&pinned,Some(key))?;Ok(pinned)
    })}
    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities { crate::session_runtime::provider_capabilities::opencode() }
    fn auth_action<'a>(&'a self,ctx:&'a DriverContext,action:&'a str,params:Value)->BoxFuture<'a,Result<Value,DriverError>>{Box::pin(async move{
      let mut scoped=ctx.clone();
      if let Some(raw)=params.get("generation").filter(|v|!v.is_null()) {
          let generation=raw.as_str().filter(|v|!v.is_empty()&&v.trim()==*v&&!v.chars().any(char::is_control)).ok_or_else(||DriverError::bad_request("Invalid OpenCode authentication generation"))?;
          if scoped.opencode_generation.as_deref().is_some_and(|expected|expected!=generation){return Err(DriverError::conflict("Conflicting OpenCode authentication generation"));}
          scoped.opencode_generation=Some(generation.to_owned());
      }
      let continued=matches!(action,"oauth_status"|"oauth_complete"|"oauth_cancel"|"oauth_callback");
      if continued&&self.proxy.requires_generation()&&scoped.opencode_generation.is_none(){return Err(DriverError::conflict("Original OpenCode OAuth generation is required"));}
      let selected=if continued{self.resolved_context(&scoped,None)?}else{self.resolved_context_with_host(&scoped,None).await?};
      let integration=||require_str(&params,&["integrationId"]).map(encode_seg);let attempt=||require_str(&params,&["attemptId"]).map(encode_seg);
      let connect_body=||->Result<Value,DriverError>{let mut body=json!({"methodID":require_str(&params,&["methodId"])? ,"label":params["label"].as_str().unwrap_or("Added from Agclio")});if let Some(answer)=params.get("answer").filter(|v|v.is_object()){body["answer"]=answer.clone();}Ok(body)};
      let (method,path,body)=match action{
       "integrations"=>(Method::GET,"integration".to_owned(),None),
       "credentials"=>(Method::GET,"credentials".to_owned(),None),
       "oauth_callback"=>(Method::POST,"oauth-callback".to_owned(),Some(json!({"url":require_str(&params,&["url"])?}))),
       "oauth_start"=>(Method::POST,format!("integration/{}/connect/oauth",integration()?),Some(connect_body()?)),
       "oauth_status"=>(Method::GET,format!("integration/{}/connect/oauth/{}",integration()?,attempt()?),None),
       "oauth_complete"=>(Method::POST,format!("integration/{}/connect/oauth/{}/complete",integration()?,attempt()?),Some(json!({"code":require_str(&params,&["code"])?}))),
       "oauth_cancel"=>(Method::DELETE,format!("integration/{}/connect/oauth/{}",integration()?,attempt()?),None),
       "connect_external"=>(Method::POST,format!("integration/{}/connect/external",integration()?),Some(connect_body()?)),
       "connect_key"=>{let mut body=json!({"key":require_str(&params,&["key"])? ,"label":params["label"].as_str().unwrap_or("Added from Agclio")});if let Some(answer)=params.get("answer").filter(|v|v.is_object()){body["answer"]=answer.clone();}(Method::POST,format!("integration/{}/connect/key",integration()?),Some(body))},
       "activate_credential"=>(Method::POST,format!("credential/{}/activate",encode_seg(require_str(&params,&["credentialId"])?)),None),
       "remove_credential"=>(Method::DELETE,format!("credential/{}",encode_seg(require_str(&params,&["credentialId"])?)),None),
       _=>return Err(DriverError::not_implemented("Unsupported OpenCode authentication operation"))};
      let response=self.proxy.session_auth(selected.opencode_generation.as_deref(),method,&path,params["directory"].as_str(),body.as_ref(),action=="oauth_status").await?;
      let data=response.get("data").unwrap_or(&response);
      match action{"integrations"|"credentials"=>Ok(response),"oauth_start"=>{let id=data["attemptID"].as_str().filter(|s|!s.is_empty()).ok_or_else(||DriverError::internal("OpenCode returned no OAuth attempt"))?;Ok(json!({"attemptID":id,"url":data["url"],"instructions":data["instructions"],"mode":data["mode"],"paste":data["paste"],"time":{"expires":data["time"]["expires"]},"generation":selected.opencode_generation,"runtimeId":selected.runtime_selection()}))},"oauth_status"=>{let status=data["status"].as_str().filter(|s|matches!(*s,"pending"|"complete"|"failed"|"expired")).ok_or_else(||DriverError::internal("OpenCode returned unknown OAuth status"))?;Ok(json!({"status":status,"message":data["message"]}))},_=>Ok(json!({"confirmed":true}))}
    })}
    fn probe_auth<'a>(&'a self,ctx:&'a DriverContext)->BoxFuture<'a,Result<crate::session_runtime::auth_catalog::ProviderAuthStatus,DriverError>>{Box::pin(async move{
        use crate::session_runtime::auth_catalog::{AuthPhase,ProviderAuthStatus};
        let prepared=self.resolved_context_with_host(ctx,None).await?;let(base,password,client)=self.upstream(&prepared,None)?;
        let raw=dispatch_simple(&client,Method::GET,format!("{base}/integration"),&password,None,"integration status").await?;
        let rows=raw["data"].as_array().ok_or_else(||DriverError::internal("OpenCode integration directory missing"))?;
        let mut connected=Vec::new();let mut accounts=Vec::new();for r in rows {let Some(id)=r["id"].as_str()else{continue};let conns:Vec<_>=r["connections"].as_array().into_iter().flatten().map(|c|json!({"id":c["id"],"label":c["label"].as_str().or_else(||c["name"].as_str()),"method":c["method"].as_str().or_else(||c["type"].as_str()),"status":c["status"].get("status").and_then(Value::as_str).or_else(||c["status"].as_str())})).collect();if r["connections"].as_array().into_iter().flatten().any(|c| c["status"].get("status").and_then(Value::as_str).or_else(||c["status"].as_str()).is_none_or(|s|s=="connected")){connected.push(r["name"].as_str().unwrap_or(id).to_owned())} accounts.push(json!({"id":id,"name":r["name"].as_str().unwrap_or(id),"connections":conns}));}
        let mut out=ProviderAuthStatus::unknown(&ctx.profile,ProviderId::Opencode);out.runtime_id=ctx.runtime_id.clone();out.phase=if connected.is_empty(){AuthPhase::Unknown}else{AuthPhase::SignedIn};out.native_ext=json!({"connectedProviders":connected,"integrations":accounts});Ok(out)
    })}
    fn control_catalog<'a>(&'a self, ctx:&'a DriverContext,key:Option<&'a SessionKey>, cwd: Option<&'a str>)->BoxFuture<'a,Result<crate::session_runtime::types::ProviderControlCatalog,DriverError>> {
        Box::pin(async move { use crate::session_runtime::types::ProviderControlCatalog;
let prepared=self.resolved_context_with_host(ctx,key).await?;let (base,password,client)=self.upstream(&prepared,key)?; let snap=key.and_then(|k|self.store.snapshot(k)); let dir=snap.as_ref().and_then(session_directory).or(cwd);
let get=|path:&str|{let url=append_directory_query(&format!("{base}/{path}"),dir);dispatch_simple(&client,Method::GET,url,&password,None,"controls")};
let (models,default,agents,providers,integrations)=tokio::join!(get("model"),get("model/default"),get("agent"),get("provider"),get("integration")); let models=models?; let default=default.unwrap_or(Value::Null); let agents=agents.unwrap_or(Value::Null); let providers=providers.unwrap_or(Value::Null); let integrations=integrations.unwrap_or(Value::Null);
let cfg=if let Some(k)=key{self.read_observed_config(k,&base,&password,&client).await?}else if ctx.has_host_requests(){OpenCodeSessionConfig{agent:Some("build".into()),permission_mode:Some("ask".into()),..OpenCodeSessionConfig::default()}}else{OpenCodeSessionConfig::default()};
let default_id=default["data"]["providerID"].as_str().zip(default["data"]["id"].as_str()).map(|(p,m)|format!("{p}/{m}")); let selected=cfg.model.clone().or(default_id.clone()); let mut variants=vec![json!({"id":"default","label":"Default","value":null,"nativeSelected":key.is_some()&&cfg.model.is_some()&&cfg.variant.is_none()})]; let mut choices=Vec::new();
for m in models["data"].as_array().ok_or_else(||DriverError::internal("OpenCode model directory invalid"))? {if m["type"].as_str().unwrap_or("chat")!="chat"||m["enabled"]==false||m["status"]=="deprecated"{continue} let Some((p,id))=m["providerID"].as_str().zip(m["id"].as_str()) else{continue}; let composite=format!("{p}/{id}"); let name=m["name"].as_str().unwrap_or(id); let group=providers["data"].as_array().into_iter().flatten().find(|row|row["id"].as_str()==Some(p)).and_then(|row|row["name"].as_str()).unwrap_or(p); let variant_ids:Vec<_>=m["variants"].as_array().into_iter().flatten().filter_map(|v|v["id"].as_str()).collect();
if selected.as_deref()==Some(composite.as_str()){for v in &variant_ids{variants.push(json!({"id":v,"value":v,"label":v}));}} choices.push(json!({"id":composite,"value":composite,"label":name,"provider":p,"providerLabel":group,"variants":variant_ids,"speedBase":m["experimental"]["speed"]["base"].as_str().map(|id|format!("{p}/{id}")),"supportsThinking":m["capabilities"]["reasoning"]==true||m["compatibility"]["reasoningField"].as_str().is_some(),"supportsImages":m["capabilities"]["input"].as_array().map(|a|a.iter().any(|v|v.as_str().is_some_and(|s|s.starts_with("image")))),"isDefault":default_id.as_deref()==Some(composite.as_str())})); }
let agent_choices=agents["data"].as_array().into_iter().flatten().filter(|a|a["hidden"]!=true&&a["mode"]!="subagent").filter_map(|a|{let id=a["id"].as_str()?;Some(json!({"id":id,"value":id,"label":a["name"].as_str().unwrap_or(id),"description":a["description"]}))}).collect(); let connected:Vec<_>=integrations["data"].as_array().into_iter().flatten().filter(|i|i["connections"].as_array().is_some_and(|a|!a.is_empty())).filter_map(|i|i["name"].as_str().or_else(||i["id"].as_str())).collect();
let option=|id:&str,category:&str,label:&str,value:Value,choices:Vec<Value>|ConfigOption{id:id.into(),category:category.into(),label:label.into(),description:None,control_type:Some("select".into()),value,choices}; let mut opts=vec![option("model","model","Model",json!(selected),choices),option("agent","mode","Agent",json!(cfg.agent),agent_choices),option("permission","permission","Permission",json!(cfg.permission_mode),opencode_perms::MODES.iter().map(|m|json!({"id":m,"value":m,"label":m})).collect())]; if variants.len()>1{let variant=if key.is_none(){default["data"]["variant"].as_str().map(str::to_owned)}else{cfg.variant};opts.push(option("variant","thought_level","Variant",json!(variant),variants));} Ok(ProviderControlCatalog{provider:ProviderId::Opencode,config_options:opts,native_ext:json!({"connectedProviders":connected})}) })
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let resolved = self.resolved_context(ctx, None)?;
            let ctx = &resolved;
            let (base, password, client) = self.upstream(ctx, None)?;
            let (status, body) = Self::request_json(
                &client,
                Method::GET,
                format!("{base}/session"),
                &password,
                None,
                Duration::from_secs(20),
            )
            .await?;
            ensure_ok(status, &body, "list sessions")?;
            let rows = body["data"]
                .as_array()
                .or_else(|| body.as_array())
                .cloned()
                .unwrap_or_default();
            let mut out = Vec::with_capacity(rows.len());
            for row in rows {
                let Some(id) = row["id"].as_str().filter(|s| !s.is_empty()) else {
                    continue;
                };
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Opencode, id) else {
                    continue;
                };
                if !self.claim_owner(ctx, &key) { continue; }
                let title = row["title"].as_str().unwrap_or("OpenCode").to_owned();
                let cwd = row["location"]["directory"]
                    .as_str()
                    .or_else(|| row["directory"].as_str())
                    .map(str::to_owned);
                let updated_at_ms = row["time"]["updated"]
                    .as_i64()
                    .or_else(|| row["time"]["created"].as_i64())
                    .unwrap_or_else(now_ms);
                let phase = self
                    .store
                    .snapshot(&key)
                    .map_or(RunPhase::Idle, |s| s.run_state.phase);
                out.push(SessionSummary {
                    key,
                    title,
                    cwd,
                    updated_at_ms,
                    phase,
                    native_ext: json!({
                        "archived": row["time"]["archived"].is_number() || row["archived"].as_bool() == Some(true),
                        "parentID": row["parentID"],
                        "agent": row["agent"],
                        "model": row["model"], "openCodeRuntimeId": ctx.runtime_selection(),
                    }),
                    pending_approval_count: 0,
                    canonical_meta: Default::default(),
                });
            }
            Ok(out)
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        mut params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let resolved = self.resolved_context_with_host(ctx, None).await?;
            let ctx = &resolved;
            let (base, password, client) = self.upstream(ctx, None)?;
            if !params.is_object() {
                params = json!({});
            }
            let dir = params["location"]["directory"]
                .as_str()
                .or_else(|| params["directory"].as_str())
                .or_else(|| params["cwd"].as_str())
                .map(str::to_owned);
            if let Some(ref d) = dir {
                if !params["location"].is_object() {
                    params["location"] = json!({ "directory": d });
                }
            }
            // Preserve the Android app's former default choices when no
            // scoped Rust default or explicit draft selection is supplied.
            if ctx.has_host_requests() {
                if params.get("agent").is_none() { params["agent"] = json!("build"); }
                if params.get("permissionMode").is_none() { params["permissionMode"] = json!("ask"); }
            }
            let config = Self::native_create_config(&mut params)?;
            let url = append_directory_query(&format!("{base}/session"), dir.as_deref());
            let (status, body) = Self::request_json(
                &client,
                Method::POST,
                url,
                &password,
                Some(&params),
                Duration::from_secs(30),
            )
            .await?;
            ensure_ok(status, &body, "create session")?;
            let created = unwrap_data(&body);
            let id = created["id"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("OpenCode returned no session id"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Opencode, id)
                .map_err(DriverError::internal)?;
            self.require_owner_claim(ctx, &key)?;
            let config_options = Self::config_options(&config);
            self.configs.lock().unwrap().insert(key.clone(), config);
            let mut snap = SessionSnapshot::empty(key);
            snap.native_ext = created.clone();
            if let Some(runtime) = ctx.runtime_selection() { snap.native_ext["openCodeRuntimeId"] = json!(runtime); }
            snap.config_options = config_options;
            Ok(self.store.replace_snapshot(snap))
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let resolved = self.resolved_context_with_host(ctx, Some(key)).await?;
            let ctx = &resolved;
            let mut snap = self.store.snapshot_or_empty(key);
            let prior_pending = snap
                .native_ext
                .get("pendingConfig")
                .cloned()
                .filter(|v| v.as_object().is_some_and(|m| !m.is_empty()));
            let revision = snap.revision;
            let (base, auth, client) = self.upstream(ctx, Some(key))?;
            let items = recovery::load_transcript(&client, &auth, &base, key).await?;
            self.require_owner_claim(ctx, key)?;
            recovery::project_transcript(&mut snap, &items);
            if let Some(runtime) = self.runtime_for(ctx, key) { snap.native_ext["openCodeRuntimeId"] = json!(runtime); }
            let replaced = self
                .store
                .replace_snapshot_at_revision(snap, Some(revision))
                .unwrap_or_else(|| self.store.snapshot_or_empty(key));
            if let Some(pending) = prior_pending {
                self.flush_pending_config(key, &base, &auth, &client, Some(pending)).await;
                return Ok(self.store.snapshot(key).unwrap_or(replaced));
            }
            Ok(replaced)
        })
    }

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let resolved = self.resolved_context_with_host(ctx, Some(key)).await?;
            let ctx = &resolved;
            if attachments.is_empty() && input.as_str().is_some_and(|text| text.trim() == "/compact") {
                return self.compact_session(ctx, key, params).await;
            }
            let (base, password, client) = self.upstream_ready(ctx, Some(key)).await?;
            self.require_owner_claim(ctx, key)?;
            self.flush_pending_config(key, &base, &password, &client, None).await;
            let stored = self.stored_config(key);
            let body = build_opencode_prompt_body(&input, &attachments, &params, stored.as_ref())?;
            let dir = params["directory"]
                .as_str()
                .or_else(|| params["cwd"].as_str());
            let (tail, body) = Self::native_input(&base, &password, &client, dir, body).await?;
            let url = append_directory_query(&format!("{base}/session/{}/{tail}", encode_seg(&key.conversation_id)), dir);
            let before = self.store.snapshot(key).map(|snapshot| snapshot.revision);
            let limit = Duration::from_millis(timeout_ms.unwrap_or(60_000).clamp(1, 600_000));
            let (status, response) = Self::request_json_with_delivery(
                &client, Method::POST, url, &password, Some(&body), limit, true,
            ).await?;
            let receipt = native_turn_receipt(status, response, tail, &key.conversation_id)?;
            // A native SSE event can arrive before its HTTP receipt. Never overwrite a
            // newer ready/error/terminal event with a late optimistic Running state.
            self.store.apply_delta_if(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        ..RunState::default()
                    },
                },
                |snapshot| snapshot.map(|s| s.revision) == before,
            );
            Ok(receipt)
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let (base, password, client) = self.upstream(ctx, Some(key))?;
            let turn = self.store.snapshot(key).map(|snap| (snap.revision, snap.run_state.active_turn_id));
            let url = format!(
                "{base}/session/{}/interrupt",
                encode_seg(&key.conversation_id)
            );
            let (status, body) = Self::request_json(
                &client,
                Method::POST,
                url,
                &password,
                Some(&json!({})),
                Duration::from_secs(20),
            )
            .await?;
            ensure_ok(status, &body, "interrupt")?;
            self.store.mark_turn_cancelling(key, turn);
            Ok(json!({ "interrupted": true }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let pending = self.store.snapshot(key).and_then(|snap| snap.pending_approvals.into_iter().find(|item| item.request_id == request_id))
                .ok_or_else(|| DriverError::conflict("OpenCode request is no longer pending for this session"))?;
            if let Some((action, params)) = native_interaction_reply(&pending, result.as_ref(), error.as_ref())? {
                return self.native_action(ctx, key, action, params).await;
            }
            let (base, password, client) = self.upstream(ctx, Some(key))?;
            let payload = normalize_permission_reply(result, error);
            let sid = encode_seg(&key.conversation_id);
            let rid = encode_seg(request_id);
            let primary = format!("{base}/session/{sid}/permission/{rid}/reply");
            let (mut status, mut body) = Self::request_json(
                &client,
                Method::POST,
                primary,
                &password,
                Some(&payload),
                Duration::from_secs(20),
            )
            .await?;
            if status == StatusCode::NOT_FOUND {
                let directory = self.store.inspect_snapshot(key, |snap| session_directory(snap).map(str::to_owned)).flatten();
                let fallback = legacy_location(format!("{base}/permission/{rid}/reply"), directory.as_deref());
                let mut v1_payload = json!({ "reply": payload["decision"] });
                if let Some(message) = payload.get("message") {
                    v1_payload["message"] = message.clone();
                }
                (status, body) = Self::request_json(
                    &client,
                    Method::POST,
                    fallback,
                    &password,
                    Some(&v1_payload),
                    Duration::from_secs(20),
                )
                .await?;
            }
            ensure_ok(status, &body, "permission reply")?;
            self.store.apply_delta(
                key,
                SessionDelta::ApprovalResolved {
                    request_id: request_id.to_owned(),
                },
            );
            Ok(json!({ "resolved": request_id }))
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let typed=patch["configId"].is_string();
            let patch=if let Some(id)=patch["configId"].as_str(){ let field=match id{"permission"=>"permissionMode", "model"|"variant"|"agent"=>id,_=>return Err(DriverError::bad_request("Unknown OpenCode config option"))}; let v=patch.get("value").ok_or_else(||DriverError::bad_request("Missing config option value"))?.clone(); if !match field {"model"=>v.is_string()||v.is_object(),"variant"=>v.is_null()||v.as_str().is_some_and(|s|!s.is_empty()),"agent"|"permissionMode"=>v.as_str().is_some_and(|s|!s.is_empty()),_=>false}{return Err(DriverError::bad_request("Invalid native OpenCode control value"))} if field=="model"{json!({"model":v,"variant":null})}else{Value::Object([(field.to_owned(),v)].into_iter().collect())} } else {patch};
            let Some(obj) = patch.as_object() else {
                return Err(DriverError::bad_request(
                    "OpenCode config patch must be a JSON object",
                ));
            };
            let (base, password, client) = match self.upstream(ctx, Some(key)) {
                Ok(up) => up,
                Err(err) if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE => {
                    let pending = self.stage_offline_config(key, obj, &patch)?;
                    return Ok(json!({
                        "ok": true,
                        "deferred": true,
                        "appliedWhen": "next_wake",
                        "pendingConfig": pending,
                    }));
                }
                Err(err) => return Err(err),
            };
            let sid = encode_seg(&key.conversation_id);
            let mut cfg = if typed {self.read_observed_config(key,&base,&password,&client).await?}else{self.stored_config(key).unwrap_or_default()};
            if typed&&obj.contains_key("variant")&&!obj.contains_key("model")&&cfg.model.is_none(){return Err(DriverError::conflict("OpenCode has no observed model for this reasoning change"));}
            let mut handled_session_field = false;
            let mut results = serde_json::Map::new();

            if let Some(model_val) = obj.get("model") {
                handled_session_field = true;
                let (_, next_model_id) = build_model_ref(model_val, None)?;
                let variant = match obj.get("variant") {
                    Some(value) => value.as_str().map(str::to_owned),
                    None if cfg.model.as_deref() == Some(next_model_id.as_str()) => cfg.variant.clone(),
                    None => None,
                };
                let (model_ref, model_id_str) = build_model_ref(model_val, variant.as_deref())?;
                cfg.model = Some(model_id_str);
                cfg.variant = model_ref["variant"].as_str().map(str::to_owned);
                let (status, body) = Self::request_json(
                    &client,
                    Method::POST,
                    format!("{base}/session/{sid}/model"),
                    &password,
                    Some(&json!({ "model": model_ref })),
                    Duration::from_secs(20),
                )
                .await?;
                ensure_ok(status, &body, "set model")?;
                results.insert("model".to_owned(), body);
            } else if let Some(variant_val) = obj.get("variant") {
                handled_session_field = true;
                cfg.variant = variant_val
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
                if let Some(model) = cfg.model.clone() {
                    let (model_ref, _) = build_model_ref(&json!(model), cfg.variant.as_deref())?;
                    let (status, body) = Self::request_json(
                        &client,
                        Method::POST,
                        format!("{base}/session/{sid}/model"),
                        &password,
                        Some(&json!({ "model": model_ref })),
                        Duration::from_secs(20),
                    )
                    .await?;
                    ensure_ok(status, &body, "set variant")?;
                    results.insert("variant".to_owned(), body);
                }
            }

            if let Some(agent) = obj.get("agent").and_then(Value::as_str) {
                handled_session_field = true;
                cfg.agent = Some(agent.to_owned());
                let (status, body) = Self::request_json(
                    &client,
                    Method::POST,
                    format!("{base}/session/{sid}/agent"),
                    &password,
                    Some(&json!({ "agent": agent })),
                    Duration::from_secs(20),
                )
                .await?;
                ensure_ok(status, &body, "set agent")?;
                results.insert("agent".to_owned(), body);
            }

            if let Some(mode) = obj.get("permissionMode").and_then(Value::as_str) {
                handled_session_field = true;
                if !opencode_perms::is_valid_mode(mode) {
                    return Err(DriverError::bad_request(format!(
                        "Unknown OpenCode permission mode: {mode}"
                    )));
                }
                cfg.permission_mode = Some(mode.to_owned());
                let rules = opencode_perms::session_rules(mode, cfg.agent.as_deref().unwrap_or(""))
                    .unwrap_or_default();
                let (status, body) = Self::request_json(
                    &client,
                    Method::PATCH,
                    format!("{base}/session/{sid}"),
                    &password,
                    Some(&json!({ "permissions": rules })),
                    Duration::from_secs(20),
                )
                .await?;
                ensure_ok(status, &body, "set permissions")?;
                results.insert("permissions".to_owned(), body);
            } else if let Some(perms) = obj.get("permissions") {
                handled_session_field = true;
                let (status, body) = Self::request_json(
                    &client,
                    Method::PATCH,
                    format!("{base}/session/{sid}"),
                    &password,
                    Some(&json!({ "permissions": perms })),
                    Duration::from_secs(20),
                )
                .await?;
                ensure_ok(status, &body, "set permissions")?;
                results.insert("permissions".to_owned(), body);
            }

            let runtime_patch = if let Some(rt) = obj.get("runtimeConfig").filter(|v| v.is_object())
            {
                Some(rt.clone())
            } else if !handled_session_field {
                Some(patch.clone())
            } else {
                None
            };
            if let Some(rt_patch) = runtime_patch {
                let (status, body) = Self::request_json(
                    &client,
                    Method::PATCH,
                    format!("{base}/config"),
                    &password,
                    Some(&rt_patch),
                    Duration::from_secs(20),
                )
                .await?;
                ensure_ok(status, &body, "config patch")?;
                results.insert("config".to_owned(), body);
                if obj.get("reload").and_then(Value::as_bool) == Some(true) {
                    let _ = Self::request_json(
                        &client,
                        Method::POST,
                        format!("{base}/location/reload"),
                        &password,
                        Some(&json!({})),
                        Duration::from_secs(15),
                    )
                    .await;
                }
            }

            if typed {
                match self.read_observed_config(key,&base,&password,&client).await {
                    Ok(actual)=>{
                        self.configs.lock().unwrap().insert(key.clone(),actual.clone());
                        self.emit_config_options(key,&actual);
                        return Ok(json!({"ok":true,"results":results,"nativeReadback":true}));
                    }
                    Err(_)=>return Ok(json!({"ok":true,"results":results,"nativeReadback":false})),
                }
            }
            self.configs.lock().unwrap().insert(key.clone(), cfg.clone());
            self.emit_config_options(key, &cfg);
            Ok(json!({ "ok": true, "results": results }))
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let prepared=self.resolved_context_with_host(ctx,Some(key)).await?;
            let (base,password,client)=self.upstream(&prepared,Some(key))?;
            let url = format!("{base}/session/{}", encode_seg(&key.conversation_id));
            let (status, body) = Self::request_json(
                &client,
                Method::DELETE,
                url,
                &password,
                None,
                Duration::from_secs(20),
            )
            .await?;
            ensure_ok(status, &body, "delete session")?;
            self.configs.lock().unwrap().remove(key);
            Ok(json!({ "deleted": true }))
        })
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let prepared=self.resolved_context_with_host(ctx,Some(key)).await?;
            let (base,password,client)=self.upstream(&prepared,Some(key))?;
            let url = format!("{base}/session/{}", encode_seg(&key.conversation_id));
            let (status, body) = Self::request_json(
                &client,
                Method::PATCH,
                url,
                &password,
                Some(&json!({ "title": title })),
                Duration::from_secs(20),
            )
            .await?;
            ensure_ok(status, &body, "rename session")?;
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "title": title }),
                },
            );
            Ok(if body.is_null() {
                json!({ "title": title })
            } else {
                body
            })
        })
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let prepared=self.resolved_context_with_host(ctx,Some(key)).await?;
            let (base,password,client)=self.upstream(&prepared,Some(key))?;
            let url = format!("{base}/session/{}", encode_seg(&key.conversation_id));
            let (status, body) = Self::request_json(
                &client,
                Method::PATCH,
                url,
                &password,
                Some(&json!({ "archived": archived })),
                Duration::from_secs(20),
            )
            .await?;
            ensure_ok(status, &body, "archive session")?;
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "archived": archived }),
                },
            );
            Ok(if body.is_null() {
                json!({ "archived": archived })
            } else {
                body
            })
        })
    }

    fn fork_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let resolved = self.resolved_context_with_host(ctx, Some(key)).await?;
            let ctx = &resolved;
            let (base, password, client) = self.upstream(ctx, Some(key))?;
            let payload = if params.is_object() {
                params
            } else {
                json!({})
            };
            let url = format!("{base}/session/{}/fork", encode_seg(&key.conversation_id));
            let (status, body) = Self::request_json(
                &client,
                Method::POST,
                url,
                &password,
                Some(&payload),
                Duration::from_secs(30),
            )
            .await?;
            ensure_ok(status, &body, "fork session")?;
            let forked = unwrap_data(&body);
            let new_id = forked["id"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("OpenCode fork returned no session id"))?;
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Opencode, new_id)
                .map_err(DriverError::internal)?;
            self.require_owner_claim(ctx, &new_key)?;
            if ctx.opencode_generation.is_none() {
                let mut owners = self.owners.lock().unwrap();
                if let Some(owner) = owners.get(key).cloned() { owners.entry(new_key.clone()).or_insert(owner); }
            }
            let mut snap = SessionSnapshot::empty(new_key);
            snap.native_ext = forked.clone();
            if let Some(runtime) = self.runtime_for(ctx, &snap.key) { snap.native_ext["openCodeRuntimeId"] = json!(runtime); }
            Ok(self.store.replace_snapshot(snap))
        })
    }

    fn compact_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let prepared=self.resolved_context_with_host(ctx,Some(key)).await?;
            let (base,password,client)=self.upstream(&prepared,Some(key))?;
            let sid = encode_seg(&key.conversation_id);
            let prefer_summarize = params.get("providerID").is_some()
                || params.get("modelID").is_some()
                || params.get("useSummarize").and_then(Value::as_bool) == Some(true);

            let (status, body) = if prefer_summarize {
                let payload = if params.is_object() { params } else { json!({}) };
                Self::request_json(
                    &client,
                    Method::POST,
                    format!("{base}/session/{sid}/summarize"),
                    &password,
                    Some(&payload),
                    Duration::from_secs(60),
                )
                .await?
            } else {
                let compact_payload = json!({
                    "id": params["id"].as_str().map(str::to_owned).unwrap_or_else(|| format!("cmp_{}", now_ms())),
                    "delivery": params["delivery"].as_str().unwrap_or("steer"),
                });
                let (st, bd) = Self::request_json(
                    &client,
                    Method::POST,
                    format!("{base}/session/{sid}/compact"),
                    &password,
                    Some(&compact_payload),
                    Duration::from_secs(60),
                )
                .await?;
                if st == StatusCode::NOT_FOUND {
                    let fallback = if params.is_object() { params } else { json!({}) };
                    Self::request_json(
                        &client,
                        Method::POST,
                        format!("{base}/session/{sid}/summarize"),
                        &password,
                        Some(&fallback),
                        Duration::from_secs(60),
                    )
                    .await?
                } else {
                    (st, bd)
                }
            };
            ensure_ok(status, &body, "compact session")?;
            Ok(if body.is_null() {
                json!({ "compacted": true })
            } else {
                body
            })
        })
    }

    fn revert_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let prepared=self.resolved_context_with_host(ctx,Some(key)).await?;
            let (base,password,client)=self.upstream(&prepared,Some(key))?;
            let sid = encode_seg(&key.conversation_id);
            let action = params["action"].as_str().unwrap_or("");
            let cancel = params["unrevert"].as_bool() == Some(true)
                || params["cancel"].as_bool() == Some(true)
                || matches!(action, "unrevert" | "cancel");
            let commit = params["commitOnly"].as_bool() == Some(true) || action == "commit";
            let session_url = format!("{base}/session/{sid}");
            let read_session = || async {
                let (status, body) = Self::request_json(
                    &client, Method::GET, session_url.clone(), &password, None, Duration::from_secs(30),
                )
                .await?;
                ensure_ok(status, &body, "read revert state")?;
                let session = unwrap_data(&body);
                if session["id"].as_str() != Some(key.conversation_id.as_str()) {
                    return Err(DriverError::conflict("OpenCode session changed during revert"));
                }
                Ok(session["revert"].clone())
            };
            let current = read_session().await?;

            if cancel || commit {
                let expected = &params["expectedRevert"];
                if !expected.is_object() || current != *expected {
                    return Err(DriverError::conflict("OpenCode revert changed; review it again"));
                }
                let (method, tail) = if cancel {
                    (Method::DELETE, "revert")
                } else {
                    (Method::POST, "revert/commit")
                };
                let (status, body) = Self::request_json(
                    &client, method, format!("{session_url}/{tail}"), &password, None,
                    Duration::from_secs(30),
                )
                .await?;
                ensure_ok(status, &body, "settle revert")?;
                return Ok(body);
            }

            if !current.is_null() {
                return Err(DriverError::conflict("OpenCode already has a staged revert"));
            }
            let message_id = params["messageID"]
                .as_str()
                .or_else(|| params["messageId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("OpenCode revert requires messageID"))?;
            let restore_files = params["files"]
                .as_bool()
                .or_else(|| params["restoreFiles"].as_bool())
                .unwrap_or(false);
            let stage_body = json!({ "messageID": message_id, "files": restore_files });
            let (status, staged) = Self::request_json(
                &client, Method::POST, format!("{session_url}/revert/stage"), &password,
                Some(&stage_body), Duration::from_secs(30),
            )
            .await?;
            ensure_ok(status, &staged, "stage revert")?;
            let expected = unwrap_data(&staged);
            if expected["messageID"].as_str() != Some(message_id) || read_session().await? != *expected {
                return Err(DriverError::conflict("OpenCode did not confirm the staged revert"));
            }
            if params["stageOnly"].as_bool() == Some(true) || action == "stage" {
                return Ok(staged);
            }
            let (status, body) = Self::request_json(
                &client, Method::POST, format!("{session_url}/revert/commit"), &password, None,
                Duration::from_secs(30),
            )
            .await?;
            ensure_ok(status, &body, "commit revert")?;
            Ok(body)
        })
    }

    fn native_action<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        action: &'a str,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if matches!(action,"team_scope_probe"|"team_scope_attach"|"team_scope_release"){return self.native_team_scope(ctx,key,action,&params)}
            let prepared=self.resolved_context_with_host(ctx,Some(key)).await?;
            let (base,password,client)=self.upstream(&prepared,Some(key))?;
            let sid = encode_seg(&key.conversation_id);
            let dir = params["directory"]
                .as_str()
                .or_else(|| params["cwd"].as_str());
            let timeout = Duration::from_secs(30);

            match action {
                "form_reply" | "form.reply" => {
                    let form_id = require_str(&params, &["formId", "formID", "id"])?;
                    let body = if params.get("answer").is_some() {
                        json!({ "answer": params["answer"] })
                    } else {
                        params.clone()
                    };
                    let url = format!("{base}/session/{sid}/form/{}/reply", encode_seg(form_id));
                    let (mut status, mut resp) = Self::request_json(
                        &client,
                        Method::POST,
                        url,
                        &password,
                        Some(&body),
                        timeout,
                    )
                    .await?;
                    if status == StatusCode::NOT_FOUND {
                        let alt = format!("{base}/session/{sid}/form/{}", encode_seg(form_id));
                        (status, resp) = Self::request_json(
                            &client,
                            Method::POST,
                            alt,
                            &password,
                            Some(&body),
                            timeout,
                        )
                        .await?;
                    }
                    ensure_ok(status, &resp, "form reply")?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::ApprovalResolved {
                            request_id: form_id.to_owned(),
                        },
                    );
                    Ok(if resp.is_null() {
                        json!({ "resolved": form_id })
                    } else {
                        resp
                    })
                }
                "form_cancel" | "form.cancel" => {
                    let form_id = require_str(&params, &["formId", "formID", "id"])?;
                    let url = format!("{base}/session/{sid}/form/{}", encode_seg(form_id));
                    let (status, resp) = Self::request_json(
                        &client,
                        Method::DELETE,
                        url,
                        &password,
                        None,
                        timeout,
                    )
                    .await?;
                    ensure_ok(status, &resp, "form cancel")?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::ApprovalResolved {
                            request_id: form_id.to_owned(),
                        },
                    );
                    Ok(json!({ "cancelled": form_id }))
                }
                "form_list" | "form.list" => {
                    dispatch_simple(&client, Method::GET, format!("{base}/session/{sid}/form"), &password, None, "form list").await
                }
                "question_reply" | "question.reply" => {
                    let qid = require_str(&params, &["questionId", "questionID", "requestId", "id"])?;
                    let directory = self.store.inspect_snapshot(key, |snap| session_directory(snap).map(str::to_owned)).flatten();
                    let url = legacy_location(format!("{base}/question/{}/reply", encode_seg(qid)), directory.as_deref().or(dir));
                    let (status, resp) = Self::request_json(
                        &client,
                        Method::POST,
                        url,
                        &password,
                        Some(&json!({ "answers": params["answers"] })),
                        timeout,
                    )
                    .await?;
                    ensure_ok(status, &resp, "question reply")?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::ApprovalResolved {
                            request_id: qid.to_owned(),
                        },
                    );
                    Ok(if resp.is_null() {
                        json!({ "resolved": qid })
                    } else {
                        resp
                    })
                }
                "question_reject" | "question.reject" => {
                    let qid = require_str(&params, &["questionId", "questionID", "requestId", "id"])?;
                    let directory = self.store.inspect_snapshot(key, |snap| session_directory(snap).map(str::to_owned)).flatten();
                    let url = legacy_location(format!("{base}/question/{}/reject", encode_seg(qid)), directory.as_deref().or(dir));
                    let (status, resp) = Self::request_json(
                        &client,
                        Method::POST,
                        url,
                        &password,
                        Some(&json!({})),
                        timeout,
                    )
                    .await?;
                    ensure_ok(status, &resp, "question reject")?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::ApprovalResolved {
                            request_id: qid.to_owned(),
                        },
                    );
                    Ok(json!({ "rejected": qid }))
                }
                "inbox_list" | "inbox.list" => {
                    dispatch_simple(&client, Method::GET, format!("{base}/session/{sid}/inbox"), &password, None, "inbox list").await
                }
                "inbox_update" | "inbox.update" | "inbox_steer" => {
                    let item_id = require_str(&params, &["itemId", "inboxID", "id"])?;
                    let delivery = params["delivery"].as_str().unwrap_or("steer");
                    dispatch_simple(
                        &client,
                        Method::PATCH,
                        format!("{base}/session/{sid}/inbox/{}", encode_seg(item_id)),
                        &password,
                        Some(&json!({ "delivery": delivery })),
                        "inbox update",
                    )
                    .await
                }
                "inbox_delete" | "inbox.delete" | "inbox_cancel" => {
                    let item_id = require_str(&params, &["itemId", "inboxID", "id"])?;
                    dispatch_simple(
                        &client,
                        Method::DELETE,
                        format!("{base}/session/{sid}/inbox/{}", encode_seg(item_id)),
                        &password,
                        None,
                        "inbox delete",
                    )
                    .await
                }
                "move_session" | "session.move" => {
                    let target_dir = require_str(&params, &["directory", "cwd"])?;
                    let delivery = params["delivery"].as_str().unwrap_or("queue");
                    dispatch_simple(
                        &client,
                        Method::POST,
                        format!("{base}/session/{sid}/move"),
                        &password,
                        Some(&json!({ "directory": target_dir, "delivery": delivery })),
                        "move session",
                    )
                    .await
                }
                "agents" | "agent_list" | "agent.list" => {
                    dispatch_simple(&client, Method::GET, append_directory_query(&format!("{base}/agent"), dir), &password, None, "agent list").await
                }
                "commands" | "command_list" | "command.list" => {
                    dispatch_simple(&client, Method::GET, append_directory_query(&format!("{base}/command"), dir), &password, None, "command list").await
                }
                "command_run" | "command.run" => {
                    dispatch_simple(
                        &client,
                        Method::POST,
                        append_directory_query(&format!("{base}/session/{sid}/command"), dir),
                        &password,
                        Some(&params),
                        "command run",
                    )
                    .await
                }
                "skills" | "skill_list" | "skill.list" => {
                    dispatch_simple(&client, Method::GET, append_directory_query(&format!("{base}/skill"), dir), &password, None, "skill list").await
                }
                "mcp_resources" | "mcp.resource" => {
                    dispatch_simple(&client, Method::GET, append_directory_query(&format!("{base}/mcp/resource"), dir), &password, None, "mcp resources").await
                }
                "permission_list" | "permission.list" => {
                    dispatch_simple(&client, Method::GET, format!("{base}/session/{sid}/permission"), &password, None, "permission list").await
                }
                "permission_saved_list" | "permission.saved.list" => {
                    dispatch_simple(&client, Method::GET, append_directory_query(&format!("{base}/permission/saved"), dir), &password, None, "saved permissions").await
                }
                "permission_saved_update" | "permission.saved.update" => {
                    let perm_id = require_str(&params, &["id", "permissionId"])?;
                    let act = require_str(&params, &["action"])?;
                    let resource = params["resource"].as_str().unwrap_or("");
                    dispatch_simple(
                        &client,
                        Method::PATCH,
                        append_directory_query(&format!("{base}/permission/saved/{}", encode_seg(perm_id)), dir),
                        &password,
                        Some(&json!({ "action": act, "resource": resource })),
                        "update saved permission",
                    )
                    .await
                }
                "permission_saved_delete" | "permission.saved.delete" => {
                    let perm_id = require_str(&params, &["id", "permissionId"])?;
                    dispatch_simple(
                        &client,
                        Method::DELETE,
                        append_directory_query(&format!("{base}/permission/saved/{}", encode_seg(perm_id)), dir),
                        &password,
                        None,
                        "delete saved permission",
                    )
                    .await
                }
                "share" | "session.share" => {
                    dispatch_simple(&client, Method::POST, format!("{base}/session/{sid}/share"), &password, Some(&json!({})), "share session").await
                }
                "unshare" | "session.unshare" => {
                    dispatch_simple(&client, Method::DELETE, format!("{base}/session/{sid}/share"), &password, None, "unshare session").await
                }
                "context" | "session.context" => {
                    dispatch_simple(&client, Method::GET, format!("{base}/session/{sid}/context"), &password, None, "session context").await
                }
                "active" | "session.active" => {
                    dispatch_simple(&client, Method::GET, format!("{base}/session/active"), &password, None, "active sessions").await
                }
                "export" | "session.export" => {
                    let sanitize = params["sanitize"].as_bool().unwrap_or(false);
                    dispatch_simple(
                        &client,
                        Method::GET,
                        format!("{base}/experimental/session/{sid}/export?sanitize={sanitize}"),
                        &password,
                        None,
                        "export session",
                    )
                    .await
                }
                _ => Err(DriverError::not_implemented(format!(
                    "OpenCode native action '{action}' is not supported"
                ))),
            }
        })
    }
}
