//! Native AGY pending-message projection and exact single-entry queue actions.

use super::*;
use base64::{Engine as _, engine::general_purpose::STANDARD};
use std::collections::BTreeMap;

const WHEN_IDLE: &str = "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE";
const NEXT: &str = "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION";

/// AgentMessage.step_payload is protobuf Step, even on the JSON gRPC facade.
/// Decode only the user-input portion of the pinned native schema; an input
/// whose send fields cannot be represented stays visible and deletable.
enum Wire<'a> { Var(u64), Bytes(&'a [u8]), Float(u32), Double(u64) }

fn varint(bytes: &[u8], cursor: &mut usize) -> Option<u64> {
    let mut value = 0;
    for shift in (0..=63).step_by(7) {
        let byte = *bytes.get(*cursor)?;
        *cursor += 1;
        if shift == 63 && byte > 1 { return None; }
        value |= u64::from(byte & 127) << shift;
        if byte < 128 { return Some(value); }
    }
    None
}

fn take_wire<'a>(bytes: &'a [u8], cursor: &mut usize, size: usize) -> Option<&'a [u8]> {
    let end = cursor.checked_add(size)?;
    let part = bytes.get(*cursor..end)?;
    *cursor = end;
    Some(part)
}

fn wire_fields(bytes: &[u8]) -> impl Iterator<Item = Option<(u64, Wire<'_>)>> {
    let mut cursor = 0;
    std::iter::from_fn(move || {
        if cursor >= bytes.len() { return None; }
        let item = (|| {
            let tag = varint(bytes, &mut cursor)?;
            if tag >> 3 == 0 { return None; }
            let value = match tag & 7 {
                0 => Wire::Var(varint(bytes, &mut cursor)?),
                1 => Wire::Double(u64::from_le_bytes(take_wire(bytes, &mut cursor, 8)?.try_into().ok()?)),
                2 => {
                    let length = usize::try_from(varint(bytes, &mut cursor)?).ok()?;
                    Wire::Bytes(take_wire(bytes, &mut cursor, length)?)
                }
                5 => Wire::Float(u32::from_le_bytes(take_wire(bytes, &mut cursor, 4)?.try_into().ok()?)),
                _ => return None,
            };
            Some((tag >> 3, value))
        })();
        if item.is_none() { cursor = bytes.len(); }
        Some(item)
    })
}

fn text(value: Wire<'_>) -> Option<&str> {
    if let Wire::Bytes(bytes) = value { std::str::from_utf8(bytes).ok() } else { None }
}

fn submessage(value: Wire<'_>) -> Option<impl Iterator<Item = Option<(u64, Wire<'_>)>>> {
    if let Wire::Bytes(bytes) = value { Some(wire_fields(bytes)) } else { None }
}

fn image(value: Wire<'_>) -> Option<Value> {
    let fields = submessage(value)?;
    let mut image = Map::new();
    for field in fields {
        let (tag, value) = field?;
        let key = match tag { 1 => "base64Data", 2 => "mimeType", 3 => "caption", 4 => "uri", _ => return None };
        image.insert(key.to_owned(), json!(text(value)?));
    }
    Some(Value::Object(image))
}

fn media(value: Wire<'_>) -> Option<Value> {
    let fields = submessage(value)?;
    let mut media = Map::new();
    for field in fields {
        let (tag, value) = field?;
        let (key, value) = match (tag, value) {
            (1, v) => ("mimeType", json!(text(v)?)),
            (2, Wire::Bytes(v)) => ("inlineData", json!(STANDARD.encode(v))),
            (3, v) => {
                let mut blob = None;
                for field in submessage(v)? {
                    let (tag, value) = field?;
                    if tag != 1 { return None; }
                    blob = Some(text(value)?);
                }
                ("blobref", json!({"blobId":blob?}))
            }
            (4, v) => ("description", json!(text(v)?)),
            (5, v) => ("uri", json!(text(v)?)),
            (6, Wire::Bytes(v)) => ("thumbnail", json!(STANDARD.encode(v))),
            (7, Wire::Float(v)) => ("durationSeconds", json!(f32::from_bits(v))),
            (8, v) => ("mediaId", json!(text(v)?)),
            (9, v) => ("displayName", json!(text(v)?)),
            (11, Wire::Var(v)) => ("startPage", json!(v as i32)),
            (12, Wire::Var(v)) => ("endPage", json!(v as i32)),
            (13, Wire::Var(v)) => ("startTimeMs", json!(v as i64)),
            (14, Wire::Var(v)) => ("endTimeMs", json!(v as i64)),
            (15, Wire::Double(v)) => ("fps", json!(f64::from_bits(v))),
            (16, Wire::Var(v)) => ("mediaResolution", json!(v as i32)),
            (18, Wire::Bytes(v)) => ("encodedPreprocessedInput", json!(STANDARD.encode(v))),
            (20, Wire::Var(v)) => ("sheetIndex", json!(v as i32)),
            (21, v) => ("visibleCells", json!(text(v)?)),
            // Do not send a lossy copy of native specialized attachment data.
            _ => return None,
        };
        media.insert(key.to_owned(), value);
    }
    Some(Value::Object(media))
}

#[derive(Default)]
struct ReplayInput {
    items: Vec<Value>,
    images: Vec<Value>,
    media: Vec<Value>,
    tags: Vec<String>,
    client_id: String,
}

fn replay_input(payload: Option<&str>) -> Option<ReplayInput> {
    let bytes = STANDARD.decode(payload?).ok()?;
    let mut input = None;
    for field in wire_fields(&bytes) {
        let (tag, value) = field?;
        if tag == 19 { input = Some(value); }
    }
    let mut replay = ReplayInput::default();
    let mut legacy_text = "";
    for field in submessage(input?)? {
        let (tag, value) = field?;
        match tag {
            1 | 2 if legacy_text.is_empty() => legacy_text = text(value)?,
            1 | 2 => {},
            3 => {
                let fields = submessage(value)?;
                let mut item = Map::new();
                for field in fields {
                    let (tag, value) = field?;
                    if tag != 1 { return None; } // Native context-scope item is not plain text.
                    item.insert("text".to_owned(), json!(text(value)?));
                }
                replay.items.push(Value::Object(item));
            }
            5 => replay.images.push(image(value)?),
            9 => replay.media.push(media(value)?),
            16 => replay.tags.push(text(value)?.to_owned()),
            19 => replay.client_id = text(value)?.to_owned(),
            // Native delivery/identity/config metadata is not user input. The
            // current session supplies it when the queued input is accelerated.
            4 | 6 | 8 | 12 | 13 | 17 | 18 => {},
            // Do not silently discard unknown user parts, file comments, etc.
            _ => return None,
        }
    }
    if replay.items.is_empty() && !legacy_text.is_empty() {
        replay.items.push(json!({"text":legacy_text}));
    }
    if replay.client_id.is_empty() {
        replay.client_id = replay.tags.iter().find_map(|tag| tag.strip_prefix("client_msg:"))
            .unwrap_or("").to_owned();
    }
    if replay.client_id.trim().is_empty() || (replay.items.is_empty() && replay.images.is_empty() && replay.media.is_empty()) {
        return None;
    }
    Some(replay)
}

pub(super) fn project_queued_messages(
    store: &SessionStore, key: &SessionKey, pending: &Value, patch: &mut Map<String, Value>,
) {
    // Protobuf JSON may omit zero and empty arrays. A present update with no
    // totalLength means an empty native queue, not missing data.
    let total = match pending.get("totalLength") {
        Some(raw) => match raw.as_u64() { Some(n) => n, None => return },
        None => 0,
    };
    let indices = pending["indices"].as_array().map(Vec::as_slice).unwrap_or_default();
    let messages = pending["pendingAgentMessages"].as_array().map(Vec::as_slice).unwrap_or_default();
    if indices.len() != messages.len() || indices.iter().any(|idx| idx.as_u64().is_none_or(|i| i >= total)) {
        return;
    }
    let Some((mut rows, mut known_slots, epoch)) = store.inspect_snapshot(key, |snapshot| {
        let current = snapshot.native_ext["agyQueueObservedEpoch"].as_u64() == Some(snapshot.bridge_epoch);
        let rows = snapshot.native_ext["agyQueuedSlots"].as_array()
            .filter(|_| current).into_iter().flatten().filter_map(|row| Some((row["slot"].as_u64()?, row.clone())))
            .filter(|(index, _)| *index < total).collect::<BTreeMap<_,_>>();
        let known = snapshot.native_ext["agyQueueKnownSlots"].as_array().filter(|_|current).into_iter().flatten().filter_map(Value::as_u64).filter(|idx|*idx<total).collect::<std::collections::BTreeSet<_>>();
        (rows, known, snapshot.bridge_epoch)
    }) else { return; };
    for (index, message) in indices.iter().zip(messages) {
        let index = index.as_u64().expect("indices validated");
        known_slots.insert(index);
        let id = message["id"].as_str().filter(|id| !id.is_empty());
        let recipient = message["recipient"].as_str().filter(|id| !id.is_empty());
        if message["hideFromUser"] == true || id.is_none() || recipient.is_some_and(|r| r != key.conversation_id) {
            rows.remove(&index);
            continue;
        }
        let replay = replay_input(message["stepPayload"].as_str());
        let text = replay.as_ref().map(|input| input.items.iter().filter_map(|item| item["text"].as_str())
            .filter(|v| !v.is_empty()).collect::<Vec<_>>().join("\n"))
            .filter(|v| !v.is_empty()).unwrap_or_else(|| message["content"].as_str().unwrap_or("").to_owned());
        let strategy = match (message["deliveryStrategy"].as_str(), message["deliveryStrategy"].as_u64()) {
            (Some(WHEN_IDLE), _) | (_,Some(2)) => WHEN_IDLE,
            (Some(NEXT), _) | (_,Some(1)) => NEXT,
            _ => "MESSAGE_DELIVERY_STRATEGY_UNSPECIFIED",
        };
        rows.insert(index,json!({
            "slot":index,"id":id,"clientMessageId":replay.as_ref().map(|input|input.client_id.as_str()),"text":text,"delivery":strategy,"stepPayload":message["stepPayload"],
            "attachmentCount":replay.as_ref().map_or(0, |input| input.images.len()+input.media.len()),
            "canDelete":true,"canSendNow":strategy == WHEN_IDLE && replay.is_some()
        }));
    }
    patch.insert("agyQueuedSlots".to_owned(),Value::Array(rows.into_values().collect()));
    patch.insert("agyQueueObservedEpoch".to_owned(), json!(epoch));
    patch.insert("agyQueueComplete".to_owned(),json!(known_slots.len() as u64==total));
    patch.insert("agyQueueKnownSlots".to_owned(),json!(known_slots));
}

/// Absence cannot be inferred from an incomplete/sparse/undecodable queue or from
/// the previous turn's idle. Require a pending update on this same native frame.
pub(super) fn observed_unqueued(snapshot:&SessionSnapshot,update:&Value,turn:&str)->bool{
    let Some(pending)=update["pendingAgentMessagesUpdate"].as_object()else{return false};
    // Proto3 legitimately omits scalar zero, but an empty partial frame is
    // indistinguishable here; absence for a terminal receipt needs explicit count.
    let Some(total)=pending.get("totalLength").and_then(Value::as_u64)else{return false};
    let indices=pending.get("indices").and_then(Value::as_array).map(Vec::as_slice).unwrap_or_default();
    let messages=pending.get("pendingAgentMessages").and_then(Value::as_array).map(Vec::as_slice).unwrap_or_default();
    if indices.len() as u64!=total||messages.len() as u64!=total||
        indices.iter().any(|i|i.as_u64().is_none_or(|n|n>=total))||
        indices.iter().filter_map(Value::as_u64).collect::<std::collections::BTreeSet<_>>().len()!=indices.len(){return false;}
    let Some(rows)=snapshot.native_ext["agyQueuedSlots"].as_array()else{return false};
    snapshot.native_ext["agyQueueObservedEpoch"].as_u64()==Some(snapshot.bridge_epoch)
        &&snapshot.native_ext["agyQueueComplete"]==true&&rows.len() as u64==total
        &&rows.iter().all(|row|row["clientMessageId"].as_str().is_some_and(|id|!id.is_empty()&&id!=turn))
}

pub(super) fn terminal_receipt_patch(snapshot:&SessionSnapshot,update:&Value,receipt:Value,turn:&str,runtime:&str,generation_text:&str)->Map<String,Value>{
    let receipt_is_new=snapshot.native_ext["teamTurnReceipt"]["turnId"].as_str()!=Some(turn)
        ||snapshot.native_ext["teamTurnReceipt"]["runtimeId"].as_str()!=Some(runtime)
        ||snapshot.native_ext["teamTurnReceipt"]["generation"].as_str()!=Some(generation_text);
    let mut patch=Map::new();
    if receipt_is_new{patch.insert("teamTurnReceipt".into(),receipt.clone());}
    // NEXT_INVOCATION can remain pending across idle. Only the same fully-idle native
    // observation, an exact terminal client ID and complete identified pending rows prove absence.
    if observed_unqueued(snapshot,update,turn){
        let marker=json!({"turnId":turn,"runtimeId":runtime,"generation":generation_text});
        if snapshot.native_ext["agySupplementTerminalUnqueued"]!=marker{
            patch.insert("agySupplementTerminalUnqueued".into(),marker);
        }
    }
    patch
}

struct QueuedOperation<'a> { driver: &'a AgyDriver, key: &'a SessionKey, id: &'a str }
impl Drop for QueuedOperation<'_> {
    fn drop(&mut self) {
        if let Some(config) = self.driver.session_configs.lock().unwrap_or_else(|e| e.into_inner()).get_mut(self.key) {
            config.queued_operations.remove(self.id);
        }
    }
}

impl AgyDriver {
    pub(super) async fn mutate_queued_message(
        &self, ctx: &DriverContext, key: &SessionKey, target: &AgyHubTarget, params: &Value, promote: bool,
    ) -> Result<Value, DriverError> {
        let id = params["messageId"].as_str().filter(|id| !id.is_empty())
            .ok_or_else(|| DriverError::bad_request("Missing AGY queue message ID"))?;
        let saved = self.saved_session_config(key);
        {
            let mut configs = self.session_configs.lock().unwrap_or_else(|e| e.into_inner());
            if !configs.entry(key.clone()).or_insert(saved).queued_operations.insert(id.to_owned()) {
                return Err(DriverError::conflict("A native operation is already pending for this AGY queue entry"));
            }
        }
        let _operation = QueuedOperation { driver:self,key,id };
        let (entry, attempted) = self.store.inspect_snapshot(key, |snapshot| {
            if snapshot.native_ext["agyQueueObservedEpoch"].as_u64() != Some(snapshot.bridge_epoch) { return None; }
            let mut rows = snapshot.native_ext["agyQueuedSlots"].as_array()?.iter().filter(|row| row["id"].as_str() == Some(id));
            let entry = rows.next()?.clone();
            if rows.next().is_some() { return None; }
            Some((entry,snapshot.native_ext["agyQueueAttempts"].get(id).is_some()))
        }).flatten().ok_or_else(|| DriverError::conflict("AGY queue entry is no longer present"))?;
        let delete_body = json!({"messageId":id,"recipient":key.conversation_id});
        if !promote {
            self.rpc(target,"DeleteAgentMessage",&delete_body,DEFAULT_RPC_TIMEOUT).await?;
            self.ensure_state_stream(ctx,key,target);
            return Ok(json!({"deleteAccepted":true,"messageId":id}));
        }

        if attempted || entry["delivery"] != WHEN_IDLE {
            return Err(DriverError::conflict("AGY already submitted, or cannot accelerate, this queue entry"));
        }
        let input = replay_input(entry["stepPayload"].as_str())
            .ok_or_else(|| DriverError::conflict("AGY did not retain all original queue parts; the entry was left unchanged"))?;
        // Prevent a second send even across reconnect or an uncertain HTTP
        // outcome. The native queue stream, not this command, removes the row.
        self.store.apply_delta(key,SessionDelta::NativeExtPatched {
            patch:json!({"agyQueueAttempts":{(id):true}}),
        });
        let config = self.session_config(key);
        let (_, mut body) = build_send_message_request(&key.conversation_id,&json!(""),&[],&json!({
            "clientMessageId":input.client_id,"tags":input.tags,"steer":true
        }),&config,None);
        body["items"] = json!(input.items);
        if !input.images.is_empty() { body["images"] = json!(input.images); }
        if !input.media.is_empty() { body["media"] = json!(input.media); }
        if self.rpc(target,"SendUserCascadeMessage",&body,DEFAULT_RPC_TIMEOUT).await.is_err() {
            return Ok(json!({"sendAccepted":null,"deleteAccepted":false,
                "notice":"AGY could not confirm the new send. The original queue entry was not deleted; check the native conversation before sending again."}));
        }
        // The single-message native send is not atomic with deletion. Never
        // call SendAllQueuedMessages for a single-row action.
        let present = self.store.inspect_snapshot(key, |snapshot| snapshot.native_ext["agyQueuedSlots"]
            .as_array().is_some_and(|rows| rows.iter().any(|row| row["id"].as_str() == Some(id)))) == Some(true);
        let deletion = if present { self.rpc(target,"DeleteAgentMessage",&delete_body,DEFAULT_RPC_TIMEOUT).await.is_ok() } else { true };
        self.ensure_state_stream(ctx,key,target);
        Ok(if deletion { json!({"sendAccepted":true,"deleteAccepted":true}) } else {
            json!({"sendAccepted":true,"deleteAccepted":false,
                "notice":"AGY accepted the new send, but removing the original queue entry was not confirmed. Do not send it again."})
        })
    }
}
