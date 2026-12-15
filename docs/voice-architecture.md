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
- **Controllers** (`VoiceDictationController.kt`, `VoiceReadAloudController.kt`, `VoiceModeSessionController.kt`): Lifecycle-safe controllers exposing `StateFlow` UI state for input dictation, per-message TTS, and three Voice Mode engines (`AGENT_CASCADED`, `OPENAI_REALTIME`, `GEMINI_LIVE`).
- **Optional Local Speech Models** (`LocalSpeechModelManager.kt`): Catalog and on-demand downloader for optional on-device artifacts (SenseVoice Small int8, Silero VAD, TEN-VAD, Kokoro-82M multi-lang int8) stored under app-private `filesDir/voice_models`. Downloads are storage only; no model runtime is bundled.

## Voice Mode Pipelines

1. **Agent Cascaded (`AGENT_CASCADED`)**: Captures user speech via `VoiceDictationController` (strictly on-device `SpeechRecognizer` or OpenAI-compatible STT with optional silence auto-send), dispatches finalized prompts to the Agclio coding agent via `onDispatchAgentPrompt`, incrementally filters streaming agent output via `SpeakableTextFilter`, and plays completed sentences through `VoiceReadAloudController`. Calling `interrupt()` immediately stops TTS, triggers `onInterruptAgent()`, and returns to `LISTENING`.
2. **OpenAI Realtime (`OPENAI_REALTIME`)**: Runs `DuplexAudioEngine` at 24kHz/24kHz with hardware AEC and streams frames bidirectionally over `OpenAiRealtimeClient`. Server-side `input_audio_buffer.speech_started` flushes `AudioTrack` immediately for barge-in.
3. **Gemini Live (`GEMINI_LIVE`)**: Runs `DuplexAudioEngine` at 16kHz capture / 24kHz playback with hardware AEC and streams frames over `GeminiLiveClient`. Incoming `serverContent.interrupted == true` flushes `AudioTrack` immediately.
