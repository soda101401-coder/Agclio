# Android-native GitHub CLI feasibility (not an APK component)

The APP-owned checkpoint Git binary and the Agent's Git/gh package have different
execution ABIs. The shared gh credential and config owner remains the selected
runtime. There is deliberately no new credential store, runtime probe, auth gate,
APK dependency or default download here.

## Official source experiment

- Upstream: [github.com/cli/cli v2.108.0](https://github.com/cli/cli/tree/2f28d66fec4786d7e0fe6e549407932b73435b81),
  exact revision and build toolchain in `lock.json`. Upstream gh is MIT; the
  compiled product also includes Go and third-party module licenses. This is
  not a distribution package or complete third-party notices bundle.
- Use the exact official Go 1.27.5 release (verify the SHA-256 in the lock) and
  Android NDK r28c. After fetching the locked source into a clean working tree:

  ```sh
  native/host-gh/build.sh /tmp/cli "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin" /tmp/libagclio_gh.so 2
  ```

  The actual experiment built the upstream `./cmd/gh` with Android arm64, cgo,
  external NDK API 28 linker and 16 KiB max-page-size. Exit 0; 42,671,712 bytes
  (40.7 MiB, gzip 14,205,223 bytes); 154 linked Go dependency modules. The
  artifact was ARM64 ELF PIE with `/system/bin/linker64`, all four PT_LOAD
  alignments 0x4000, no writable+executable LOAD, no RPATH/RUNPATH and only
  `liblog.so`, `libdl.so`, `libc.so` DT_NEEDED. Local experimental ELF SHA-256:
  `7ce5fe14465520ed3b99c48b7da91bc1f72a6abb21592a5510d3548a46fcb4eb`.
  This is a local build receipt, not a prebuilt release lock. It does not prove
  Android execution, 16 KiB runtime behavior, or network/auth on a real device.

- A full gh binary would add about 43 MB uncompressed before any extra support
  programs. It would not supply a full network Git implementation, SSH client,
  credential helper or secure keyring service. Avoid duplicating the entire
  Linux tool installation solely for the APP's existing GitHub read requests.

## Why the existing auth route remains authoritative

`AgentPersistentStorage.hostGhConfigDir` and guest `GH_CONFIG_DIR` map to one
physical profile's `xdg/config/gh`. However, that directory is **not** necessarily
an entire credential store: upstream `AuthConfig.ActiveToken` resolves the
native profile file/env, active user and OS keyring; `ActiveTokenWithRefresh`
adds refresh and locked persistence. The official go-gh SDK's `TokenForHost`
reads file/env and shells out to `gh auth token --secure-storage` for keyring.
A second YAML reader or file-only API client would not be equivalent to this
native command, especially for a guest DBus keyring, account switches or
refreshable credentials. API host overrides are also native configuration.

`GitHubManager` uses the selected environment's gh for login, logout, account
status, `auth setup-git`, and repository API operations. `GitHubCiHost` uses
that same runtime profile and supports bounded read-only API calls; it clears
ambient token overrides, does not export a token, and checks the selected
owner before/after the real request. `GitHubNetworkHelper.apiClient` is an
Android HTTP transport used for public release metadata, **not** a native gh
auth resolver. Rust's existing GitHub release HTTP clients are also public
metadata paths. Thus a host HTTP request cannot merely replace gh without a
new auth owner; keep the guest's actual authentication and API path.

`gh auth setup-git` writes the caller's executable path in the credential
helper. Running it with `/data/.../libagclio_gh.so` would risk replacing a real
working Linux `gh` helper with an Android ABI executable. The current guest
setup stays authoritative; no host login/refresh or helper rewrite is added.

Android Go 1.27.5 uses `/system/etc/security/cacerts` and the platform/user CA
locations from its `crypto/x509/root_linux.go`. Modern APEX/system trust access
and app policy must still be verified on Android before a future migration.
If an explicit trust bundle becomes necessary, reuse the APP's existing
Android system-root policy; never disable TLS, change the OS CA store or route
private API authorization through download mirrors.

## Fixture

`profile_fixture.py /path/to/gh` runs only a disposable, synthetic file-backed
profile and localhost TLS server (OpenSSL, Python and Git). It can exercise
an exact same-source Linux build without a real GitHub token/account. It
checks profile isolation, TLS verification, actual Git helper path and
credential retrieval, and no keyring credential being invented. It never
invokes real login, leaves the user's profile untouched, and does not install
CA certificates. Android execution and access to an actual guest keyring
remain unverified. This is an opt-in development test, not a runtime gate.

Actual same-revision Linux build for the fixture:

```sh
cd /tmp/cli
GOOS=linux GOARCH=amd64 CGO_ENABLED=0 GOTOOLCHAIN=local go build -p 2 -mod=readonly -trimpath \
  -ldflags='-s -w -X github.com/cli/cli/v2/internal/build.Version=2.108.0 -X github.com/cli/cli/v2/internal/build.Date=2026-12-16' \
  -o /tmp/gh-linux-fixture ./cmd/gh
# From the Agclio repository:
python3 native/host-gh/profile_fixture.py /tmp/gh-linux-fixture
```

The actual same-source fixture exited 0 with all four checks passing. The
Android build script was run again using the independently generated Go build
cache and produced the exact same ELF SHA-256 above. This does not establish
cross-machine reproducibility or Android runtime support.
