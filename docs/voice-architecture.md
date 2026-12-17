# `:core-voice` Architecture

`:core-voice` is a self-contained Android library module (`namespace = "ai.antigem.core.voice"`, `minSdk = 35`) that provides speech-to-text dictation, message read-aloud, and full-duplex Voice Mode for Agclio without coupling to UI frameworks or specific agent transports.

## Module Boundaries

- **Models & Preferences** (`VoiceModels.kt`, `VoicePreferences.kt`, `VoiceCredentialStore.kt`): Serializable `VoiceSettings`, reactive `StateFlow` state holders, and Android Keystore `AndroidKeyStore` AES-256-GCM credential storage with per-slot and endpoint AAD binding.
- **Audio & DSP** (`DuplexAudioEngine.kt`, `WavEncoder.kt`): Full-duplex `AudioRecord` (`VOICE_COMMUNICATION`, 20ms mono PCM16 frames) + guarded hardware `AcousticEchoCanceler`, `NoiseSuppressor`, `AutomaticGainControl` + low-latency `AudioTrack` (`USAGE_VOICE_COMMUNICATION`, `PERFORMANCE_MODE_LOW_LATENCY`) with instant `flushPlayback()` (`pause`/`flush`/`play`), `AudioFocusRequest` (`AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`), system-managed routing unless audio settings access is already granted, and explicit shutdown on focus loss.
- **Text Filtering** (`SpeakableTextFilter.kt`): Strips fenced code blocks (including unclosed streaming fences), Markdown syntax, URLs, and table dividers, then segments output into natural sentences across English and CJK punctuation for incremental streaming TTS.
- **Protocol Clients** (`OpenAiAudioClient.kt`, `OpenAiRealtimeClient.kt`, `GeminiLiveClient.kt`):
  - `OpenAiAudioClient`: Multipart `/audio/transcriptions` and streaming 24kHz PCM16 `/audio/speech`.
  - `OpenAiRealtimeClient`: GA WebSocket (`<baseUrl>?model=<model>`, `Authorization: Bearer`, no `OpenAI-Beta` header) with `type: "realtime"`, `output_modalities: ["audio"]`, 24kHz PCM, and `server_vad` barge-in (`interrupt_response`).
  - `GeminiLiveClient`: `BidiGenerateContent` v1beta WebSocket sending `setup` (`models/gemini-3.8-live`, `AUDIO`, `START_OF_ACTIVITY_INTERRUPTS`, input/output transcriptions), streaming 16kHz PCM via `realtimeInput.audio`, playing 24kHz PCM from `serverContent.modelTurn.parts[].inlineData`, and flushing immediately on `serverContent.interrupted == true`.
  - `AgyVoiceClient`: Antigravity Hub native WebSocket (`ws(s)://<hub>/voice/ws`, subprotocol `jetski-voice-proto`) with minimal proto3 wire encoding/decoding for `VoiceClientMessage` / `VoiceServerMessage` (16kHz PCM upstream, 24kHz PCM downstream, session status, interim/final transcripts, and `ClearAudio` barge-in).
- **Controllers** (`VoiceDictationController.kt`, `VoiceReadAloudController.kt`, `VoiceModeSessionController.kt`): Lifecycle-safe controllers exposing `StateFlow` UI state for input dictation, per-message TTS, and four Voice Mode engines (`AGENT_CASCADED`, `AGY_NATIVE`, `OPENAI_REALTIME`, `GEMINI_LIVE`).
- **System offline speech** (`LocalSpeechModelManager.kt`): On-device support checks, explicit model downloads and `VoiceDictationController` share one BCP 47 language selection and recognition intent. Android manages storage, validation and installation; no APK inference runtime, archive download, microphone use during selection or fallback to an online recognizer. Only an installed matching language or Android's download-success callback is ready. Scheduled or untracked requests require rechecking on return. An explicit download outlives the screen; the manager keeps only the application-context recognizer while in flight and rejects late callbacks by owner identity.
- **Legacy files** (`LegacySpeechFiles.kt`): Prior SenseVoice, Silero, TEN-VAD and Kokoro files under `filesDir/voice_models` remain user-removable caches only; they do not install Android language packs.

## Shared chat path

Dictation edits the existing text draft, never an audio attachment. The foreground conversation, workspace, provider, account/profile, runtime and current draft must still match. Normal send and cascaded Agent voice use the same ChatViewModel text dispatch (native AGY, Claude Code, OpenCode, Codex, DSH; ACP provider; Paseo). This is not a promise of native audio input by a chat model. Realtime and Live are explicitly selected independent connections. System read-aloud uses the device's installed non-network TTS voice, not the recognition language pack.

## Voice Mode Pipelines

1. **Agent Cascaded (`AGENT_CASCADED`)**: Captures user speech via `VoiceDictationController` (strictly on-device `SpeechRecognizer` or OpenAI-compatible STT with optional silence auto-send), dispatches finalized prompts to the Agclio coding agent via `onDispatchAgentPrompt`, incrementally filters streaming agent output via `SpeakableTextFilter`, and plays completed sentences through `VoiceReadAloudController`. Calling `interrupt()` immediately stops TTS, triggers `onInterruptAgent()`, and returns to `LISTENING`.
2. **OpenAI Realtime (`OPENAI_REALTIME`)**: Runs `DuplexAudioEngine` at 24kHz/24kHz with hardware AEC and streams frames bidirectionally over `OpenAiRealtimeClient`. Server-side `input_audio_buffer.speech_started` flushes `AudioTrack` immediately for barge-in.
3. **Gemini Live (`GEMINI_LIVE`)**: Runs `DuplexAudioEngine` at 16kHz capture / 24kHz playback with hardware AEC and streams frames over `GeminiLiveClient`. Incoming `serverContent.interrupted == true` flushes `AudioTrack` immediately.
