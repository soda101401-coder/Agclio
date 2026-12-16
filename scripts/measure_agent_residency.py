#!/usr/bin/env python3
"""Explicit-PID Android memory/CPU snapshots and manual timing marks; emits JSONL."""
import argparse
import json
import re
import subprocess
import time


def adb_shell(serial, *args):
    cmd = ["adb", *([] if serial is None else ["-s", serial]), "shell", *args]
    try:
        result = subprocess.run(cmd, capture_output=True, text=True, timeout=15, check=True)
        return result.stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def memory(raw, pid):
    if not re.search(rf"MEMINFO in pid\s+{pid}\b", raw):
        return {"pss_kib": None, "swap_pss_kib": None}
    pss = re.search(r"TOTAL PSS:\s*(\d+)", raw)
    swap = re.search(r"TOTAL SWAP PSS:\s*(\d+)", raw)
    return {
        "pss_kib": int(pss[1]) if pss else None,
        "swap_pss_kib": int(swap[1]) if swap else None,
    }


def cpu(raw, pid):
    # /proc/PID/stat comm is enclosed in parentheses and may itself contain spaces or ')'.
    head, found, tail = raw.rpartition(")")
    fields = tail.split()
    if not found or not head.startswith(f"{pid} (") or len(fields) <= 19:
        return {"cpu_ticks": None, "start_ticks": None}
    try:
        return {"cpu_ticks": int(fields[11]) + int(fields[12]), "start_ticks": int(fields[19])}
    except ValueError:
        return {"cpu_ticks": None, "start_ticks": None}


def selected_pid(text):
    match = re.fullmatch(r"([A-Za-z0-9_-]+)=([1-9][0-9]{0,9})", text)
    if not match:
        raise argparse.ArgumentTypeError("use a short label=PID, e.g. codex=1234")
    return match[1], int(match[2])


def main():
    arg = argparse.ArgumentParser(description=__doc__)
    arg.add_argument("--serial", help="adb target; never included in output")
    arg.add_argument("--mode", required=True, choices=("memory", "balanced", "fast"))
    arg.add_argument("phase", choices=(
        "cold-start", "first-interactive", "switch-first-start", "switch-first-ready",
        "switch-hot-start", "switch-hot-ready", "restore-start", "restore-ready",
        "idle", "background", "after-reclaim", "switch-series",
    ))
    arg.add_argument("processes", nargs="*", type=selected_pid, metavar="LABEL=PID")
    options = arg.parse_args()
    record = {
        "mode": options.mode,
        "phase": options.phase,
        "host_monotonic_ns": time.monotonic_ns(),
        "processes": [],
    }
    for label, pid in options.processes:
        started = time.monotonic_ns()
        before = cpu(adb_shell(options.serial, "cat", f"/proc/{pid}/stat"), pid)
        mem = memory(adb_shell(options.serial, "dumpsys", "meminfo", str(pid)), pid)
        after = cpu(adb_shell(options.serial, "cat", f"/proc/{pid}/stat"), pid)
        pid_changed = before["start_ticks"] != after["start_ticks"]
        record["processes"].append({
            "label": label, "pid": pid, "sample_monotonic_ns": started,
            "pid_changed_during_sample": pid_changed,
            **(memory("", pid) if pid_changed else mem),
            **(cpu("", pid) if pid_changed else after),
        })
    print(json.dumps(record, separators=(",", ":")))


if __name__ == "__main__":
    main()
