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
- Android resolves its packaged helper through the runtime environment. Independent Linux installations provision the executable under the guest HOME as described below.

## Private protocol v1

One UTF-8 JSON request per invocation; close stdin to begin. Output is newline-delimited JSON.
Offline health probe (no credentials or network):

```sh
cd native/codex-cloud
cargo test --locked
printf '%s' '{"operation":{"type":"health"}}' | cargo run --locked --quiet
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
When updating the upstream revision, run `Native Codex Cloud check` on GitHub Actions to resolve the standalone graph. Its `native-codex-cloud-lock` artifact is retained independently of host and Android compilation. Review and commit the generated lock. The underlying commands are:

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

The formal ARM64 APK requires the reviewed Cargo.lock and packages the Android Bionic helper as `lib/arm64-v8a/libagclio_codex_cloud.so`. The build uses NDK 28.2.13676358 and Rust 1.99.1. Android builds vendor OpenSSL from the locked Cargo graph and use the NDK for OpenSSL, bundled SQLite and other native dependencies. The Linux jobs use the host OpenSSL development libraries. For a local ARM64 build, stage the helper alongside Runtime Core and Local Bridge with `native/codex-cloud/build-android.sh`, and pass `-PrequireNativeCodexCloud=true -PrustRuntimeJniDir=/absolute/path/to/jniLibs`. The debug preview exposes the optional `native_codex_cloud` input.

For independent Linux, use the `native-codex-cloud-linux-<arch>-glibc` artifact for the guest architecture. Extract it and install the executable at `~/.local/bin/agclio-codex-cloud` inside that guest with mode `0755`. The workflow builds against Ubuntu 24.04 glibc. Before deployment, check that the guest satisfies the binary's glibc symbol requirements with `readelf --version-info`, then run the offline health probe in the guest. The Android ELF is built against Bionic and is packaged for Android.
