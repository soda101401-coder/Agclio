//! Application-wide voice service, independent of Agent providers. All transport paths reuse this audio core.
//! The native OS remains responsible for capture, playback, system speech and local process launch.
use axum::{body::Body,extract::{DefaultBodyLimit,State},http::{HeaderMap,StatusCode},response::{IntoResponse,Response},routing::{get,post},Json,Router};
use base64::{Engine,engine::general_purpose::STANDARD};
use futures_util::stream;
use serde::{Deserialize,Serialize};
use serde_json::{json,Value};
use std::{collections::HashMap,io::{Read,Write},sync::{Arc,Mutex,OnceLock,atomic::{AtomicU64,Ordering}},time::Duration};
use crate::session_runtime::host_requests::HostRequests;
const AUDIO_LIMIT:usize=16*1024*1024;
const JSON_LIMIT:usize=24*1024*1024;
const TEXT_LIMIT:usize=256*1024;
const OUTPUT_LIMIT:usize=64*1024*1024;
static CLIENT:OnceLock<Result<reqwest::Client,String>>=OnceLock::new();
static LOCAL_CLIENT:OnceLock<Result<reqwest::Client,String>>=OnceLock::new();
static SEQ:AtomicU64=AtomicU64::new(1);
fn client(local:bool)->Result<&'static reqwest::Client,String>{
 let cell=if local{&LOCAL_CLIENT}else{&CLIENT};cell.get_or_init(||{let mut b=reqwest::Client::builder().redirect(reqwest::redirect::Policy::none()).connect_timeout(Duration::from_secs(15)).timeout(Duration::from_secs(180));if local{b=b.no_proxy();}b.build().map_err(|_|"Unable to initialize voice transport".into())}).as_ref().map_err(Clone::clone)
}
#[derive(Clone,Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
struct Endpoint{base_url:String,#[serde(default)]api_key:String,model:String}
impl Endpoint{
 fn resolve(&self,suffix:&str)->Result<(reqwest::Url,bool),String>{
  let mut url=reqwest::Url::parse(self.base_url.trim().trim_end_matches('/')).map_err(|_|"Invalid voice endpoint".to_owned())?;
  let local=matches!(url.host_str(),Some("localhost"|"127.0.0.1"|"[::1]"|"::1"));
  if !(url.scheme()=="https"||url.scheme()=="http"&&local)||url.username()!=""||url.password().is_some()||url.query().is_some()||url.fragment().is_some(){return Err("Voice endpoint must use HTTPS or local loopback HTTP, without embedded credentials".into());}
  if self.model.trim().is_empty()||self.model.len()>512||self.model.chars().any(char::is_control)||self.api_key.len()>16384||self.api_key.chars().any(char::is_control){return Err("Invalid voice model or credential".into());}
  let path=format!("{}{suffix}",url.path().trim_end_matches('/'));url.set_path(&path);Ok((url,local))
 }
 fn apply(&self,req:reqwest::RequestBuilder)->reqwest::RequestBuilder{if self.api_key.trim().is_empty(){req}else{req.bearer_auth(self.api_key.trim())}}
}
#[derive(Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
struct Transcribe{audio_base64:String,#[serde(default)]language:String,#[serde(default)]prompt:String}
#[derive(Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
struct Synthesize{text:String,voice:String,#[serde(default="one")]speed:f32}
fn one()->f32{1.0}
fn audio_bytes(data:&str)->Result<Vec<u8>,String>{if data.len()>AUDIO_LIMIT*4/3+8{return Err("Voice recording exceeds limit".into());}let bytes=STANDARD.decode(data).map_err(|_|"Invalid base64 recording".to_owned())?;if bytes.len()>AUDIO_LIMIT||bytes.len()<44||&bytes[0..4]!=b"RIFF"||&bytes[8..12]!=b"WAVE"{return Err("Expected a bounded WAV recording".into());}Ok(bytes)}
fn multipart(ep:&Endpoint,wav:&[u8],language:&str,prompt:&str)->Result<(String,Vec<u8>),String>{
 if language.len()>128||prompt.len()>4096{return Err("Voice language or prompt exceeds limit".into());}
 let boundary=loop{let b=format!("agclio-voice-{}-{}",std::process::id(),SEQ.fetch_add(1,Ordering::Relaxed));if !wav.windows(b.len()).any(|w|w==b.as_bytes())&&![ep.model.as_str(),language,prompt].iter().any(|s|s.contains(&b)){break b;}};
 let mut body=Vec::with_capacity(wav.len()+8192);for (name,value) in [("model",ep.model.as_str()),("response_format","json"),("language",language.trim()),("prompt",prompt.trim())]{if value.is_empty(){continue;}write!(&mut body,"--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}\r\n").map_err(|_|"Cannot encode voice form".to_owned())?;}
 write!(&mut body,"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\n").map_err(|_|"Cannot encode voice audio".to_owned())?;body.extend_from_slice(wav);write!(&mut body,"\r\n--{boundary}--\r\n").map_err(|_|"Cannot finish voice audio".to_owned())?;Ok((boundary,body))
}
async fn transcribe(ep:&Endpoint,input:Transcribe)->Result<String,String>{
 let wav=audio_bytes(&input.audio_base64)?;let (url,local)=ep.resolve("/audio/transcriptions")?;let (boundary,body)=multipart(ep,&wav,&input.language,&input.prompt)?;drop(wav);
 let mut res=ep.apply(client(local)?.post(url)).header("content-type",format!("multipart/form-data; boundary={boundary}")).body(body).send().await.map_err(|_|"Voice transcription connection failed".to_owned())?;
 if !res.status().is_success(){return Err(format!("Voice transcription HTTP {}",res.status().as_u16()));}
 let mut bytes=Vec::new();while let Some(chunk)=res.chunk().await.map_err(|_|"Voice transcription read failed".to_owned())?{if bytes.len().saturating_add(chunk.len())>TEXT_LIMIT{return Err("Voice transcription response exceeds limit".into());}bytes.extend_from_slice(&chunk);}
 let json:Value=serde_json::from_slice(&bytes).map_err(|_|"Invalid voice transcription response".to_owned())?;let text=json["text"].as_str().ok_or_else(||"Voice provider did not return transcript".to_owned())?.trim();Ok(text.into())
}
async fn synthesize(ep:&Endpoint,input:Synthesize)->Result<PcmStream,String>{
 if input.text.trim().is_empty()||input.text.len()>TEXT_LIMIT||input.voice.trim().is_empty()||input.voice.len()>512||!input.speed.is_finite()||!(0.25..=4.0).contains(&input.speed){return Err("Invalid speech synthesis request".into());}
 let (url,local)=ep.resolve("/audio/speech")?;let res=ep.apply(client(local)?.post(url)).json(&json!({"model":ep.model,"input":input.text,"voice":input.voice,"speed":input.speed,"response_format":"pcm"})).send().await.map_err(|_|"Speech synthesis connection failed".to_owned())?;
 if !res.status().is_success(){return Err(format!("Voice synthesis HTTP {}",res.status().as_u16()));}
 Ok(PcmStream{response:res,tail:None,bytes:0,done:false})
}
struct PcmStream{response:reqwest::Response,tail:Option<u8>,bytes:usize,done:bool}
impl PcmStream{async fn next(&mut self)->Result<Option<Vec<u8>>,String>{
 if self.done{return Ok(None)};loop{let Some(chunk)=self.response.chunk().await.map_err(|_|"Voice synthesis stream interrupted".to_owned())?else{self.done=true;if self.tail.is_some()||self.bytes==0{return Err("Incomplete or empty PCM speech stream".into());}return Ok(None);};
 let mut bytes=Vec::with_capacity(chunk.len()+1);if let Some(tail)=self.tail.take(){bytes.push(tail);}bytes.extend_from_slice(&chunk);if bytes.len()%2!=0{self.tail=bytes.pop();}if bytes.is_empty(){continue;}self.bytes=self.bytes.saturating_add(bytes.len());if self.bytes>OUTPUT_LIMIT{return Err("Voice synthesis stream exceeds limit".into());}return Ok(Some(bytes));}
}}
#[derive(Deserialize)]
#[serde(tag="operation",rename_all="camelCase")]
enum WorkerRequest{Transcribe{endpoint:Endpoint,input:Transcribe},Synthesize{endpoint:Endpoint,input:Synthesize}}
pub(crate) async fn run_audio_worker()->Result<(),Box<dyn std::error::Error>>{
 let mut input=Vec::new();std::io::stdin().lock().take((JSON_LIMIT+1) as u64).read_to_end(&mut input)?;let parsed=if input.len()<=JSON_LIMIT{serde_json::from_slice::<WorkerRequest>(&input).map_err(|_|"Invalid voice request")}else{Err("Voice request exceeds limit")};drop(input);
 fn send(v:Value)->std::io::Result<()>{let mut out=std::io::stdout().lock();serde_json::to_writer(&mut out,&v)?;out.write_all(b"\n")?;out.flush()}
 match parsed {
  Err(e)=>send(json!({"success":false,"error":e}))?,
  Ok(WorkerRequest::Transcribe{endpoint,input})=>{match transcribe(&endpoint,input).await{Ok(text)=>send(json!({"success":true,"text":text}))?,Err(e)=>send(json!({"success":false,"error":e}))?}},
  Ok(WorkerRequest::Synthesize{endpoint,input})=>match synthesize(&endpoint,input).await{Err(e)=>send(json!({"success":false,"error":e}))?,Ok(mut pcm)=>{match pcm.next().await{Err(e)=>send(json!({"success":false,"error":e}))?,Ok(Some(first))=>{send(json!({"success":true,"format":"pcm16le","sampleRate":24000,"channels":1}))?;std::io::stdout().write_all(&first)?;std::io::stdout().flush()?;while let Some(chunk)=pcm.next().await.map_err(std::io::Error::other)?{std::io::stdout().write_all(&chunk)?;std::io::stdout().flush()?;}},Ok(None)=>send(json!({"success":false,"error":"Empty speech"}))?}}}
 }Ok(())
}
#[derive(Clone,Copy,Debug,PartialEq,Eq,Hash,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
enum Slot{Dictation,CallStt,Speech}
#[derive(Clone)]struct BoundEndpoint{lease_id:String,endpoint:Endpoint,expires:std::time::Instant}
#[derive(Clone,Serialize,Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]
struct SystemAsrObservation{language:String,phase:String,progress:Option<u8>,error_code:Option<i32>}
#[derive(Clone,Serialize,Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]
struct LocalModelObservation{runtime_id:Option<String>,phase:String,model_id:String,tts_model_id:String,has_engine:bool,has_model:bool,has_tts_model:bool,active_target:Option<String>,progress:Option<u8>,downloaded_bytes:Option<u64>,total_bytes:Option<u64>}
#[derive(Clone,Serialize,Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]
struct DeviceObservation{device_host_id:String,microphone_granted:bool,on_device_asr_supported:bool,system_asr:SystemAsrObservation,system_tts_offline_available:Option<bool>,local_models:LocalModelObservation}
#[derive(Clone)]struct ObservedDevice{report:DeviceObservation,seen:std::time::Instant,updated_at_ms:u64}
#[derive(Clone,Default)]pub(crate) struct VoiceService{endpoints:Arc<Mutex<HashMap<(String,Slot),BoundEndpoint>>>,pub(crate) turns:crate::session_runtime::voice_turns::VoiceTurns,devices:Arc<Mutex<HashMap<String,ObservedDevice>>>}
#[derive(Clone)]struct ServiceState{voice:VoiceService,broker:Option<HostRequests>}
#[derive(Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]struct Bind{slot:Slot,lease_id:String,endpoint:Option<Endpoint>}
#[derive(Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]struct SttRequest{slot:Slot,lease_id:String,input:Transcribe}
#[derive(Deserialize)]#[serde(rename_all="camelCase",deny_unknown_fields)]struct TtsRequest{lease_id:String,input:Synthesize}
fn fail(status:StatusCode,error:impl Into<String>)->Response{(status,Json(json!({"success":false,"error":error.into()}))).into_response()}
fn profile(headers:&HeaderMap)->Result<String,Response>{crate::services::storage::resolve_profile(headers).map_err(|e|fail(StatusCode::BAD_REQUEST,e.to_string()))}
impl VoiceService{
 pub(crate) fn routes<S:Clone+Send+Sync+'static>(&self,broker:Option<HostRequests>)->Router<S>{Router::new().route("/api/v2/voice/capabilities",get(capabilities)).route("/api/v2/voice/device",post(observe_device).layer(DefaultBodyLimit::max(16*1024))).route("/api/v2/voice/configure",post(bind)).route("/api/v2/voice/transcribe",post(stt).layer(DefaultBodyLimit::max(JSON_LIMIT))).route("/api/v2/voice/synthesize",post(tts).layer(DefaultBodyLimit::max(TEXT_LIMIT*2))).with_state(ServiceState{voice:self.clone(),broker})}
 fn endpoint(&self,profile:String,slot:Slot,lease_id:&str)->Result<Endpoint,Response>{self.endpoints.lock().unwrap_or_else(|e|e.into_inner()).get(&(profile,slot)).filter(|v|v.lease_id==lease_id&&v.expires>std::time::Instant::now()).map(|v|v.endpoint.clone()).ok_or_else(||fail(StatusCode::CONFLICT,"Selected voice backend lease changed or is unavailable"))}
}
async fn capabilities(State(state):State<ServiceState>,headers:HeaderMap)->Response{let p=match profile(&headers){Ok(p)=>p,Err(e)=>return e};let endpoints=state.voice.endpoints.lock().unwrap_or_else(|e|e.into_inner());let rows=[Slot::Dictation,Slot::CallStt,Slot::Speech].into_iter().map(|slot|{let entry=endpoints.get(&(p.clone(),slot)).filter(|v|v.expires>std::time::Instant::now());json!({"slot":slot,"configured":entry.is_some(),"credentialConfigured":entry.is_some_and(|e|!e.endpoint.api_key.is_empty()),"model":entry.map(|e|&e.endpoint.model)})}).collect::<Vec<_>>();let device=state.voice.devices.lock().unwrap_or_else(|e|e.into_inner()).get(&p).filter(|d|d.seen.elapsed()<Duration::from_secs(90)).map(|d|json!({"source":"trustedHost","updatedAtMs":d.updated_at_ms,"observation":d.report}));Json(json!({"success":true,"profile":p,"slots":rows,"device":device,"audioFormat":{"encoding":"pcm16le","sampleRate":24000,"channels":1},"nativeAgentVoice":"separate"})).into_response()}
async fn observe_device(State(state):State<ServiceState>,headers:HeaderMap,Json(report):Json<DeviceObservation>)->Response{
 if !state.broker.as_ref().is_some_and(|b|b.authorized(&headers)){return fail(StatusCode::FORBIDDEN,"Trusted voice device registration required");}
 let p=match profile(&headers){Ok(p)=>p,Err(e)=>return e};
 if report.device_host_id.is_empty()||report.device_host_id.len()>128||report.system_asr.language.len()>128||report.system_asr.phase.len()>64||report.local_models.phase.len()>64||report.system_asr.progress.is_some_and(|v|v>100)||report.local_models.progress.is_some_and(|v|v>100){return fail(StatusCode::BAD_REQUEST,"Invalid host voice observation");}
 let mut devices=state.voice.devices.lock().unwrap_or_else(|e|e.into_inner());devices.retain(|_,d|d.seen.elapsed()<Duration::from_secs(90));if devices.len()>=64&&!devices.contains_key(&p){return fail(StatusCode::SERVICE_UNAVAILABLE,"Voice device registry capacity reached");}
 let updated_at_ms=std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_millis().min(u64::MAX as u128) as u64;
 devices.insert(p,ObservedDevice{report,seen:std::time::Instant::now(),updated_at_ms});Json(json!({"success":true})).into_response()
}
async fn bind(State(state):State<ServiceState>,headers:HeaderMap,Json(req):Json<Bind>)->Response{
 if state.broker.as_ref().is_some_and(|b|!b.authorized(&headers)){return fail(StatusCode::FORBIDDEN,"Platform voice configuration authorization required");}
 if req.lease_id.len()!=36||!req.lease_id.bytes().all(|b|b.is_ascii_hexdigit()||b==b'-'){return fail(StatusCode::BAD_REQUEST,"Invalid voice operation lease");}let p=match profile(&headers){Ok(p)=>p,Err(e)=>return e};let mut entries=state.voice.endpoints.lock().unwrap_or_else(|e|e.into_inner());let key=(p,req.slot);entries.retain(|_,v|v.expires>std::time::Instant::now());
 if let Some(ep)=req.endpoint{if let Err(e)=ep.resolve(if req.slot==Slot::Speech{"/audio/speech"}else{"/audio/transcriptions"}){return fail(StatusCode::BAD_REQUEST,e);}if entries.len()>=256&&!entries.contains_key(&key){return fail(StatusCode::SERVICE_UNAVAILABLE,"Voice registration capacity reached");}if entries.get(&key).is_some_and(|old|old.lease_id!=req.lease_id){return fail(StatusCode::CONFLICT,"Voice slot is reserved by another operation");}entries.insert(key,BoundEndpoint{lease_id:req.lease_id,endpoint:ep,expires:std::time::Instant::now()+Duration::from_secs(240)});}else if entries.get(&key).is_some_and(|old|old.lease_id==req.lease_id){entries.remove(&key);}Json(json!({"success":true})).into_response()
}
async fn stt(State(state):State<ServiceState>,headers:HeaderMap,Json(req):Json<SttRequest>)->Response{if req.slot==Slot::Speech{return fail(StatusCode::BAD_REQUEST,"Speech output slot cannot transcribe audio");}let ep=match profile(&headers).and_then(|p|state.voice.endpoint(p,req.slot,&req.lease_id)){Ok(ep)=>ep,Err(e)=>return e};match transcribe(&ep,req.input).await{Ok(text)=>Json(json!({"success":true,"text":text})).into_response(),Err(e)=>fail(StatusCode::BAD_GATEWAY,e)}}
async fn tts(State(state):State<ServiceState>,headers:HeaderMap,Json(req):Json<TtsRequest>)->Response{let ep=match profile(&headers).and_then(|p|state.voice.endpoint(p,Slot::Speech,&req.lease_id)){Ok(ep)=>ep,Err(e)=>return e};let mut pcm=match synthesize(&ep,req.input).await{Ok(p)=>p,Err(e)=>return fail(StatusCode::BAD_GATEWAY,e)};let first=match pcm.next().await{Ok(Some(a))=>a,Ok(None)=>return fail(StatusCode::BAD_GATEWAY,"Empty speech stream"),Err(e)=>return fail(StatusCode::BAD_GATEWAY,e)};let s=stream::try_unfold((Some(first),pcm),|(first,mut pcm)|async move{if let Some(first)=first{return Ok::<_,std::io::Error>(Some((first,(None,pcm))));}pcm.next().await.map_err(std::io::Error::other).map(|next|next.map(|chunk|(chunk,(None,pcm))))});([(axum::http::header::CONTENT_TYPE,"audio/pcm"),(axum::http::header::CACHE_CONTROL,"no-store")],Body::from_stream(s)).into_response()}
#[cfg(test)]mod tests{use super::*;
 #[test]fn endpoint_policy_and_multipart(){let mut ep=Endpoint{base_url:"https://example.test/v1".into(),api_key:"secret".into(),model:"speech-model".into()};assert_eq!(ep.resolve("/audio/transcriptions").unwrap().0.as_str(),"https://example.test/v1/audio/transcriptions");ep.base_url="http://192.0.2.1/v1".into();assert!(ep.resolve("/audio/speech").is_err());ep.base_url="http://127.0.0.1:18765/v1".into();assert!(ep.resolve("/audio/speech").unwrap().1);let wav=vec![0;64];let (boundary,body)=multipart(&ep,&wav,"zh","prompt").unwrap();assert!(body.ends_with(format!("\r\n--{boundary}--\r\n").as_bytes()));assert!(!body.windows(6).any(|v|v==b"secret"));assert!(audio_bytes(&STANDARD.encode(b"fake")).is_err());}
}
#[cfg(test)]mod voice_transport_fixtures{
 use super::*;
 #[tokio::test]async fn real_http_transcription_and_pcm_alignment(){
  use axum::{Router,routing::post,body::Bytes};
  let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();let addr=listener.local_addr().unwrap();
  let routes=Router::new().route("/v1/audio/transcriptions",post(|headers:HeaderMap,body:Bytes|async move{assert!(headers["content-type"].to_str().unwrap().contains("multipart/form-data"));assert_eq!(headers["authorization"],"Bearer fixture");assert!(body.windows(10).any(|s|s==b"audio.wav\""));Json(json!({"text":" verified "}))})).route("/v1/audio/speech",post(||async{let chunks=stream::iter([Ok::<_,std::io::Error>(Bytes::from_static(&[1])),Ok(Bytes::from_static(&[2,3,4]))]);Body::from_stream(chunks)}));
  let job=tokio::spawn(async move{axum::serve(listener,routes).await.unwrap()});let endpoint=Endpoint{base_url:format!("http://{addr}/v1"),api_key:"fixture".into(),model:"real-contract-fixture".into()};let mut wav=vec![0;44];wav[0..4].copy_from_slice(b"RIFF");wav[8..12].copy_from_slice(b"WAVE");assert_eq!(transcribe(&endpoint,Transcribe{audio_base64:STANDARD.encode(wav),language:"zh".into(),prompt:String::new()}).await.unwrap(),"verified");let mut pcm=synthesize(&endpoint,Synthesize{text:"test".into(),voice:"test".into(),speed:1.0}).await.unwrap();let mut total=vec![];while let Some(chunk)=pcm.next().await.unwrap(){assert_eq!(chunk.len()%2,0);total.extend(chunk);}assert_eq!(total,vec![1,2,3,4]);job.abort();
 }
}
