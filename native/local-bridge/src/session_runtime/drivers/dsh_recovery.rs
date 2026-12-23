//! Edit and regenerate through DSH's real fork boundary; the source turn is never edited in place.

use super::*;

impl DshDriver {
    pub(super) async fn recover_message(
        &self, ctx: &DriverContext, key: &SessionKey, message_id: &str, resend: bool,
    ) -> Result<Value, DriverError> {
        let (sequence, text) = self.store.inspect_snapshot(key, |snapshot| {
            let index = snapshot.messages.iter().position(|message| message.id == message_id)?;
            let target = &snapshot.messages[index];
            let user = if target.role == "user" {
                target
            } else if resend {
                snapshot.messages[..index].iter().rev().find(|message| message.role == "user")?
            } else { return None; };
            let seq = user.meta["seq"].as_i64().filter(|seq| *seq >= 0)?;
            Some((seq, user.text.clone()))
        }).flatten().ok_or_else(|| DriverError::conflict("Refresh the DSH transcript before recovering this message"))?;
        if resend && text.trim().is_empty() {
            return Err(DriverError::bad_request("The original DSH text is empty"));
        }
        let branch = self.fork_session(ctx, key, json!({ "atSeq": sequence.saturating_sub(1).max(0) })).await?;
        if resend {
            self.send_turn(ctx, &branch.key, json!(text), Vec::new(), json!({}), None).await?;
            Ok(json!({ "conversationId": branch.key.conversation_id }))
        } else {
            Ok(json!({ "conversationId": branch.key.conversation_id, "text": text }))
        }
    }
}
