#!/bin/sh
# Bounded 10s signal and concurrency probe for installed guest runtimes
# (go, node, python3, rustc/cargo). Missing runtimes are reported as "missing".
set -u

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 1
TMPDIR_ROOT=$(mktemp -d /tmp/agclio-rt-sig.XXXXXX) || exit 1
trap 'rm -rf "$TMPDIR_ROOT"' EXIT INT TERM

HAS_TIMEOUT=0
if command -v timeout >/dev/null 2>&1; then
    HAS_TIMEOUT=1
fi

HAS_PIPE_TIMEOUT=0
if [ "$HAS_TIMEOUT" -eq 1 ] && timeout -k 1 1 sh -c ':' 2>/dev/null; then
    HAS_PIPE_TIMEOUT=1
fi

run_sigpipe_probe() {
    pipe_dir=$1
    shift
    # Bound both pipeline stages directly; BusyBox timeout does not own
    # the entire process group of a wrapper shell. POSIX sh reports only
    # the reader status, so capture the producer result separately.
    (timeout -k 1 10 "$@" 2>/dev/null; printf "%s\\n" "$?" >"$pipe_dir/writer-status") |
        timeout -k 1 10 head -c 1 >"$pipe_dir/read-byte"
    [ "$?" -eq 0 ] &&
        [ "$(wc -c <"$pipe_dir/read-byte")" -eq 1 ] &&
        [ "$(cat "$pipe_dir/writer-status" 2>/dev/null)" = 42 ]
}

run_bounded() {
    secs=$1
    shift
    if [ "$HAS_TIMEOUT" -eq 1 ]; then
        timeout "$secs" "$@"
        return $?
    fi
    "$@" &
    cmd_pid=$!
    (
        sleep "$secs"
        kill -TERM "$cmd_pid" 2>/dev/null || :
        sleep 1
        kill -KILL "$cmd_pid" 2>/dev/null || :
    ) &
    wd_pid=$!
    wait "$cmd_pid"
    rc=$?
    kill "$wd_pid" 2>/dev/null || :
    wait "$wd_pid" 2>/dev/null || :
    return "$rc"
}

wait_ready_and_term() {
    ready_file=$1
    wrapper_pid=$2
    ticks=0
    while [ ! -s "$ready_file" ] && [ "$ticks" -lt 80 ]; do
        sleep 0.1 2>/dev/null || sleep 1
        ticks=$((ticks + 1))
    done
    if [ ! -s "$ready_file" ]; then
        kill -KILL "$wrapper_pid" 2>/dev/null || :
        return 1
    fi
    target_pid=$(cat "$ready_file" 2>/dev/null | tr -cd '0-9')
    if [ -n "$target_pid" ]; then
        kill -TERM "$target_pid" 2>/dev/null || :
    else
        kill -TERM "$wrapper_pid" 2>/dev/null || :
    fi
    return 0
}

report() {
    printf '%s=%s\n' "$1" "$2"
}

# --- Go: GOMAXPROCS=2 + SIGTERM ---
if command -v go >/dev/null 2>&1; then
    go_dir="$TMPDIR_ROOT/go"
    mkdir -p "$go_dir"
    cat >"$go_dir/main.go" <<'EOF'
package main

import (
	"fmt"
	"os"
	"os/signal"
	"runtime"
	"strconv"
	"sync"
	"syscall"
)

func main() {
	runtime.GOMAXPROCS(2)
	var wg sync.WaitGroup
	ch := make(chan int, 2)
	for i := 1; i <= 2; i++ {
		wg.Add(1)
		go func(v int) {
			defer wg.Done()
			ch <- v * 10
		}(i)
	}
	wg.Wait()
	close(ch)
	sum := 0
	for v := range ch {
		sum += v
	}
	if sum != 30 {
		os.Exit(2)
	}
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM)
	if len(os.Args) > 1 {
		_ = os.WriteFile(os.Args[1], []byte(strconv.Itoa(os.Getpid())+"\n"), 0600)
	}
	<-sig
	fmt.Println("CAUGHT_SIGTERM")
}
EOF
    if run_bounded 10 go build -o "$go_dir/probe" "$go_dir/main.go" >/dev/null 2>&1; then
        ready="$go_dir/ready"
        out="$go_dir/out"
        GOMAXPROCS=2 run_bounded 10 "$go_dir/probe" "$ready" >"$out" 2>/dev/null &
        pid=$!
        if wait_ready_and_term "$ready" "$pid" && wait "$pid" && grep -q "CAUGHT_SIGTERM" "$out" 2>/dev/null; then
            report "go-gomaxprocs-sigterm" "pass"
        else
            wait "$pid" 2>/dev/null || :
            report "go-gomaxprocs-sigterm" "fail"
        fi
    else
        report "go-gomaxprocs-sigterm" "fail"
    fi
else
    report "go-gomaxprocs-sigterm" "missing"
fi

# --- Node.js: SIGTERM + SIGPIPE ---
if command -v node >/dev/null 2>&1; then
    node_dir="$TMPDIR_ROOT/node"
    mkdir -p "$node_dir"
    ready="$node_dir/ready"
    out="$node_dir/out"
    run_bounded 10 node -e '
const fs = require("fs");
process.on("SIGTERM", () => {
  process.stdout.write("CAUGHT_SIGTERM\n");
  process.exit(0);
});
fs.writeFileSync(process.argv[1], String(process.pid) + "\n");
setTimeout(() => process.exit(3), 8000);
' "$ready" >"$out" 2>/dev/null &
    pid=$!
    if wait_ready_and_term "$ready" "$pid" && wait "$pid" && grep -q "CAUGHT_SIGTERM" "$out" 2>/dev/null; then
        report "node-sigterm" "pass"
    else
        wait "$pid" 2>/dev/null || :
        report "node-sigterm" "fail"
    fi

    # SIGPIPE / EPIPE handling when stdout pipe closes early.
    if [ "$HAS_PIPE_TIMEOUT" -ne 1 ]; then
        report "node-sigpipe" "missing"
    elif run_sigpipe_probe "$node_dir" node -e '
const chunk = "x".repeat(65536);
process.stdout.on("error", (err) => {
  process.exit(err && err.code === "EPIPE" ? 42 : 2);
});
for (let i = 0; i < 64; i++) process.stdout.write(chunk);
'; then
        report "node-sigpipe" "pass"
    else
        report "node-sigpipe" "fail"
    fi
else
    report "node-sigterm" "missing"
    report "node-sigpipe" "missing"
fi

# --- Python 3: SIGTERM + multiprocessing ---
if command -v python3 >/dev/null 2>&1; then
    py_dir="$TMPDIR_ROOT/py"
    mkdir -p "$py_dir"
    ready="$py_dir/ready"
    out="$py_dir/out"
    run_bounded 10 python3 -c '
import os, signal, sys, time
def handler(signum, frame):
    print("CAUGHT_SIGTERM", flush=True)
    sys.exit(0)
signal.signal(signal.SIGTERM, handler)
with open(sys.argv[1], "w") as f:
    f.write(f"{os.getpid()}\n")
time.sleep(8)
sys.exit(3)
' "$ready" >"$out" 2>/dev/null &
    pid=$!
    if wait_ready_and_term "$ready" "$pid" && wait "$pid" && grep -q "CAUGHT_SIGTERM" "$out" 2>/dev/null; then
        report "python3-sigterm" "pass"
    else
        wait "$pid" 2>/dev/null || :
        report "python3-sigterm" "fail"
    fi

    if run_bounded 10 python3 -c '
import multiprocessing as mp

def worker(val, conn):
    conn.send(val * 3)
    conn.close()

if __name__ == "__main__":
    p1_r, p1_w = mp.Pipe(duplex=False)
    p2_r, p2_w = mp.Pipe(duplex=False)
    procs = [
        mp.Process(target=worker, args=(7, p1_w)),
        mp.Process(target=worker, args=(11, p2_w)),
    ]
    for p in procs:
        p.start()
    p1_w.close()
    p2_w.close()
    total = p1_r.recv() + p2_r.recv()
    for p in procs:
        p.join(5)
    assert all(p.exitcode == 0 for p in procs)
    assert total == 54
' >/dev/null 2>&1; then
        report "python3-multiprocessing" "pass"
    else
        report "python3-multiprocessing" "fail"
    fi
else
    report "python3-sigterm" "missing"
    report "python3-multiprocessing" "missing"
fi

# PTY Ctrl-C checks guest job control, not the Android input path.
if ! command -v python3 >/dev/null 2>&1 || [ ! -f "$SCRIPT_DIR/guest-pty-interrupt.py" ] ||
    ! command -v stty >/dev/null 2>&1; then
    report "pty-foreground-sigint" "missing"
elif run_bounded 10 python3 "$SCRIPT_DIR/guest-pty-interrupt.py"; then
    report "pty-foreground-sigint" "pass"
else
    report "pty-foreground-sigint" "fail"
fi

# --- Rust (rustc / cargo): thread + SIGPIPE / SIGTERM ---
if command -v rustc >/dev/null 2>&1; then
    rs_dir="$TMPDIR_ROOT/rust"
    mkdir -p "$rs_dir"
    cat >"$rs_dir/main.rs" <<'EOF'
use std::env;
use std::fs;
use std::io::{self, Write};
use std::thread;
use std::time::Duration;

fn main() {
    let mode = env::args().nth(1).unwrap_or_default();
    if mode == "thread-sigpipe" {
        let handle = thread::spawn(|| 21 * 2);
        let val = handle.join().expect("thread join");
        if val != 42 {
            std::process::exit(2);
        }
        let buf = vec![b'R'; 65536];
        let mut out = io::stdout();
        for _ in 0..64 {
            if let Err(e) = out.write_all(&buf) {
                if e.kind() == io::ErrorKind::BrokenPipe {
                    std::process::exit(42);
                }
                std::process::exit(3);
            }
        }
        std::process::exit(0);
    }
    if mode == "sigterm" {
        if let Some(path) = env::args().nth(2) {
            let _ = fs::write(path, format!("{}\n", std::process::id()));
        }
        thread::sleep(Duration::from_secs(8));
        std::process::exit(4);
    }
    std::process::exit(5);
}
EOF
    if run_bounded 10 rustc -O "$rs_dir/main.rs" -o "$rs_dir/probe" >/dev/null 2>&1; then
        if [ "$HAS_PIPE_TIMEOUT" -ne 1 ]; then
            report "rust-thread-sigpipe" "missing"
        elif run_sigpipe_probe "$rs_dir" "$rs_dir/probe" thread-sigpipe; then
            report "rust-thread-sigpipe" "pass"
        else
            report "rust-thread-sigpipe" "fail"
        fi

        ready="$rs_dir/ready"
        run_bounded 10 "$rs_dir/probe" sigterm "$ready" >/dev/null 2>&1 &
        pid=$!
        if wait_ready_and_term "$ready" "$pid"; then
            wait "$pid"
            rc=$?
            # SIGTERM terminates the process with 128 + 15 = 143 (or 0 if caught)
            if [ "$rc" -eq 143 ] || [ "$rc" -eq 0 ]; then
                report "rust-sigterm" "pass"
            else
                report "rust-sigterm" "fail"
            fi
        else
            wait "$pid" 2>/dev/null || :
            report "rust-sigterm" "fail"
        fi
    else
        report "rust-thread-sigpipe" "fail"
        report "rust-sigterm" "fail"
    fi
    if command -v cargo >/dev/null 2>&1 && run_bounded 10 cargo --version >/dev/null 2>&1; then
        report "cargo-version" "pass"
    else
        report "cargo-version" "missing"
    fi
else
    report "rust-thread-sigpipe" "missing"
    report "rust-sigterm" "missing"
    if command -v cargo >/dev/null 2>&1; then
        report "cargo-version" "fail"
    else
        report "cargo-version" "missing"
    fi
fi

printf '%s\n' 'agclio-runtime-signals=complete'
