#!/usr/bin/env python3
"""Minimal on-device CLI baseline benchmark for Agclio startup diagnostics.

Measures native CLI process spawn -> protocol initialize latency directly on the
device (without model network calls) so Agclio overhead can be isolated from CLI
startup time using logcat tags:
  [AppStartupTiming], [RustHostTiming], [AgyHubTiming],
  [CodexTiming], [OpenCodeTiming], [PaseoTiming]
"""
import argparse
import json
import shutil
import subprocess
import sys
import time


def bench_codex(runs: int) -> None:
    binary = shutil.which("codex")
    if not binary:
        print("codex: not found in PATH")
        return
    version = subprocess.run([binary, "--version"], capture_output=True, text=True)
    print(f"codex binary={binary} version={version.stdout.strip() or version.stderr.strip()}")
    for i in range(1, runs + 1):
        t0 = time.perf_counter()
        proc = subprocess.Popen(
            [binary, "app-server"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            bufsize=1,
        )
        t_spawn = time.perf_counter()
        req = {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {"clientInfo": {"name": "agclio-bench", "version": "0.1.0"}},
        }
        assert proc.stdin and proc.stdout
        proc.stdin.write(json.dumps(req) + "\n")
        proc.stdin.flush()
        line = proc.stdout.readline()
        t_init = time.perf_counter()
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
        t_exit = time.perf_counter()
        ok = False
        try:
            ok = "result" in json.loads(line)
        except Exception:
            pass
        print(
            f"  run={i} ok={ok} spawn_ms={(t_spawn - t0) * 1000:.1f} "
            f"init_ms={(t_init - t0) * 1000:.1f} exit_ms={(t_exit - t_init) * 1000:.1f}"
        )


def bench_version_only(name: str, runs: int) -> None:
    binary = shutil.which(name)
    if not binary:
        print(f"{name}: not found in PATH")
        return
    for i in range(1, runs + 1):
        t0 = time.perf_counter()
        res = subprocess.run([binary, "--version"], capture_output=True, text=True)
        elapsed_ms = (time.perf_counter() - t0) * 1000
        out = (res.stdout.strip() or res.stderr.strip()).splitlines()
        summary = out[0] if out else ""
        print(f"  {name} run={i} code={res.returncode} elapsed_ms={elapsed_ms:.1f} out={summary!r}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Agclio native CLI startup baseline benchmark")
    parser.add_argument("--runs", type=int, default=3, help="Number of runs per CLI (default: 3)")
    args = parser.parse_args()
    bench_codex(args.runs)
    for cli in ("claude", "opencode", "gemini"):
        bench_version_only(cli, args.runs)
    print(
        "\nCompare against Agclio on-device logcat:\n"
        "  adb logcat -s MainActivity RustLocalBridge LocalServerManager "
        "RustCodexRuntime RustOpenCodeRuntime RustPaseoRuntime | "
        "grep -E 'Timing\\]'"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
