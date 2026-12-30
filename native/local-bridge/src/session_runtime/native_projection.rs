//! Single authoritative native transport consumer. Provider readers keep their
//! own framing/owner locks, while projection is ordered and bounded; external
//! observation remains a separate replay contract.
use std::sync::{Arc, Mutex};
use tokio::sync::mpsc;

pub(crate) enum NativeProjectionEvent<T> {
    Frame(T),
    Exited(String),
}

pub(crate) struct NativeProjectionQueue<T> {
    sender: Arc<Mutex<Option<mpsc::Sender<NativeProjectionEvent<T>>>>>,
}

impl<T> Clone for NativeProjectionQueue<T> {
    fn clone(&self) -> Self { Self { sender: self.sender.clone() } }
}

impl<T> Default for NativeProjectionQueue<T> {
    fn default() -> Self { Self { sender: Arc::default() } }
}

impl<T: Send + 'static> NativeProjectionQueue<T> {
    pub(crate) fn subscribe(&self, capacity: usize, available: impl FnOnce()->bool)
        -> Option<mpsc::Receiver<NativeProjectionEvent<T>>> {
        let mut slot=self.sender.lock().unwrap_or_else(|e|e.into_inner());
        if !available() || slot.as_ref().is_some_and(|sender|!sender.is_closed()) {return None;}
        let (sender,receiver)=mpsc::channel(capacity);
        *slot=Some(sender);
        Some(receiver)
    }

    // Capture under the producer's protocol lock when initial retained replay is
    // needed; send after releasing it. Otherwise attachment may replay and send
    // the same frame, or deadlock a native request-state observation.
    pub(crate) fn sender(&self)->Option<mpsc::Sender<NativeProjectionEvent<T>>> {
        self.sender.lock().unwrap_or_else(|e|e.into_inner()).clone()
    }

    pub(crate) async fn send(sender: Option<mpsc::Sender<NativeProjectionEvent<T>>>, frame:T) {
        if let Some(sender)=sender {let _=sender.send(NativeProjectionEvent::Frame(frame)).await;}
    }

    // Actual reader/process EOF, not a renderer connection. Finish after all
    // previous queued frames without delaying OS process reaping.
    pub(crate) fn finish(&self, reason:String) {
        let sender=self.sender.lock().unwrap_or_else(|e|e.into_inner()).take();
        if let Some(sender)=sender {
            tokio::spawn(async move {let _=sender.send(NativeProjectionEvent::Exited(reason)).await;});
        }
    }
}
