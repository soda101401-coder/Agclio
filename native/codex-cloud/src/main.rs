//! Private stdio adapter around OpenAI's native Cloud client. Not a local Codex app-server.
use codex_cloud_client as cloud;
use codex_http_client::{HttpClientFactory, OutboundProxyPolicy};
use futures::StreamExt;
use serde::Deserialize;
use serde_json::{Value, json};
use std::io::{self, Read, Write};

const ORIGIN: &str = "https://codex-cloud-backend.chatgpt.com";
const MAX_INPUT: u64 = 1024 * 1024;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Request {
    credentials: Option<Login>,
    expected_account_id: Option<String>,
    operation: Operation,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Login {
    bearer_token: String,
    account_id: String,
}
#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
enum Operation {
    Health,
    Environments,
    Catalog,
    Models { cursor: Option<String> },
    Threads { cursor: Option<String>, #[serde(default)] archived: bool },
    Start { environment_id: Option<String>, model: Option<String> },
    Activate { thread_id: String },
    Turns { thread_id: String, cursor: Option<String> },
    Items { thread_id: String, turn_id: Option<String>, cursor: Option<String> },
    Send { thread_id: String, message_id: String, text: String, model: Option<String>, effort: Option<String> },
    Interrupt { thread_id: String, turn_id: String },
    Attach { thread_id: String },
}

fn emit(value: Value) -> io::Result<()> {
    let mut stdout = io::stdout().lock();
    serde_json::to_writer(&mut stdout, &value).map_err(io::Error::other)?;
    stdout.write_all(b"\n")?;
    stdout.flush()
}

struct Failure(&'static str);
type Result<T> = std::result::Result<T, Failure>;
fn read_error(_: cloud::Error) -> Failure { Failure("cloud_request_failed") }
fn mutation_error(error: cloud::MutationError) -> Failure {
    match error {
        cloud::MutationError::InvalidRequest => Failure("invalid_request"),
        cloud::MutationError::OutcomeUnknown(_) => Failure("outcome_unknown_reconcile_before_retry"),
    }
}
fn output_error(_: io::Error) -> Failure { Failure("output_closed") }
fn validate_id(id: &str) -> Result<()> {
    if id.trim().is_empty() || id.len() > 512 {
        Err(Failure("invalid_identifier"))
    } else { Ok(()) }
}
fn page(cursor: Option<String>) -> cloud::HistoryQuery {
    cloud::HistoryQuery { cursor, limit: Some(50), ..Default::default() }
}
fn turn(t: &cloud::TurnSummary) -> Value {
    use cloud::TurnStatus::*;
    let status = match t.status {
        Completed => "completed", Interrupted => "interrupted", Failed => "failed",
        InProgress => "in_progress", Unknown(_) => "unknown",
    };
    json!({"id":t.id, "status":status, "started_at":t.started_at,
        "completed_at":t.completed_at, "duration_ms":t.duration_ms,
        "error":t.error.as_ref().map(|e| json!({"message":e.message,"additional_details":e.additional_details}))})
}
fn file_update(f: &cloud::FileUpdate) -> Value {
    let (kind, move_path) = match &f.kind {
        cloud::PatchKind::Add => ("add", None),
        cloud::PatchKind::Delete => ("delete", None),
        cloud::PatchKind::Update {move_path} => ("update", move_path.as_deref()),
        cloud::PatchKind::Unknown => ("unknown", None),
    };
    json!({"path": f.path,"diff":f.diff,"kind":kind,"move_path":move_path})
}
fn item(i: &cloud::ItemSummary) -> Value {
    use cloud::ItemSummary::*;
    match i {
        UserMessage{id,client_id,content} => json!({"type":"user_message","id":id,"client_id":client_id,
            "content":content.iter().map(|x| match x {
                cloud::UserMessageInput::Text{text,..} => json!({"type":"text","text":text}),
                cloud::UserMessageInput::Image{..} => json!({"type":"image_reference"}),
                cloud::UserMessageInput::Mention{name,path} => json!({"type":"mention","name":name,"path":path}),
            }).collect::<Vec<_>>()}),
        AgentMessage{id,text,phase,questions} => json!({"type":"agent_message","id":id,"text":text,
            "phase":phase.map(|p| match p {cloud::AgentMessagePhase::Commentary=>"commentary",cloud::AgentMessagePhase::FinalAnswer=>"final",cloud::AgentMessagePhase::PartialAnswer=>"partial"}),
            "questions":questions.as_ref().map(|qs|qs.iter().map(|q|json!({"title":q.title,"options":q.options})).collect::<Vec<_>>())}),
        Reasoning{id,summary,content} => json!({"type":"reasoning","id":id,"summary":summary,"content":content}),
        CommandExecution(c) => json!({"type":"command_execution","id":c.id,"command":c.command,
            "cwd":c.cwd,"output":c.aggregated_output,"duration_ms":c.duration_ms,"exit_code":c.exit_code,
            "status":format!("{:?}",c.status)}),
        FileChange{id,changes,status} => json!({"type":"file_change","id":id,
            "changes":changes.iter().map(file_update).collect::<Vec<_>>(),"status":format!("{status:?}")}),
    }
}
fn event(e: cloud::Event) -> Value {
    use cloud::TranscriptUpdate::*;
    match e {
        cloud::Event::Transcript(e) => {
            let (kind, data) = match &e.update {
                ItemStarted(x) => ("item_started",json!({"turn_id":x.turn_id,"at_ms":x.at_ms,"item":item(&x.item)})),
                ItemCompleted(x) => ("item_completed",json!({"turn_id":x.turn_id,"at_ms":x.at_ms,"item":item(&x.item)})),
                AgentMessageDelta(x) => ("agent_message_delta",json!({"turn_id":x.turn_id,"item_id":x.item_id,"delta":x.delta})),
                CommandOutputDelta(x) => ("command_output_delta",json!({"turn_id":x.turn_id,"item_id":x.item_id,"delta":x.delta})),
                FileChangeOutputDelta(x) => ("file_change_output_delta",json!({"turn_id":x.turn_id,"item_id":x.item_id,"delta":x.delta})),
                FileChangePatchUpdated(x) => ("file_change_patch_updated",json!({"turn_id":x.turn_id,"item_id":x.item_id,"changes":x.changes.iter().map(file_update).collect::<Vec<_>>()})),
                TurnStarted(x) => ("turn_started",turn(x)),
                TurnCompleted(x) => ("turn_completed",turn(x)),
            };
            json!({"type":"event","event":kind,"thread_id":e.thread_id,"emitted_at_ms":e.emitted_at_ms,"data":data})
        }
        // Never invent decoded approval requests or automatically answer them.
        cloud::Event::ServerRequest(_) => json!({"type":"event","event":"unsupported_server_request"}),
        cloud::Event::Notification(_) => json!({"type":"event","event":"unmapped_notification"}),
    }
}

async fn dispatch(client: &cloud::Client, operation: Operation) -> Result<Value> {
    match operation {
        Operation::Health => unreachable!(),
        Operation::Catalog => {
            let environments = client.list_saved_environments().await.map_err(read_error)?;
            let threads = client.list_threads(&cloud::ThreadListQuery{
                limit:Some(50), sort_key:cloud::ThreadSortKey::UpdatedAt, ..Default::default()
            }).await.map_err(read_error)?;
            Ok(json!({"environments":environments.into_iter().map(|e|json!({"id":e.id,"name":e.name,"workspace_shared":e.workspace_shared})).collect::<Vec<_>>(),
                "threads":threads}))
        }
        Operation::Environments => {
            let environments = client.list_saved_environments().await.map_err(read_error)?;
            Ok(json!(environments.into_iter().map(|e|json!({"id":e.id,"name":e.name,"workspace_shared":e.workspace_shared})).collect::<Vec<_>>()))
        }
        Operation::Models{cursor} => {
            let bytes = client.list_models(cursor.as_deref(), Some(50), None).await.map_err(read_error)?;
            serde_json::from_slice(&bytes).map_err(|_|Failure("invalid_catalog_response"))
        }
        Operation::Threads{cursor,archived} => {
            let result = client.list_threads(&cloud::ThreadListQuery{cursor,limit:Some(50),archived,..Default::default()}).await.map_err(read_error)?;
            serde_json::to_value(result).map_err(|_|Failure("invalid_response"))
        }
        Operation::Start{environment_id,model} => {
            if let Some(id) = &environment_id { validate_id(id)?; }
            let env = environment_id.map(cloud::EnvironmentSelection::Saved);
            let result = client.prewarm_thread(model,None,env).await.map_err(|_|Failure("outcome_unknown_reconcile_before_retry"))?;
            serde_json::to_value(result).map_err(|_|Failure("outcome_unknown_reconcile_before_retry"))
        }
        Operation::Activate{thread_id} => {
            validate_id(&thread_id)?;
            let result = client.activate(&thread_id).await.map_err(mutation_error)?;
            serde_json::to_value(result).map_err(|_|Failure("outcome_unknown_reconcile_before_retry"))
        }
        Operation::Turns{thread_id,cursor} => {
            validate_id(&thread_id)?;
            let result = client.list_turns(&cloud::ListTurnsRequest{thread_id,page:page(cursor)}).await.map_err(read_error)?;
            Ok(json!({"thread_id":result.thread_id,"data":result.data.iter().map(|x|turn(&x.summary)).collect::<Vec<_>>(),"next_cursor":result.next_cursor,"backwards_cursor":result.backwards_cursor}))
        }
        Operation::Items{thread_id,turn_id,cursor} => {
            validate_id(&thread_id)?;
            if let Some(id) = &turn_id { validate_id(id)?; }
            let result = client.list_items(&cloud::ListItemsRequest{thread_id,turn_id,page:page(cursor)}).await.map_err(read_error)?;
            Ok(json!({"thread_id":result.thread_id,"data":result.data.iter().map(|x|json!({"turn_id":x.turn_id,"summary":x.summary.as_ref().map(item),"started_at_ms":x.started_at_ms,"completed_at_ms":x.completed_at_ms})).collect::<Vec<_>>(),"next_cursor":result.next_cursor,"backwards_cursor":result.backwards_cursor}))
        }
        Operation::Send{thread_id,message_id,text,model,effort} => {
            validate_id(&thread_id)?; validate_id(&message_id)?;
            if text.trim().is_empty() { return Err(Failure("invalid_request")); }
            let result = client.add_user_message(&cloud::AddUserMessageRequest{
                thread_id,client_user_message_id:message_id,
                input:vec![cloud::UserMessageInput::Text{text,text_elements:vec![]}],
                turn_trigger:None,model,effort,service_tier:None,
                mode:cloud::SubmissionMode::StartIfIdle,shared_access:false,
            }).await.map_err(mutation_error)?;
            let outcome = match result.outcome {
                cloud::AdmissionOutcome::Started(t) => json!({"type":"started","turn":turn(&t)}),
                cloud::AdmissionOutcome::Steered(t) => json!({"type":"steered","turn":turn(&t)}),
                cloud::AdmissionOutcome::Duplicate{turn_id} => json!({"type":"duplicate","turn_id":turn_id}),
                cloud::AdmissionOutcome::Queued{submission_id} => json!({"type":"queued","submission_id":submission_id}),
            };
            Ok(json!({"thread_id":result.thread_id,"message_id":result.client_user_message_id,"outcome":outcome}))
        }
        Operation::Interrupt{thread_id,turn_id} => {
            validate_id(&thread_id)?; validate_id(&turn_id)?;
            client.interrupt_turn(&cloud::InterruptTurnRequest{thread_id,turn_id,shared_access:false}).await.map_err(mutation_error)?;
            Ok(json!({"acknowledged":true}))
        }
        Operation::Attach{thread_id} => {
            validate_id(&thread_id)?;
            let mut stream = client.attach(&thread_id).await.map_err(read_error)?;
            emit(json!({"type":"attached","thread_id":thread_id})).map_err(output_error)?;
            while let Some(next) = stream.next().await {
                emit(event(next.map_err(read_error)?)).map_err(output_error)?;
            }
            // EOF is not task completion. History must be reconciled on reattach.
            Ok(json!({"detached":true}))
        }
    }
}

fn parse(input: &[u8]) -> Result<Request> {
    if input.len() as u64 > MAX_INPUT { return Err(Failure("request_too_large")); }
    serde_json::from_slice(input).map_err(|_|Failure("invalid_request"))
}

async fn run(request: Request) -> Result<Value> {
    if matches!(&request.operation, Operation::Health) {
        return Ok(json!({"protocol":1,"upstream":"8cae463a69aced7705440acaaa9c9cba2d36e056"}));
    }
    let (credentials, factory, account_id) = match request.credentials {
        Some(login) => {
            let credentials = cloud::Credentials::new(&login.bearer_token,&login.account_id)
                .map_err(|_|Failure("invalid_credentials"))?;
            (credentials, HttpClientFactory::new(OutboundProxyPolicy::ReqwestDefault), login.account_id)
        }
        None => {
            // Resolve the same official configuration and account in the selected
            // Codex runtime. Never export access or refresh tokens to Android.
            let config = codex_core::config::Config::load_with_cli_overrides(vec![]).await
                .map_err(|_|Failure("cloud_auth_config_unavailable"))?;
            let base = config.chatgpt_base_url.trim_end_matches('/');
            if !matches!(base, "https://chatgpt.com/backend-api" | "https://chatgpt.com" |
                "https://chat.openai.com/backend-api" | "https://chat.openai.com") {
                return Err(Failure("unsupported_cloud_auth_origin"));
            }
            let manager = codex_login::AuthManager::shared_for_auxiliary_client(config.auth_config()).await
                .map_err(|_|Failure("cloud_auth_unavailable"))?;
            let (auth, factory) = manager.auth_with_http_client_factory().await
                .ok_or(Failure("login_required"))?;
            if !matches!(&auth, codex_login::CodexAuth::Chatgpt(_) | codex_login::CodexAuth::ChatgptAuthTokens(_)) {
                return Err(Failure("chatgpt_login_required"));
            }
            let token = auth.get_token().map_err(|_|Failure("cloud_auth_unavailable"))?;
            let account = auth.get_account_id().ok_or(Failure("cloud_account_required"))?;
            let credentials = cloud::Credentials::new(&token,&account)
                .map_err(|_|Failure("invalid_credentials"))?;
            (credentials, factory, account)
        }
    };
    if request.expected_account_id.as_deref().is_some_and(|expected| expected != account_id) {
        return Err(Failure("cloud_account_changed"));
    }
    let catalog = matches!(&request.operation, Operation::Catalog);
    let client = cloud::Client::new(&factory,ORIGIN,credentials).map_err(|_|Failure("client_initialization_failed"))?;
    let mut result = dispatch(&client,request.operation).await?;
    if catalog { result["account_id"] = json!(account_id); }
    Ok(result)
}

#[tokio::main]
async fn main() {
    // Credentials and input arrive only over private inherited stdin, never argv,
    // environment, files, logging or a public listening socket.
    let mut input = Vec::new();
    let result = match io::stdin().take(MAX_INPUT+1).read_to_end(&mut input) {
        Ok(_) => match parse(&input) {
            Ok(request) => { input.fill(0); drop(input); run(request).await }
            Err(e) => Err(e),
        },
        Err(_) => Err(Failure("invalid_request")),
    };
    let reply = match result {
        Ok(value) => json!({"type":"result","data":value}),
        Err(error) => json!({"type":"error","code":error.0}),
    };
    if emit(reply).is_err() { std::process::exit(1); }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn health_is_offline() {
        assert!(matches!(parse(br#"{"operation":{"type":"health"}}"#).ok().unwrap().operation,Operation::Health));
    }
    #[test]
    fn rejects_arbitrary_endpoint_and_unknown_operation() {
        assert!(parse(br#"{"operation":{"type":"health"},"endpoint":"https://example.com"}"#).is_err());
        assert!(parse(br#"{"operation":{"type":"shell"}}"#).is_err());
    }
    #[test]
    fn requires_explicit_message_id() {
        assert!(parse(br#"{"operation":{"type":"send","thread_id":"a","text":"hello"}}"#).is_err());
    }
}
