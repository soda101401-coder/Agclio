//! Bounded LSP JSON-RPC over the shared owned Runtime Core stdio transport.
use serde_json::{json, Value};
use std::{collections::HashMap, io, sync::{Arc, atomic::{AtomicBool, AtomicU64, Ordering}}, time::Duration};
use tokio::{io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader}, process::ChildStdin, sync::{Mutex, Notify, oneshot}, time::timeout};

const MAX_FRAME: usize = 8 * 1024 * 1024;
const MAX_HEADER: usize = 8192;
pub(super) struct Rpc {
    writer: Mutex<ChildStdin>,
    pending: std::sync::Mutex<HashMap<u64, oneshot::Sender<Value>>>,
    next: AtomicU64,
    pub alive: AtomicBool,
    pub stop: Notify,
}

impl Rpc {
    pub fn new(writer: ChildStdin) -> Arc<Self> {
        Arc::new(Self { writer: Mutex::new(writer), pending: std::sync::Mutex::new(HashMap::new()),
            next: AtomicU64::new(1), alive: AtomicBool::new(true), stop: Notify::new() })
    }

    pub async fn send(&self, message: Value) -> io::Result<()> {
        if !self.alive.load(Ordering::Acquire) { return Err(io::Error::other("Language server exited")); }
        let body = serde_json::to_vec(&message).map_err(io::Error::other)?;
        if body.len() > MAX_FRAME { return Err(io::Error::other("LSP frame too large")); }
        let mut writer = self.writer.lock().await;
        let result = async {
            writer.write_all(format!("Content-Length: {}\r\n\r\n", body.len()).as_bytes()).await?;
            writer.write_all(&body).await?;
            writer.flush().await
        }.await;
        if result.is_err() { self.stop.notify_one(); }
        result
    }

    pub async fn notify(&self, method: &str, params: Value) -> io::Result<()> {
        self.send(json!({"jsonrpc":"2.0","method":method,"params":params})).await
    }

    pub async fn request(&self, method: &str, params: Value, deadline: Duration) -> io::Result<Value> {
        let id = self.next.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        self.pending.lock().unwrap_or_else(|e|e.into_inner()).insert(id, tx);
        struct Pending<'a>(&'a std::sync::Mutex<HashMap<u64,oneshot::Sender<Value>>>,u64);
        impl Drop for Pending<'_>{fn drop(&mut self){self.0.lock().unwrap_or_else(|e|e.into_inner()).remove(&self.1);}}
        let _entry=Pending(&self.pending,id);
        let result = async {
            self.send(json!({"jsonrpc":"2.0","id":id,"method":method,"params":params})).await?;
            let value = timeout(deadline, rx).await.map_err(|_|io::Error::other("Language server request timed out"))?
                .map_err(|_|io::Error::other("Language server disconnected"))?;
            if let Some(error) = value.get("error") {
                return Err(io::Error::other(error["message"].as_str().unwrap_or("LSP request rejected").to_owned()));
            }
            value.get("result").cloned().ok_or_else(||io::Error::other("LSP response lacks result"))
        }.await;
        if result.is_err() { let _ = self.notify("$/cancelRequest", json!({"id":id})).await; }
        result
    }

    pub async fn disconnected(&self) {
        self.alive.store(false, Ordering::Release);
        self.pending.lock().unwrap_or_else(|e|e.into_inner()).clear();
        self.stop.notify_one();
    }

    pub async fn read(
        self: Arc<Self>, mut reader: BufReader<tokio::process::ChildStdout>, root_uri: String,
        diagnostics: impl Fn(Value) + Send + 'static,
    ) {
        loop {
            let msg = match read_frame(&mut reader).await { Ok(value) => value, Err(_) => break };
            if let Some(method) = msg.get("method").and_then(Value::as_str) {
                if method == "textDocument/publishDiagnostics" {
                    diagnostics(msg["params"].clone());
                } else if let Some(id) = msg.get("id").cloned() {
                    // There is no workspace-edit or arbitrary command authority in this client.
                    let response = match method {
                        "workspace/configuration" => json!({"result":vec![Value::Null; msg["params"]["items"].as_array().map_or(0, |v|v.len())]}),
                        "workspace/workspaceFolders" => json!({"result":[{"uri":root_uri,"name":"workspace"}]}),
                        "window/workDoneProgress/create" | "client/registerCapability" | "client/unregisterCapability" => json!({"result":null}),
                        "workspace/applyEdit" => json!({"result":{"applied":false,"failureReason":"Editor requires an explicit user edit"}}),
                        _ => json!({"error":{"code":-32601,"message":"Client method not supported"}}),
                    };
                    let mut response = response;
                    response["jsonrpc"] = json!("2.0");
                    response["id"] = id;
                    if self.send(response).await.is_err() { break; }
                }
            } else if let Some(id) = msg.get("id").and_then(Value::as_u64) {
                if let Some(tx) = self.pending.lock().unwrap_or_else(|e|e.into_inner()).remove(&id) { let _ = tx.send(msg); }
            }
        }
        self.disconnected().await;
    }
}

pub(super) async fn read_frame<R: tokio::io::AsyncBufRead + Unpin>(reader: &mut R) -> io::Result<Value> {
    let mut length = None;
    let mut header_bytes = 0;
    loop {
        let mut line = Vec::new();
        let remaining = MAX_HEADER - header_bytes;
        if remaining == 0 { return Err(io::Error::other("LSP header too large")); }
        let read = (&mut *reader).take(remaining as u64).read_until(b'\n', &mut line).await?;
        if read == 0 { return Err(io::Error::other("LSP stream closed")); }
        header_bytes += read;
        if line == b"\r\n" || line == b"\n" { break; }
        let text = std::str::from_utf8(&line).map_err(io::Error::other)?;
        if let Some((name, value)) = text.split_once(':') {
            if name.eq_ignore_ascii_case("Content-Length") {
                let size = value.trim().parse::<usize>().map_err(io::Error::other)?;
                if length.replace(size).is_some() { return Err(io::Error::other("Duplicate LSP length")); }
            }
        }
    }
    let length = length.filter(|size| *size > 0 && *size <= MAX_FRAME)
        .ok_or_else(||io::Error::other("Invalid LSP frame length"))?;
    let mut bytes = vec![0; length];
    reader.read_exact(&mut bytes).await?;
    serde_json::from_slice(&bytes).map_err(io::Error::other)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn actual_stdio_server_returns_capability_completion_and_diagnostic() {
        let script=r#"
import json,sys
def send(value):
    body=json.dumps(value,ensure_ascii=False).encode()
    sys.stdout.buffer.write(('Content-Length: %d\r\n\r\n'%len(body)).encode()+body)
    sys.stdout.buffer.flush()
while True:
    line=sys.stdin.buffer.readline()
    if not line: break
    n=int(line.split(b':')[1])
    while sys.stdin.buffer.readline().strip(): pass
    m=json.loads(sys.stdin.buffer.read(n))
    method=m.get('method')
    if method=='initialize':
        send({'jsonrpc':'2.0','id':m['id'],'result':{'capabilities':{'completionProvider':{},'textDocumentSync':2}}})
    elif method=='textDocument/didOpen':
        d=m['params']['textDocument']
        send({'jsonrpc':'2.0','method':'textDocument/publishDiagnostics','params':{'uri':d['uri'],'version':d['version'],'diagnostics':[{'message':'真实诊断'}]}})
    elif method=='textDocument/completion':
        send({'jsonrpc':'2.0','id':m['id'],'result':[{'label':'实际补全'}]})
"#;
        let mut child=tokio::process::Command::new("python3").args(["-u","-c",script])
            .stdin(std::process::Stdio::piped()).stdout(std::process::Stdio::piped())
            .kill_on_drop(true).spawn().expect("Python fixture");
        let rpc=Rpc::new(child.stdin.take().unwrap());
        let (tx,mut rx)=tokio::sync::mpsc::unbounded_channel();
        let reader=tokio::spawn(rpc.clone().read(BufReader::new(child.stdout.take().unwrap()),"file:///work".into(),
            move |value|{let _=tx.send(value);}));
        let initialized=rpc.request("initialize",json!({}),Duration::from_secs(3)).await.unwrap();
        assert_eq!(initialized["capabilities"]["textDocumentSync"],2);
        rpc.notify("textDocument/didOpen",json!({"textDocument":{"uri":"file:///work/a.rs","version":7}})).await.unwrap();
        let diagnostic=timeout(Duration::from_secs(3),rx.recv()).await.unwrap().unwrap();
        assert_eq!(diagnostic["version"],7);
        let result=rpc.request("textDocument/completion",json!({}),Duration::from_secs(3)).await.unwrap();
        assert_eq!(result[0]["label"],"实际补全");
        child.kill().await.unwrap();reader.await.unwrap();
        assert!(!rpc.alive.load(Ordering::Acquire));
    }
}
