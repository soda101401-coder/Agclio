# Native Codex Cloud Thread provider

This is the official Cloud Thread transport, not the legacy `codex cloud` task CLI.
The Rust binary depends directly on OpenAI's Apache-2.0 `codex-cloud-client`
and `codex-http-client` at revision
[8cae463a69ac](https://github.com/openai/codex/commit/8cae463a69aced7705440acaaa9c9cba2d36e056).
No copied wire protocol, web redirects, browser cookies, or new login storage.

## Ownership and integration

- `native/runtime-core` remains the process supervisor. This crate owns only the provider transport.
- Android's `NativeCodexCloudClient` launches an explicitly provisioned binary through
  `RuntimeEnvironment`. Use `RuntimeEnvironments.native(context)` for an Android-native build.
- The existing account owner supplies a valid native Codex bearer token and selected account ID.
  SIWC inference authorization alone is not proof of Cloud authorization. Credentials are supplied
  through a private inherited stdin pipe, never argv, environment, files, logs or a listening server.
- The environment/installer owner supplies the absolute path to the executable. This change does not
  package an Android binary or modify the existing login, Termux/Ubuntu installation, legacy Cloud
  settings page or local Codex app-server.

## Private protocol v1

One UTF-8 JSON request per invocation; close stdin to begin. Output is newline-delimited JSON.
Offline health probe (no credentials or network):

```sh
cd native/codex-cloud
cargo test
printf '%s' '{"operation":{"type":"health"}}' | cargo run --quiet
```

Authenticated envelope: `{"credentials":{"bearer_token":"<provided by account owner>","account_id":"<selected account>"},"operation":{"type":"environments"}}`.
Do not put this envelope into a shell command, logs, or a persisted record.

Operations:

| Type | Parameters |
| --- | --- |
| health | none |
| environments | none |
| models | optional cursor |
| threads | optional cursor, archived |
| start | optional environment_id, model |
| activate | thread_id |
| turns | thread_id, optional cursor |
| items | thread_id, optional turn_id, cursor |
| send | thread_id, message_id, text, optional model, effort |
| interrupt | thread_id, turn_id |
| attach | thread_id |

Unary operations produce one result or error frame. Attach produces an attached frame,
then live event frames, followed by a result (detached) or error. EOF/disconnect does
not mean a turn has completed. The caller must reconcile history on reattach. No automatic
mutation retry: persist the client-generated message ID with its logical message before
send. An unknown outcome requires reconciliation; do not create a new message ID and retry.
Start prepares a thread, which may only become discoverable after first message admission.

The native source exposes account environment selection, model listing, paginated thread and
item history, prewarm, activation, text submissions, interruption and Attach events. This
initial adapter projects selected typed events and item summaries; unrecognized notifications
and server requests are explicit unsupported markers, not approvals or success. Image input, full tool/approval mapping, shared thread access and the app's unified chat-store routing are not implemented. Remote cwd and file paths are display data, not local file paths.

## Build gate

The crate uses the upstream toolchain rather than changing the runtime-core toolchain.
The upstream revision is fixed. This independent crate mirrors the upstream root `[patch]`
tables at that revision because Cargo ignores patch settings in dependency workspaces.
In particular, preserve the paired SQLx core/SQLite driver override needed for the
upstream libsqlite3-sys 0.39.1 dependency; review every override with each revision bump.
Generate and commit the actual Cargo.lock after dependency resolution succeeds:

```sh
cd native/codex-cloud
cargo generate-lockfile
cargo metadata --locked --format-version 1 > /tmp/agclio-codex-cloud-metadata.json
```

These are dependency-resolution operations, not compilation or tests. Do not copy the
upstream workspace lockfile verbatim or fabricate one for the standalone graph. Host compilation, tests and an offline health invocation are the first gate.
Android ARM64 cross-compilation (including native TLS dependencies), APK packaging, authenticated
Cloud connection and unified chat UI mapping are separate gates. Keep legacy Cloud functional
until the new path is verified on-device. Do not auto-fallback from a failed mutation into the
legacy task API.

## Android management integration

Settings > Codex > Cloud Codex now uses the native catalog (saved environments and latest cloud threads, plus paginated read-only history bound to the same account and runtime generation). Legacy tasks are a separate opt-in management page without browser redirects. The native helper resolves the selected runtime's existing official account configuration through the upstream Codex config/login manager, without returning tokens to Android. The helper must be explicitly deployed by the component owner using the runtime-specific deployment below. Native workspace conversation UI is implemented; unified chat-store routing and authenticated device verification remain separate gates. No automatic fallback to legacy tasks or browser.

## Native conversation entry and deployment

The Codex workspace picker opens the same native cloud management page. Selecting a saved environment prepares a separate native Cloud Thread; existing threads support text submission, live Attach, interruption and paged history. No local thread is created. The client persists an account/thread-scoped pending message ID before admission, reconciles against native history and never retries automatically. Live events are not durable history. Unmapped requests are not auto-approved.

An optional Android ARM64 helper may be staged in the existing `rustRuntimeJniDir/arm64-v8a/libagclio_codex_cloud.so` directory using `native/codex-cloud/build-android.sh` after generating and reviewing the Cargo lockfile. Android uses this signed package executable in the native runtime; independent Linux uses the matching guest helper at `~/.local/bin/agclio-codex-cloud`. These paths do not interchange Bionic and glibc binaries. No automatic installation or fallback to an incompatible runtime. The Android build has not been verified. The formal ARM64 release requires the helper and a reviewed, committed Cargo.lock, builds with the crate’s pinned toolchain and verifies the exact helper bytes in the APK. The separate debug workflow still exposes the optional `native_codex_cloud` input. For a local full build, stage the helper alongside the runtime core and local bridge and pass `-PrequireNativeCodexCloud=true -PrustRuntimeJniDir=/absolute/path/to/jniLibs`. A build with the option disabled is not native Cloud acceptance. Guest Linux still requires the separately provisioned glibc helper.
