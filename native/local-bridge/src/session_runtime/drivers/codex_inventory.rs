//! Native relationship and background-terminal transactions; no process launching.
use super::*;

pub(super) const CHILDREN: &str = "thread/children/inventory";
pub(super) const TERMINALS: &str = "thread/backgroundTerminals/inventory";
pub(super) const TERMINATE: &str = "thread/backgroundTerminals/terminateReviewed";
pub(super) const CLEAN: &str = "thread/backgroundTerminals/clean";

fn page(result: &Value) -> Result<(&Vec<Value>, Option<&str>), DriverError> {
    let rows = result["data"]
        .as_array()
        .filter(|r| r.len() <= 100)
        .ok_or_else(|| DriverError::internal("Invalid Codex inventory page"))?;
    let cursor = match &result["nextCursor"] {
        Value::Null => None,
        Value::String(s) if s.is_empty() || s == "null" => None,
        Value::String(s) => Some(s.as_str()),
        _ => return Err(DriverError::internal("Invalid Codex inventory cursor")),
    };
    Ok((rows, cursor))
}

pub(super) fn parent_id(thread: &Value) -> Option<&str> {
    let source = &thread["source"]["subAgent"];
    let spawn = source
        .get("threadSpawn")
        .or_else(|| source.get("thread_spawn"));
    thread["parentThreadId"]
        .as_str()
        .or_else(|| {
            spawn.and_then(|s| {
                s["parentThreadId"]
                    .as_str()
                    .or_else(|| s["parent_thread_id"].as_str())
            })
        })
        .filter(|id| !id.is_empty() && *id != "null" && Some(*id) != thread["id"].as_str())
}

fn status(thread: &Value) -> &str {
    let status = &thread["status"];
    match status["type"].as_str() {
        Some("active") => {
            let flags = status["activeFlags"].as_array();
            if flags.is_some_and(|f| f.iter().any(|v| v == "waitingOnApproval")) {
                "waitingOnApproval"
            } else if flags.is_some_and(|f| f.iter().any(|v| v == "waitingOnUserInput")) {
                "waitingOnUserInput"
            } else {
                "active"
            }
        }
        Some(s) => s,
        None => "unknown",
    }
}

#[derive(Default)]
struct OrderedRows {
    rows: Vec<Value>,
    positions: std::collections::HashMap<String, usize>,
}
impl OrderedRows {
    fn insert(&mut self, id: &str, row: Value) {
        if let Some(position) = self.positions.get(id) {
            self.rows[*position] = row;
        } else {
            self.positions.insert(id.to_owned(), self.rows.len());
            self.rows.push(row);
        }
    }
}

impl CodexDriver {
    async fn terminal_inventory(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
    ) -> Result<Vec<Value>, DriverError> {
        let mut values = OrderedRows::default();
        let mut seen = std::collections::HashSet::new();
        let mut cursor = None;
        for _ in 0..10 {
            let mut params = json!({"threadId":key.conversation_id,"limit":100});
            if let Some(c) = cursor.as_ref() {
                params["cursor"] = json!(c);
            }
            let reply = self
                .rpc(
                    ctx,
                    "thread/backgroundTerminals/list",
                    params,
                    Duration::from_secs(30),
                )
                .await?;
            let (rows, next) = page(extract_rpc_result(&reply)?)?;
            for row in rows {
                if let (Some(process), Some(_)) =
                    (row["processId"].as_str(), row["itemId"].as_str())
                {
                    values.insert(process, row.clone());
                }
            }
            match next {
                None => return Ok(values.rows),
                Some(c) if seen.insert(c.to_owned()) => cursor = Some(c.to_owned()),
                _ => return Err(DriverError::internal("Repeated background terminal cursor")),
            }
        }
        Err(DriverError::internal(
            "Background terminal discovery exceeded 10 pages",
        ))
    }

    pub(super) async fn native_inventory(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        action: &str,
        params: &Value,
    ) -> Result<Value, DriverError> {
        // Read-only discovery on the exact live generation. Mutations require the established session owner.
        let ctx = if action == CHILDREN {
            self.history_read_context(ctx, key)?
        } else {
            self.session_context(ctx, key, false)?
        };
        match action {
            CHILDREN => {
                let mut children = OrderedRows::default();
                let mut truncated = false;
                let mut filter = true;
                for archived in [false, true] {
                    let mut cursor: Option<String> = None;
                    let mut seen = std::collections::HashSet::new();
                    for n in 0..10 {
                        let mut wire = json!({"limit":100,"archived":archived,"sourceKinds":["subAgentThreadSpawn"],"modelProviders":[]});
                        if let Some(c) = cursor.as_ref() {
                            wire["cursor"] = json!(c);
                        }
                        if filter {
                            wire["parentThreadId"] = json!(key.conversation_id);
                        }
                        let mut reply = self
                            .rpc(&ctx, "thread/list", wire.clone(), Duration::from_secs(10))
                            .await?;
                        // Only retry a read when the actual older server rejects the optional filter.
                        if filter
                            && cursor.is_none()
                            && reply["success"] == false
                            && reply["code"] == -32602
                        {
                            filter = false;
                            wire.as_object_mut().unwrap().remove("parentThreadId");
                            reply = self
                                .rpc(&ctx, "thread/list", wire, Duration::from_secs(10))
                                .await?;
                        }
                        let (rows, next) = page(extract_rpc_result(&reply)?)?;
                        for row in rows {
                            if parent_id(row) != Some(key.conversation_id.as_str()) {
                                continue;
                            }
                            let Some(id) = row["id"].as_str().filter(|s| !s.is_empty()) else {
                                continue;
                            };
                            let child = SessionKey::validated(&key.profile, ProviderId::Codex, id)
                                .map_err(DriverError::bad_request)?;
                            if child.conversation_id != id {
                                continue;
                            }
                            self.history_read_context(&ctx, &child)?;
                            let title = row["name"]
                                .as_str()
                                .filter(|s| !s.is_empty())
                                .or_else(|| row["preview"].as_str().filter(|s| !s.is_empty()))
                                .unwrap_or(id);
                            children.insert(
                                id,
                                json!({"id":id,"title":title,"role":row["agentRole"],"model":row["model"],"status":status(row),"archived":archived}),
                            );
                        }
                        match next {
                            None => break,
                            Some(c) if seen.insert(c.to_owned()) => cursor = Some(c.to_owned()),
                            _ => return Err(DriverError::internal("Repeated child thread cursor")),
                        }
                        if n == 9 {
                            truncated = true;
                        }
                    }
                }
                Ok(json!({"key":key,"children":children.rows,"truncated":truncated}))
            }
            TERMINALS => Ok(json!({"key":key,"data":self.terminal_inventory(&ctx,key).await?})),
            TERMINATE => {
                let process = params["processId"]
                    .as_str()
                    .ok_or_else(|| DriverError::bad_request("Missing process ID"))?;
                let item = params["itemId"]
                    .as_str()
                    .ok_or_else(|| DriverError::bad_request("Missing item ID"))?;
                let command = params["command"]
                    .as_str()
                    .ok_or_else(|| DriverError::bad_request("Missing reviewed command"))?;
                let rows = self.terminal_inventory(&ctx, key).await?;
                if !rows.iter().any(|r| {
                    r["processId"] == process
                        && r["itemId"] == item
                        && r["command"].as_str().unwrap_or("") == command
                }) {
                    return Err(DriverError::conflict(
                        "Background terminal changed or ended",
                    ));
                }
                let reply = self
                    .rpc(
                        &ctx,
                        "thread/backgroundTerminals/terminate",
                        json!({"threadId":key.conversation_id,"processId":process}),
                        Duration::from_secs(30),
                    )
                    .await?;
                let terminated = extract_rpc_result(&reply)?["terminated"]
                    .as_bool()
                    .ok_or_else(|| DriverError::internal("Invalid termination response"))?;
                Ok(json!({"key":key,"terminated":terminated}))
            }
            CLEAN => {
                let reply = self
                    .rpc(
                        &ctx,
                        "thread/backgroundTerminals/clean",
                        json!({"threadId":key.conversation_id}),
                        Duration::from_secs(30),
                    )
                    .await?;
                extract_rpc_result(&reply)?;
                Ok(json!({"key":key}))
            }
            _ => unreachable!(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parent_and_cursor_use_native_relationship() {
        assert_eq!(
            parent_id(
                &json!({"id":"child","source":{"subAgent":{"thread_spawn":{"parent_thread_id":"parent"}}}})
            ),
            Some("parent")
        );
        assert_eq!(
            parent_id(&json!({"id":"child","parentThreadId":"child"})),
            None
        );
        assert_eq!(
            status(&json!({"status":{"type":"active","activeFlags":["waitingOnApproval"]}})),
            "waitingOnApproval"
        );
        assert!(page(&json!({"data":[],"nextCursor":123})).is_err());
        assert_eq!(
            page(&json!({"data":[],"nextCursor":"next"})).unwrap().1,
            Some("next")
        );
    }
}
