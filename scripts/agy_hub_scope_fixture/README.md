# AGY Hub session-scoped MCP probe

This is an **inert protocol fixture**, not phone automation or a production registration. It uses the official AGY Hub binary and an empty temporary HOME/project. It never runs a model, signs into an account, uses the phone, or changes the user's AGY configuration by default. The script does not itself send model messages, even in its optional manual-canary mode.

## Run

Download the official CLI using the [Antigravity getting-started guide](https://antigravity.google/docs/getting-started/?tab=cli) and verify the platform release manifest checksum. Pass the actual binary path. Python 3.10+ and local loopback/socket/process support are sufficient; no Python dependencies are required.

```sh
python3 scripts/agy_hub_scope_fixture/agy_hub_scope_fixture.py /path/to/agy
python3 scripts/agy_hub_scope_fixture/agy_hub_scope_fixture.py /path/to/agy --transport stdio
```

Each run starts its own native `--hub`, uses only synthetic headers and inert `probe_echo`, and stops its own process on exit. It writes `result.json` and `wire.jsonl` into the printed temporary fixture directory. Do not commit generated logs, native conversation databases, discovery credentials, account data, or downloaded binaries.

The global MCP positive control must reach READY and perform real discovery. Two separately created native cascades use the **same** per-session server name `fixture_session`, with distinct HTTP endpoints or stdio arguments. StartCascade and native WarmUpAgentProcess must succeed; each GetCascadeTrajectory response must contain its own exact server spec, not the other's. If the positive controls fail, the script exits nonzero. A successful run with `registrationObserved: false` or `scopeVerified: false` is not a working scoped phone integration.

## Observations, 2026-12-30

Verified official Linux x64 CLI **1.6.6** and its embedded native Hub **2.43.0**. Both final unauthenticated fixture baselines passed:

| Transport | Real global discovery events | Per-session alpha / beta events | Native App-tool RPC |
| --- | ---: | ---: | --- |
| HTTP | 8 | 0 / 0 | gRPC status 9 |
| stdio | 10, including subprocess starts | 0 / 0 | gRPC status 9 |

Both cascades had exact spec echo with no foreign spec echoed. Warmup was not proof of per-session registration or actual tool execution. A separate isolated HTTP probe confirmed synthetic headers persisted as plaintext in their respective native conversation DBs. Plain header placeholders `$VAR`, `${VAR}`, and `${env:VAR}` were transmitted literally, without environment interpolation. Native stdio inherited Hub environment variables, but its explicitly configured placeholder remained literal. Never put a privileged phone grant in CustomAgentSpec, on-disk config, or a shared Hub environment. The ordinary native MCP HTTP discovery request did not contain an authenticated cascade or turn identity.

## Required next test (explicitly authorized test account only)

Run the same HTTP fixture with `--prepare-model-canary`. It pauses while the tester signs into **this isolated Hub only**, then creates two fresh synthetic cascades. It prints their identifiers and waits; it does not invoke the model. Only after separate authorization for two small model turns, send each exact cascade one prompt through the native Hub:

- Alpha: “Call only fixture_session/probe_echo with marker alpha. Do not use fixture_global, terminal, or other tools. If unavailable, report it.”
- Beta: the same request with marker beta.

The HTTP mock captures the synthetic call, JSON-RPC ID, header names and snapshots of both native cascades at ingress. Check the same-name server remains session-local, each call arrives only at its own endpoint, and the native call/execution identity is actually present and can be bound to the exact active owner and turn. Repeat with overlapping work, cancellation and stale replay before considering production. A caller-controlled ID or matching UI focus is not authenticated proof.

For a nonsecret per-session registration locator, a candidate is direct Unix-socket transport with OS peer credentials validated against the actual native Hub/agent process identity and generation, plus exact native turn evidence. The current sandbox refused AF_UNIX; this needs an authorized target test. A stdio helper's parent PID alone is insufficient because a normal terminal command may be able to launch the same helper.

Only after those tests establish the real native owner/turn binding should the AGY adapter reuse the existing Rust scoped device execution and retire its legacy main-display route. Keep unrelated native MCP, skills, plugins and the explicitly selected ACP mode intact.
