//! Encode replay frames outside the stream mutex without copying their payload tree.
use serde::Serialize;
use serde_json::Value;
use std::sync::Arc;

pub(super) enum SocketFrame {
    Control(Value),
    Replay { seq: u64, data: Arc<Value> },
}

impl SocketFrame {
    pub(super) fn encode(self) -> serde_json::Result<String> {
        #[derive(Serialize)]
        struct BridgeLine<'a> {
            data: &'a Value,
            seq: u64,
            #[serde(rename = "type")]
            kind: &'static str,
        }

        match self {
            Self::Control(frame) => serde_json::to_string(&frame),
            Self::Replay { seq, data } => serde_json::to_string(&BridgeLine {
                data: data.as_ref(),
                seq,
                kind: "bridge_line",
            }),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn replay_subscribers_share_payload_and_preserve_wire_frame() {
        let data = Arc::new(json!({
            "type": "result",
            "result": "你好\n\"diff\"\u{001b}[0m",
            "_agclioTeamReceipt": {"turnId": "one", "status": "COMPLETED"},
            "nested": [null, {"boolean": true, "number": -7.5}]
        }));
        let seq = u64::MAX - 1;
        let frame = || SocketFrame::Replay { seq, data: Arc::clone(&data) };
        let a = frame();
        let b = frame();
        assert_eq!(Arc::strong_count(&data), 3);
        let expected = json!({"type":"bridge_line","seq":seq,"data":data.as_ref()}).to_string();
        assert_eq!(a.encode().unwrap(), expected);
        assert_eq!(Arc::strong_count(&data), 2);
        assert_eq!(b.encode().unwrap(), expected);
        assert_eq!(Arc::strong_count(&data), 1);
    }

    #[test]
    fn control_frames_are_unchanged() {
        for frame in [
            json!({"type":"bridge_error","error":"Claude replay gap; reload native history"}),
            json!({"type":"bridge_state","event":"exited","state":{"live":false},"exit_code":0,"error":""}),
        ] {
            let expected = frame.to_string();
            assert_eq!(SocketFrame::Control(frame).encode().unwrap(), expected);
        }
    }
}
