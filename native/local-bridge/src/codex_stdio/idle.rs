use super::{io, Codex};

impl Codex {
    /// The native session owns every thread's requests. Decide under the same lock
    /// as request publication and reply admission, then release it before reaping.
    pub(crate) async fn stop_if_idle(&self) -> io::Result<bool> {
        {
            let session = self.inner.lock().await;
            if !session.pending.is_empty() || session.reply_writes != 0 {
                return Ok(false);
            }
            self.stop_requested.send_replace(true);
        }
        self.wait_for_reap().await?;
        Ok(true)
    }
}
