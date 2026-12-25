//! Android-only graceful idle admission. The same native owner closes new
//! product requests only after its actual work has drained. Explicit stop
//! is still the ordinary shutdown path.
use crate::session_runtime::{host_requests::HostRequests, SessionRuntime};
use axum::{extract::{Request,State}, http::{HeaderMap,StatusCode}, middleware::{self,Next},
    response::{IntoResponse,Response}, routing::post, Json, Router};
use serde::Deserialize;
use serde_json::json;
use std::sync::{Arc,Mutex};
use tokio::sync::watch;

#[derive(Default)]
struct Admission { requests: usize, retiring: bool }
struct RequestLease(Arc<Mutex<Admission>>);
impl Drop for RequestLease {
    fn drop(&mut self) { self.0.lock().unwrap_or_else(|e|e.into_inner()).requests -= 1; }
}

#[derive(Clone)]
pub(crate) struct IdleRetirement {
    state: Arc<Mutex<Admission>>,
    runtime: SessionRuntime,
    broker: HostRequests,
    shutdown: watch::Sender<bool>,
}
impl IdleRetirement {
    pub(crate) fn new(runtime: SessionRuntime, broker: HostRequests, shutdown: watch::Sender<bool>) -> Self {
        Self { state: Default::default(), runtime, broker, shutdown }
    }
    pub(crate) fn mount<S: Clone + Send + Sync + 'static>(self, router: Router<S>) -> Router<S> {
        router.merge(Router::new().route("/api/local/session-host/idle-retire",post(retire)).with_state(self.clone()))
            .route_layer(middleware::from_fn_with_state(self, track_request))
    }
    fn acquire(&self) -> Option<RequestLease> {
        let mut state = self.state.lock().unwrap_or_else(|e|e.into_inner());
        if state.retiring || *self.shutdown.borrow() { return None; }
        state.requests += 1;
        Some(RequestLease(self.state.clone()))
    }
    fn begin(&self, profile: &str) -> bool {
        let mut state = self.state.lock().unwrap_or_else(|e|e.into_inner());
        if state.retiring { return true; }
        if state.requests != 0 || !self.runtime.begin_idle_shutdown(profile,&self.shutdown) { return false; }
        state.retiring = true;
        true
    }
}
async fn track_request(State(gate): State<IdleRetirement>, request: Request, next: Next) -> Response {
    // Host request/receipt/activity are the existing private control plane,
    // including its long poll. Every product API, not a provider allow-list,
    // contributes a lease before any user request reaches its native owner.
    if request.uri().path().starts_with("/api/local/session-host/") {
        return next.run(request).await;
    }
    let Some(_lease) = gate.acquire() else {
        return (StatusCode::SERVICE_UNAVAILABLE,Json(json!({"success":false,"error":"Native runtime is retiring; reconnect"}))).into_response();
    };
    next.run(request).await
}
#[derive(Deserialize)]
struct Retire { profile: String }
async fn retire(State(gate): State<IdleRetirement>, headers: HeaderMap, Json(input): Json<Retire>) -> Response {
    if !gate.broker.authorized(&headers) {
        return (StatusCode::FORBIDDEN,Json(json!({"success":false,"error":"Host control authorization required"}))).into_response();
    }
    Json(json!({"success":true,"accepted":gate.begin(&input.profile)})).into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn runtime_cannot_retire_under_a_live_product_request_or_wrong_host_scope() {
        let (end, shutdown) = watch::channel(false);
        let broker = HostRequests::new("a".repeat(64)).unwrap();
        let runtime = SessionRuntime::builder().with_shutdown(shutdown.clone()).with_host_requests(broker.clone()).build();
        let gate=IdleRetirement::new(runtime,broker.clone(),end);
        let routes=gate.clone().mount(Router::new().merge(broker.routes()).route("/work",axum::routing::get(||async{"ok"})));
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url=format!("http://{}",listener.local_addr().unwrap());
        let server=tokio::spawn(async move{axum::serve(listener,routes).await.unwrap()});
        let client=reqwest::Client::new();
        let body=json!({"profile":"work","foreground":false,"pressure":false,"backgroundAgeMs":15000,"startupRemainingMs":null,"focus":null,"externalWork":false});
        assert!(client.post(format!("{url}/api/local/session-host/activity")).header("x-agclio-host-control","a".repeat(64)).json(&body).send().await.unwrap().status().is_success());
        let call=|profile:&str|client.post(format!("{url}/api/local/session-host/idle-retire")).header("x-agclio-host-control","a".repeat(64)).json(&json!({"profile":profile}));
        assert_eq!(client.post(format!("{url}/api/local/session-host/idle-retire")).json(&json!({"profile":"work"})).send().await.unwrap().status(),StatusCode::FORBIDDEN);
        let busy=gate.acquire().unwrap();
        assert_eq!(call("work").send().await.unwrap().json::<serde_json::Value>().await.unwrap()["accepted"],false);
        drop(busy);
        assert_eq!(call("wrong").send().await.unwrap().json::<serde_json::Value>().await.unwrap()["accepted"],false);
        assert!(!*shutdown.borrow());
        assert_eq!(call("work").send().await.unwrap().json::<serde_json::Value>().await.unwrap()["accepted"],true);
        assert!(*shutdown.borrow());
        assert_eq!(client.get(format!("{url}/work")).send().await.unwrap().status(),StatusCode::SERVICE_UNAVAILABLE);
        server.abort();
    }
}
