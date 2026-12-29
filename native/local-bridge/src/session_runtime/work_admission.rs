//! One native host work lease. The actual operation retains it until its
//! owner settles; idle retirement and new work admission share one lock.
use std::sync::{Arc,Mutex,atomic::{AtomicUsize,Ordering}};

#[derive(Clone,Default)]
pub(crate) struct NativeWorkAdmission(Arc<State>);

#[derive(Default)]
struct State {
    closed: Mutex<bool>,
    active: AtomicUsize,
}

pub(crate) struct WorkLease(Arc<State>);

impl NativeWorkAdmission {
    pub(crate) fn acquire(&self) -> Option<WorkLease> {
        let closed=self.0.closed.lock().unwrap_or_else(|e|e.into_inner());
        if *closed { return None; }
        self.0.active.fetch_add(1,Ordering::AcqRel);
        Some(WorkLease(self.0.clone()))
    }

    pub(crate) fn acquire_io(&self) -> std::io::Result<WorkLease> {
        self.acquire().ok_or_else(||std::io::Error::new(std::io::ErrorKind::WouldBlock,
            "Native runtime is retiring; reconnect"))
    }

    pub(crate) fn active_count(&self) -> usize { self.0.active.load(Ordering::Acquire) }
    pub(crate) fn is_active(&self) -> bool { self.active_count()!=0 }

    /// Only the actual idle transition closes admission. Explicit stop and
    /// existing per-owner cancellation remain separate operations.
    pub(crate) fn close_if_idle(&self, eligible: impl FnOnce()->bool) -> bool {
        let mut closed=self.0.closed.lock().unwrap_or_else(|e|e.into_inner());
        if *closed || self.is_active() || !eligible() { return false; }
        *closed=true;
        true
    }
}

impl Drop for WorkLease {
    fn drop(&mut self) { self.0.active.fetch_sub(1,Ordering::AcqRel); }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn actual_owner_keeps_work_until_all_cloned_admission_handles_settle() {
        let ledger=NativeWorkAdmission::default();
        let other=ledger.clone();
        let a=ledger.acquire().unwrap();
        let b=other.acquire_io().unwrap();
        assert_eq!(ledger.active_count(),2);
        assert!(!other.close_if_idle(||true));
        drop(a);
        assert_eq!(other.active_count(),1);
        assert!(!ledger.close_if_idle(||true));
        drop(b);
        assert!(!ledger.close_if_idle(||false));
        assert!(ledger.close_if_idle(||true));
        assert!(other.acquire().is_none());
        assert!(other.acquire_io().is_err());
    }
    #[test]
    fn close_and_acquire_are_mutually_exclusive() {
        use std::sync::Barrier;
        for _ in 0..128 {
            let ledger=NativeWorkAdmission::default();
            let other=ledger.clone();
            let barrier=Arc::new(Barrier::new(2));let started=barrier.clone();
            let t=std::thread::spawn(move||{ started.wait();other.acquire() });
            barrier.wait();
            let retired=ledger.close_if_idle(||true);
            let acquired=t.join().unwrap();
            assert_ne!(retired,acquired.is_some());
            drop(acquired);
            assert_eq!(ledger.active_count(),0);
        }
    }
    #[test]
    fn work_cannot_enter_between_idle_observation_and_close() {
        use std::sync::Barrier;
        let ledger=NativeWorkAdmission::default();
        let other=ledger.clone();
        let checked=Arc::new(Barrier::new(2));let observed=checked.clone();
        let t=std::thread::spawn(move||{ observed.wait();other.acquire() });
        assert!(ledger.close_if_idle(||{
            assert_eq!(ledger.active_count(),0);
            checked.wait();
            true
        }));
        assert!(t.join().unwrap().is_none());
        assert_eq!(ledger.active_count(),0);
    }

}
