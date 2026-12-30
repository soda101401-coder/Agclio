//! Explicit executor-switch cleanup of one Claude runtime. Native lease
//! ownership, not Android's process-local binding cache, defines the scope.
use super::*;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct RuntimeStop {
    runtime_id: String,
}

async fn stop_runtime(host: &Host, runtime_id: &str) -> io::Result<(usize, bool)> {
    if runtime_id.trim().is_empty() {
        return Err(invalid("Claude runtime identity required"));
    }
    let sessions = {
        let sessions = host.sessions.lock().await;
        let scoped = sessions
            .values()
            .filter(|instance| {
                instance.runtime_id.as_deref() == Some(runtime_id) && !*instance.reaped.borrow()
            })
            .cloned()
            .collect::<Vec<_>>();
        for instance in &scoped {
            instance.stop.send_replace(true);
        }
        scoped
    };
    // Do not seal the Host, clear session history, or stop another runtime.
    // The caller separately holds/awaits the real environment maintenance
    // lease before publishing an executor switch.
    let (stopped, login) = tokio::join!(
        futures_util::future::join_all(sessions.iter().map(Instance::stop)),
        host.control.stop_login_for_runtime(runtime_id)
    );
    stopped.into_iter().collect::<io::Result<Vec<_>>>()?;
    Ok((sessions.len(), login?))
}

pub(super) async fn stop_route(State(host): State<Host>, Json(req): Json<RuntimeStop>) -> Response {
    match stop_runtime(&host, &req.runtime_id).await {
        Ok((sessions, login)) => response(
            StatusCode::OK,
            json!({
                "success": true, "runtime_id": req.runtime_id, "reaped": true,
                "sessions": sessions, "login_reaped": login
            }),
        ),
        Err(_) => fail(StatusCode::CONFLICT, "Claude runtime cleanup not confirmed"),
    }
}

#[cfg(test)]
pub(super) fn test_instance(
    runtime_id: Option<&str>,
    generation: u64,
) -> (Instance, watch::Receiver<bool>, watch::Sender<bool>) {
    let (stop, stopped) = watch::channel(false);
    let (reap, reaped) = watch::channel(false);
    let (changed, _) = watch::channel(0);
    (
        Instance {
            generation,
            runtime_id: runtime_id.map(str::to_owned),
            stream: Arc::new(Mutex::new(Stream::new())),
            projector: Default::default(),
            writer: Arc::new(Mutex::new(None)),
            stop,
            reaped,
            changed,
            history: None,
            phone: Arc::new(super::phone::State::default()),
        },
        stopped,
        reap,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn executor_switch_receipt_is_scoped_and_empty_scope_fails() {
        let (_shutdown, shutdown) = watch::channel(false);
        let host = Host::new(PathBuf::from("/unused-runtime-core"), shutdown);
        let receipt = stop_route(
            State(host.clone()),
            Json(RuntimeStop {
                runtime_id: "app:linux:debian".into(),
            }),
        )
        .await;
        assert_eq!(receipt.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(receipt.into_body(), 4096)
            .await
            .unwrap();
        let result: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(result["runtime_id"], "app:linux:debian");
        assert_eq!(result["sessions"], 0);
        assert_eq!(result["reaped"], true);
        assert_eq!(result["login_reaped"], false);
        assert_eq!(
            stop_route(
                State(host),
                Json(RuntimeStop {
                    runtime_id: "".into(),
                })
            )
            .await
            .status(),
            StatusCode::CONFLICT
        );
    }

    #[tokio::test]
    async fn executor_switch_stops_only_native_matching_runtime() {
        let (_shutdown, shutdown) = watch::channel(false);
        let host = Host::new(PathBuf::from("/unused-runtime-core"), shutdown);
        let (target, mut stopped, reaped) = test_instance(Some("app:linux:debian"), 10);
        let (other, _other_stop, _other_reap) = test_instance(Some("app:linux:ubuntu"), 20);
        let (unbound, _unbound_stop, _unbound_reap) = test_instance(None, 30);
        {
            let mut table = host.sessions.lock().await;
            table.insert("target".into(), target.clone());
            table.insert("other".into(), other.clone());
            table.insert("unbound".into(), unbound.clone());
        }
        // Emulate the actual supervisor exit receipt; a stop flag alone
        // must not complete the switch.
        let waiter = tokio::spawn({
            let host = host.clone();
            async move { stop_runtime(&host, "app:linux:debian").await }
        });
        stopped.wait_for(|value| *value).await.unwrap();
        assert!(!waiter.is_finished());
        reaped.send_replace(true);
        assert_eq!(waiter.await.unwrap().unwrap(), (1, false));
        assert!(*target.reaped.borrow());
        assert!(!*other.stop.borrow());
        assert!(!*unbound.stop.borrow());
        assert!(!host.sealed.load(Ordering::Acquire));
        assert!(stop_runtime(&host, "").await.is_err());
    }
}
