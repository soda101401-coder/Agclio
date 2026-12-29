//! Settings inventories reuse the one exact upstream SSE; no session or CLI wake is needed.
use super::*;
use axum::extract::ws::{Message,WebSocketUpgrade};
use axum::response::Response;

#[derive(Clone)]
pub(super) struct SseFeed {
    pub(super) ready:tokio::sync::watch::Receiver<bool>,
    pub(super) events:tokio::sync::broadcast::Sender<Value>,
}

pub(super) async fn serve(driver:Arc<OpenCodeDriver>,ctx:DriverContext,action:String,ws:WebSocketUpgrade)->Response {
    if action!="inventory-watch" {return crate::session_runtime::err_response(DriverError::not_implemented("Unsupported OpenCode provider stream"))}
    let admit=||->Result<_,DriverError>{
        // A retired owner is a terminal conflict, not a transient 503 to retry.
        let requested_generation=ctx.opencode_generation.as_deref().ok_or_else(||DriverError::conflict("OpenCode inventory generation unavailable"))?;
        let requested_runtime=ctx.runtime_selection().ok_or_else(||DriverError::conflict("OpenCode inventory runtime unavailable"))?;
        if driver.proxy.generation_for_runtime(requested_runtime).as_deref()!=Some(requested_generation)
            ||driver.proxy.profile_for_generation(requested_generation).as_deref()!=Some(ctx.profile.as_str()) {
            return Err(DriverError::conflict("OpenCode inventory owner stopped or changed"))
        }
        let resolved=driver.resolved_context(&ctx,None)?;
        let generation=resolved.opencode_generation.as_deref().ok_or_else(||DriverError::unavailable("OpenCode native generation unavailable"))?;
        let runtime=resolved.runtime_selection().ok_or_else(||DriverError::unavailable("OpenCode runtime unavailable"))?;
        // Never borrow a different selected account or wake/pin an idle instance.
        if ctx.opencode_generation.as_deref()!=Some(generation)
            ||driver.proxy.profile_for_generation(generation).as_deref()!=Some(ctx.profile.as_str())
            ||driver.proxy.runtime_for_generation(generation).as_deref()!=Some(runtime) {
            return Err(DriverError::conflict("OpenCode inventory owner changed"))
        }
        let (port,username,password,client)=driver.proxy.resolve_upstream_auth(Some(generation))
            .ok_or_else(||DriverError::unavailable("OpenCode native generation stopped"))?;
        let _=driver.ensure_sse_bridge(port,&OpenCodeAuth{username,password},&client,&ctx.profile,Some(generation));
        let key=(port,ctx.profile.clone(),Some(generation.to_owned()));
        let feeds=driver.attached_sse.lock().unwrap();
        let feed=feeds.get(&key).ok_or_else(||DriverError::unavailable("OpenCode native observation ended"))?;
        Ok((feed.events.subscribe(),feed.ready.clone(),runtime.to_owned(),generation.to_owned()))
    };
    let (mut events,mut ready,runtime,generation)=match admit(){Ok(v)=>v,Err(e)=>return crate::session_runtime::err_response(e)};
    ws.on_upgrade(move|mut socket|async move{
        let current=||driver.proxy.generation_for_runtime(&runtime).as_deref()==Some(generation.as_str())
            &&driver.proxy.profile_for_generation(&generation).as_deref()==Some(ctx.profile.as_str());
        // The receiver is already registered on this exact feed; acknowledge readiness,
        // not merely an HTTP WS handshake, so a reconnect can re-read missed inventory.
        let mut announced=*ready.borrow_and_update();
        let ready_frame=json!({"type":"ready","runtimeId":runtime,"generation":generation});
        let stopped_frame=json!({"type":"stopped","runtimeId":runtime,"generation":generation});
        if announced && (!current() || socket.send(Message::Text(ready_frame.to_string().into())).await.is_err()) {return}
        let mut disconnected=false;
        loop {
            tokio::select!{
                inbound=socket.recv()=>{if matches!(inbound,None|Some(Err(_))|Some(Ok(Message::Close(_)))){break}},
                state=ready.changed()=>{
                    if state.is_err(){
                        if !current(){let _=socket.send(Message::Text(stopped_frame.to_string().into())).await;}
                        break
                    }
                    let connected=*ready.borrow_and_update();
                    if !connected {disconnected=true}
                    else if !announced || disconnected {
                        if !current(){break}
                        let frame=if announced {json!({"type":"resync","runtimeId":runtime,"generation":generation})}
                            else {ready_frame.clone()};
                        announced=true;
                        disconnected=false;
                        if socket.send(Message::Text(frame.to_string().into())).await.is_err(){break}
                    }
                },
                event=events.recv()=>{
                    let value=match event {
                        Ok(v)=>v,
                        Err(tokio::sync::broadcast::error::RecvError::Lagged(_))=>json!({"type":"resync","runtimeId":runtime,"generation":generation}),
                        Err(_)=>{
                            if !current(){let _=socket.send(Message::Text(stopped_frame.to_string().into())).await;}
                            break
                        },
                    };
                    if !current(){break}
                    if socket.send(Message::Text(value.to_string().into())).await.is_err(){break}
                }
            }
        }
    })
}
