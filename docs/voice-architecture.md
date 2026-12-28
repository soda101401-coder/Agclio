# `:core-voice` Architecture

`:core-voice` is a self-contained Android library module (`namespace = "com.agclio.core.voice"`, `minSdk = 35`) that provides speech-to-text dictation, message read-aloud, and full-duplex Voice Mode for Agclio without coupling to UI frameworks or specific agent transports.

## Module Boundaries

- **Models & Preferences** (`VoiceModels.kt`, `VoicePreferences.kt`, `VoiceCredentialStore.kt`): Serializable `VoiceSettings`, reactive `StateFlow` state holders, and Android Keystore `AndroidKeyStore` AES-256-GCM credential storage with per-slot and endpoint AAD binding.
- **Audio & DSP** (`DuplexAudioEngine.kt`, `WavEncoder.kt`): Full-duplex `AudioRecord` (`VOICE_COMMUNICATION`, 20ms mono PCM16 frames) + guarded hardware `AcousticEchoCanceler`, `NoiseSuppressor`, `AutomaticGainControl` + low-latency `AudioTrack` (`USAGE_VOICE_COMMUNICATION`, `PERFORMANCE_MODE_LOW_LATENCY`) with instant `flushPlayback()` (`pause`/`flush`/`play`), `AudioFocusRequest` (`AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`), system-managed routing unless audio settings access is already granted, and explicit shutdown on focus loss.
- **Text Filtering** (`SpeakableTextFilter.kt`): Strips fenced code blocks (including unclosed streaming fences), Markdown syntax, URLs, and table dividers, then segments output into natural sentences across English and CJK punctuation for incremental streaming TTS.
- **Protocol Clients** (`OpenAiAudioClient.kt`, `OpenAiRealtimeClient.kt`, `GeminiLiveClient.kt`):
  - `OpenAiAudioClient`: Multipart `/audio/transcriptions` and streaming 24kHz PCM16 `/audio/speech`.
  - `OpenAiRealtimeClient`: GA WebSocket (`<baseUrl>?model=<model>`, `Authorization: Bearer`, no `OpenAI-Beta` header) with `type: "realtime"`, `output_modalities: ["audio"]`, 24kHz PCM, and `server_vad` barge-in (`interrupt_response`).
  - `GeminiLiveClient`: `BidiGenerateContent` v1beta WebSocket sending `setup` (`models/gemini-3.8-live`, `AUDIO`, `START_OF_ACTIVITY_INTERRUPTS`, input/output transcriptions), streaming 16kHz PCM via `realtimeInput.audio`, playing 24kHz PCM from `serverContent.modelTurn.parts[].inlineData`, and flushing immediately on `serverContent.interrupted == true`.
  - `AgyVoiceClient`: Antigravity Hub native WebSocket (`ws(s)://<hub>/voice/ws`, subprotocol `jetski-voice-proto`) with minimal proto3 wire encoding/decoding for `VoiceClientMessage` / `VoiceServerMessage` (16kHz PCM upstream, 24kHz PCM downstream, session status, interim/final transcripts, and `ClearAudio` barge-in). Existing drafts resolve the same runtime as text sends before native startup. The voice handshake is tied to that runtime's current Hub binding and the originating chat, not the foreground default Hub.
  - `ClaudeVoiceClient`: Claude Code native streaming dictation WebSocket (`wss://api.anthropic.com/api/ws/speech_to_text/voice_stream`, 16kHz PCM upstream, Claude.ai OAuth bearer token read from `~/.claude/.credentials.json` without logging).
  - `CodexVoiceBridge`: `CodexRealtimeBridge` relays signaling and events through the existing Rust-owned Codex app-server binding. A native ChatGPT login uses realtime v3 WebRTC (the Android audio peer supplies SDP and owns media); API key accounts retain the 100ms batched 24kHz PCM transport. Both use the same native conversation, approval path and stop RPC. Android never reads the account token for this call.
- **Controllers** (`VoiceDictationController.kt`, `VoiceReadAloudController.kt`, `VoiceModeSessionController.kt`): Lifecycle-safe controllers exposing `StateFlow` UI state for input dictation, per-message TTS, and five Voice Mode engines (`AGENT_CASCADED`, `AGY_NATIVE`, `CODEX_NATIVE`, `OPENAI_REALTIME`, `GEMINI_LIVE`). Android SpeechRecognizer 接线在 `VoiceDictationSystemRecognizer.kt`；实时会话接线和音频重连分别在 `VoiceModeRealtimeSessions.kt`、`VoiceModeAudioReconnect.kt`。原 Controller 继续持有状态和生命周期。
- **System offline speech** (`LocalSpeechModelManager.kt`): On-device support checks, explicit model downloads and `VoiceDictationController` share one BCP 47 language selection and recognition intent. Android manages storage, validation and installation; no APK inference runtime, archive download, microphone use during selection or fallback to an online recognizer. Only an installed matching language or Android's download-success callback is ready. Dictation and cascaded voice check the same on-device recognizer and intent before starting the mic; legacy services that explicitly cannot report support may still recognize offline. Stop is sent once after the utterance actually starts, not while the service is preparing. Scheduled or untracked requests require rechecking on return. An explicit download outlives the screen; the manager keeps only the application-context recognizer while in flight and rejects late callbacks by owner identity.
- **Legacy files** (`LegacySpeechFiles.kt`): Prior SenseVoice, Silero, TEN-VAD and Kokoro files under `filesDir/voice_models` remain user-removable caches only; they do not install Android language packs.
- **APP-native offline voice** (`AppVoiceModels.kt`, `AndroidVoiceInference.kt`): Android owns model downloads and inference through upstream sherpa-onnx 2.0.4 static JNI. SenseVoice int8 and Kokoro multilingual int8 are independent, optional model files; no Node, guest environment, localhost voice server, or provider account is required. The component task reports transfer/cancel/failure accurately; exact immutable-model file hashes and an actual native initialization probe must pass before publication. Models remain in APP-private `filesDir/voice-models`. Kokoro exposes its actual 103 voice IDs, streams PCM to the existing Android playback path, and releases its native instance after use. Android system STT/TTS and AGY/Codex native voice remain independent. The upstream AAR is pinned to immutable maintainer revision d2e4f6a8643cdea2dab344d7df59fbfc360788a8 (SHA-256 3c42b8c5078e5bb5aa5e9e38bee8c7e11073cd3b400c0e4c624faccf0bedf9e0). All model files and the AAR were downloaded and checked; the Linux equivalent SDK synthesized two distinct Chinese voices and recognized the audio. Android native runtime behavior still requires real device validation.

Local Codex calls create a blank draft through the existing Rust session/create receipt and normal draft promotion, or reuse the already owned native thread. Mutable title and activity projections are not voice identities; the selected provider, native thread, profile and bound runtime generation remain authoritative. The local SDP offer is prepared while the event stream opens; both finish before the start RPC, and account type, events and stop are read from the same runtime binding as the conversation. WebRTC waits for its scoped SDP answer, connected media and native started event before enabling the Android microphone; it sends no PCM over the app-server RPC. An active realtime call blocks the Rust idle stop until its native close. API-key PCM uses a bounded frame queue and waits for native readiness before forwarding audio.

Codex realtime v3 uses the official app-server's automatic same-thread work handoffs (the default `clientManagedHandoffs=false`); Android must not submit the transcript again. Native work turns emit `turn/started`, and the existing Rust `item/tool/call` route returns real Android tool receipts through the prewarmed host connection. Codex forwards the work result back to the realtime model itself; no Team or MCP relay is needed for native Android dynamic tools. The phone tool catalog is registered when a phone-enabled thread is created; an older thread without that catalog retains its original native tools (see the phone architecture boundary). Stopping realtime closes audio; a running native work turn has its ordinary Codex stop/interrupt path. The native media connection and backend phone execution still require actual device acceptance.

Automatic selects native AGY or native Codex for the corresponding local non-ACP, non-cloud chat (including an uncreated draft), and cascaded Agent voice elsewhere. A provider-native preference follows the currently selected native provider; it must not route a Codex chat through AGY or vice versa. Independently selected cascaded, OpenAI Realtime and Gemini Live engines remain explicit. Selecting an AGY voice changes only its voice name, not call routing, dictation or read-aloud. Provider-native failures remain visible, rather than switching to system or cascaded speech. The independent AGY speech-recognition service is also selectable for dictation and cascaded calls in every chat provider. Non-AGY chats and uncreated drafts use the selected APP AGY service without a Cascade ID; an existing native AGY chat may supply its own confirmed Cascade context. The listening recipient and AGY Hub account/runtime pin remain separate and must each stay current. Automatic dictation in a local AGY chat selects native AGY (explicit user engine preferences still take precedence), using the original Hub/account-pinned StreamAudioTranscription, SendAudioChunk and EndAudioSession requests without predicting capability from cached login status or model-name substrings. Native Ready admits microphone capture; 100 ms 16 kHz mono PCM packets are sequenced on the same audio session, live partial updates fill the composer, and stop waits for native final, Complete and successful gRPC status. Cancellation closes the original stream, never replays uncertain PCM or End requests. An empty local AGY draft is bound through the Rust native create receipt before the call; no synthetic first message is submitted. After the authorized AGY WebSocket upgrade, microphone PCM can enter the native transport while the call is connecting; the separate native LISTENING status marks the UI connected. Mute and voice preview send silence. This follows AntiGem's AGY branch, not its Codex LIVE-only audio gate. A voice change reconnects the same authorized Cascade with its existing audio track; a Cascade move follows the verified Rust native resume receipt. The voice picker previews the selected Hub’s own samples on demand, and never uses the system TTS voice. The native Codex experimental transport uses the original thread and never submits a synthetic first message.

## Shared chat path

Dictation edits the existing text draft, never an audio attachment. The foreground conversation, workspace, provider, account/profile, runtime and current draft must still match. Normal send and cascaded Agent voice use the same ChatViewModel text dispatch (native AGY, Claude Code, OpenCode, Codex, DSH; ACP provider). This is not a promise of native audio input by a chat model. Realtime and Live are explicitly selected independent connections. System read-aloud uses the device's installed non-network TTS voice, not the recognition language pack. AGY native realtime is not a general TTS endpoint: the descriptor also includes separate narration RPCs, but their playback semantics have not been device-verified and they are not advertised as an independent TTS backend.

## Cascaded phone calls

Cascaded calls use the current chat backend, including ACP. Spoken sends reuse that conversation’s history and omit the app’s extra global-context and memory lookups for that turn. Chat-only is enabled by default for new voice preferences and instructs the model to keep the turn conversational. It does not change tool permissions. Native slash commands keep their regular dispatch behavior. Optional call reasoning uses the active provider’s advertised choices. The badge reflects the observed selection and restoration is scoped to the original control binding. Team status uses receipts from the current local conversation scope. Completion announcements play between turns when the microphone is idle and the call is unmuted.

## Voice Mode Pipelines

1. **Agent Cascaded (`AGENT_CASCADED`)**: Captures user speech via `VoiceDictationController` (strictly on-device `SpeechRecognizer`, APP-local SenseVoice, or OpenAI-compatible STT with optional silence auto-send), dispatches the transcript to the owning chat backend and adds any phone-call directive as a hidden per-turn block, incrementally filters streaming agent output via `SpeakableTextFilter`, and plays completed sentences through `VoiceReadAloudController`. The player waits for the PCM playback head to reach all accepted samples before reopening the microphone; message read-aloud uses the same drain semantics. Playback errors and stalls are reported, not silently dropped. Calling `interrupt()` immediately stops TTS, triggers `onInterruptAgent()`, and returns to `LISTENING`.
2. **OpenAI Realtime (`OPENAI_REALTIME`)** / **Gemini Live (`GEMINI_LIVE`)**: When `liveAgentBridgeEnabled` is on and a task executor is supplied, both clients expose the `dispatch_agent_task` function tool so the live model can act as a spoken Talker and delegate coding work to the active chat agent (Worker), returning a filtered summary as the tool response.
2. **OpenAI Realtime (`OPENAI_REALTIME`)**: Runs `DuplexAudioEngine` at 24kHz/24kHz with hardware AEC and streams frames bidirectionally over `OpenAiRealtimeClient`. Server-side `input_audio_buffer.speech_started` flushes `AudioTrack` immediately for barge-in.
3. **Gemini Live (`GEMINI_LIVE`)**: Runs `DuplexAudioEngine` at 16kHz capture / 24kHz playback with hardware AEC and streams frames over `GeminiLiveClient`. Incoming `serverContent.interrupted == true` flushes `AudioTrack` immediately.

## Agent call reasoning

Low selects the current model’s advertised low effort, then medium. With neither option, the shared call leaves the selection intact and the Codex worker inherits the observed effort. With no observed effort the worker requests low and the native reply determines availability. Off remains an explicit preference. The badge reflects the confirmed tier.

## Independent native voice and operation worker

The local Rust worker API binds an explicit voice-talk or operation purpose to
a separate Codex native thread, reusing the existing app-server process. The
selected native model and reasoning effort (normally low) are applied to that
thread's creation and each actual turn, never to the selected main chat or its
saved controls. Preparation is performed once for the current purpose,
workspace, model/effort, explicit source conversation, account and native
generation. A warm dispatch uses its confirmed thread/start receipt and
existing native connection, without another thread/read or a child process.
The worker's own conversation and native history remain visible.

For cascaded speech, Android passes the turn directive separately from the transcript.
Rust builds the linked task card from the transcript and adds the directive once
as hidden turn context for the worker. Light chat gives spoken advice. Operation
turns follow the concise reply preference. Quoted main-chat data stays read-only.

The Android host controls microphone, audio playback, explicit device
permission and process lifecycle. Only an explicitly phone-enabled operation
worker receives the dynamic phone tool catalogue; the already-connected
Android host contributes its actual catalogue during preparation. Non-phone
operation workers and voice-talk workers have independent native sessions
without this registration. A native account change or lost event stream
invalidates stale prepared worker ownership; the native generation and bridge
epoch also bound reuse. The normal voice turn receipt and cancellation API
remains the transaction owner. Unknown native delivery is never automatically
resent.

A worker can reference the selected main conversation by profile, provider,
native conversation and optional turn ID. The source is the already-published
SessionRuntime projection, not another main-model request: it contains
bounded user-visible assistant text, exact native progress and known terminal
receipts, and explicit delivered resource references, not hidden reasoning or
entire histories. File references are not grants or proof that bytes exist;
existing scoped file and resource verification must authorize openings. No
source CLI wake, model round trip or periodic scan is needed. A partial or
unconfirmed result remains explicitly distinct from a completed turn.

Performance acceptance should compare ordinary high/low and cold/warm
dedicated low on the same device/provider/model. Record final STT, native turn
admission, first assistant/tool, host execution round trip, first TTS and
terminal receipt; report p50/p95 and preserve ordinary controls and concurrent
work. Native voice protocols that automatically run tools must not submit the
same transcript to a second worker. Actual Android performance and native
provider compatibility remain device-acceptance evidence, not inferred from
an HTTP fixture.

### Main-window task projection

An explicit operation worker linked to a main conversation publishes one
compact task card through the existing profile-scoped run directory. Native
admission transaction, actual source key/runtime/turn/revision and native
worker turn receipt correlate the card; a voice-talk worker does not appear
there. An accepted operation may report running, pending approval, cancellation,
or a confirmed native terminal result. The native terminal receipt is retained
with the operation in the same replayable snapshot patch when available. It
is not replaced by an optimistic Idle inference.

Only a stable tool name/status/result, explicit delivered file reference,
phase or terminal response changes this observation: streaming text and tool
chunks do not produce card updates or ordinary chat messages. The complete
worker transcript stays in its native session; opening it uses the original
scoped history and artifact verifier. Source/account/runtime/bridge generation
mismatch removes a stale card from the current directory without destroying
its historical association or reauthorizing an old worker. No worker steps or
results are injected into the ordinary main model's context, and no model
is invoked merely to render a card.
