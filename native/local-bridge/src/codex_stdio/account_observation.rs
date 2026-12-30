//! Native reader account observation boundary, shared by RPC receipts and rate notifications.
use super::*;

impl Session {
    pub(super) fn observe_account_reply(&mut self, method: &str, value: &mut Value) {
        if value.get("result").is_none() || value.get("error").is_some() { return; }
        if method == "account/logout" ||
            (method == "account/login/start" && value["result"]["type"] == "apiKey") {
            self.account_epoch = self.account_epoch.saturating_add(1);
        }
        if matches!(method, "account/read" | "account/rateLimits/read" | "account/logout" | "thread/start" | "thread/read" | "thread/resume" | "thread/turns/list")
            || method == "account/login/start" && value["result"]["type"] == "apiKey" {
            value["_agclio_account_epoch"] = json!(self.account_epoch);
        }
    }

    pub(super) fn observe_account_event(&mut self, method: &str, params: &Value, frame: &mut Value) {
        if (method == "account/updated" && params["reason"] != "workspace_routing_ready")
            || (method == "account/login/completed" && params["success"] == true) {
            self.account_epoch = self.account_epoch.saturating_add(1);
        }
        if matches!(method, "account/rateLimits/updated" | "account/updated" | "account/login/completed") {
            frame["accountEpoch"] = json!(self.account_epoch);
        }
    }
}

impl Codex {
    pub(crate) async fn account_epoch(&self) -> u64 {
        self.inner.lock().await.account_epoch
    }
}

pub(super) fn rpc_receipt(reply: &Value) -> Value {
    let mut receipt = json!({"success":true,"result":reply["result"],"event_next_seq":reply["_agclio_event_next_seq"]});
    if let Some(epoch) = reply.get("_agclio_account_epoch") {
        receipt["account_epoch"] = epoch.clone();
    }
    receipt
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn account_epoch_is_stamped_at_native_read_not_event_consumption() {
        let mut session = Session::default();
        let mut account = json!({"result":{"account":{"type":"chatgpt"}}});
        session.observe_account_reply("account/read", &mut account);
        let mut first = json!({});
        session.observe_account_event("account/rateLimits/updated", &json!({}), &mut first);
        assert_eq!(rpc_receipt(&account)["account_epoch"], first["accountEpoch"]);
        session.observe_account_event("account/updated", &json!({"reason":"workspace_routing_ready"}), &mut json!({}));
        assert_eq!(session.account_epoch, 0);
        session.observe_account_event("account/updated", &json!({}), &mut json!({}));
        let mut next = json!({});
        session.observe_account_event("account/rateLimits/updated", &json!({}), &mut next);
        assert_ne!(rpc_receipt(&account)["account_epoch"], next["accountEpoch"]);
        let mut history = json!({"result":{"thread":{"id":"thread","turns":[]}}});
        session.observe_account_reply("thread/resume", &mut history);
        session.observe_account_reply("account/logout", &mut json!({"result":{}}));
        let mut page = json!({"result":{"data":[],"nextCursor":null}});
        session.observe_account_reply("thread/turns/list", &mut page);
        assert_eq!(rpc_receipt(&history)["account_epoch"], 1);
        assert_eq!(rpc_receipt(&page)["account_epoch"], 2);
        assert_eq!(session.account_epoch, 2);
    }
}
