#!/usr/bin/env python3
"""Run Agclio's shared guest benchmark in the current executor, or compare saved runs."""

import argparse
import hashlib
import json
import math
import os
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PROBE = ROOT / "core-platform/src/test/resources/linux/guest-bench.sh"
EXECUTORS = ("crest", "burrow")  # historical default comparison order
RUN_ENGINES = ("agclio_rt", "agclio_rt_baseline", "crest", "burrow", "root", "proot")
CORE = {"exec_true_ms", "stat_10k_ms", "open_read_close_5k_ms", "fork_pipe_200_ms",
        "tree_walk_ms", "seq_io_mbps", "runtime_cold_ms"}
PATHS = {"stat_10k_ms", "fstat_10k_ms", "open_read_close_5k_ms", "tree_walk_ms"}


def parse_probe(output, mode):
    values = {}
    for line in output.splitlines():
        if not line.startswith("agclio-bench:"):
            continue
        name, raw = line.removeprefix("agclio-bench:").split("=", 1)
        value, unit = raw.split(":")
        if name in values or unit != ("MB/s" if name == "seq_io_mbps" else "ms"):
            raise ValueError(f"指标重复或单位异常：{line}")
        values[name] = float(value)
    required = CORE | {"runtime_cold_python3_ms", "runtime_cold_git_ms"}
    if mode == "c":
        required |= PATHS | {"bind_" + name for name in PATHS}
    elif "fstat_10k_ms" in values:
        raise ValueError("预期 Shell 组，实际运行了 C 探针")
    if missing := required - values.keys():
        raise ValueError(f"缺少指标 {sorted(missing)}，请检查 cc 和探针输出")
    return values


def medians(rounds):
    if len(rounds) != 3 or any(row.keys() != rounds[0].keys() for row in rounds):
        raise ValueError("需要指标一致的三轮记录")
    if any(not math.isfinite(v) or v <= 0 for row in rounds for v in row.values()):
        raise ValueError("存在无效读数")
    return {key: statistics.median(row[key] for row in rounds) for key in rounds[0]}


def snapshot():
    result = {"utc": datetime.now(timezone.utc).isoformat(timespec="seconds")}
    if shutil.which("shizuku"):
        try:
            text = subprocess.check_output(
                ["shizuku", "-c", "dumpsys battery; dumpsys thermalservice | grep 'Thermal Status:'"],
                stderr=subprocess.DEVNULL, timeout=5, text=True)
            for field, name in (("level", "battery_percent"), ("temperature", "battery_tenths_c"),
                                ("Thermal Status", "thermal_status")):
                match = re.search(rf"^\s*{field}:\s*(-?\d+)", text, re.MULTILINE)
                if match:
                    result[name] = int(match[1])
        except (OSError, subprocess.SubprocessError):
            pass  # Optional telemetry. Never persist command output or identifiers.
    return result


def python_samples(work):
    def measure(key, count, operation):
        samples = []
        for _ in range(3):
            start = time.perf_counter()
            for _ in range(count):
                operation()
            samples.append(round((time.perf_counter() - start) * 1000, 2))
        results[key] = {"samples": samples, "median": statistics.median(samples)}

    results = {}
    for label, base in (("tmp", work), ("repo", ROOT)):
        with tempfile.TemporaryDirectory(dir=base, prefix="agclio-bench.") as folder:
            path = os.path.join(folder, "file")
            with open(path, "xb"):
                pass

            def read_once():
                fd = os.open(path, os.O_RDONLY)
                try:
                    os.read(fd, 1)
                finally:
                    os.close(fd)

            with open(path, "rb") as stream:
                descriptor = stream.fileno()
                measure(label + "_stat", 10000, lambda: os.stat(path))
                measure(label + "_fstat", 10000, lambda: os.fstat(descriptor))
                measure(label + "_open", 5000, read_once)

    measure("git_status", 1, lambda: subprocess.check_output(
        ["git", "status", "--porcelain"], cwd=ROOT, timeout=60))
    return results


def collect(executor, work, bind):
    mode = "c" if shutil.which("cc") else "shell"
    if mode == "shell":
        print("未找到 cc，使用 Shell 探针，项目目录仅采集 Python 和 Git 指标。", file=sys.stderr)
    result = dict(executor=executor, repo=subprocess.check_output(
        ["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        kernel=os.uname().release, page_bytes=os.sysconf("SC_PAGE_SIZE"),
        script_sha256=hashlib.sha256(PROBE.read_bytes()).hexdigest(),
        runner_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        work=str(work), bind=str(bind), project=str(ROOT), environment=[])
    result["python_ms"] = python_samples(work)
    rounds = []
    for index in range(3):
        if index:
            time.sleep(3)
        print(f"{executor} · {mode} · {index + 1}/3", file=sys.stderr)
        result["environment"].append(snapshot())
        output = subprocess.check_output(
            ["sh", PROBE, "--work-dir", work, "--bind-dir", bind],
            cwd=ROOT, text=True, timeout=300)
        rounds.append(parse_probe(output, mode))
    result[mode] = {"rounds": rounds, "median": medians(rounds)}
    return result


def compare(folder, engines=EXECUTORS):
    base_engine = engines[0]
    data = {name: json.loads((folder / f"{name}.json").read_text()) for name in engines}
    for name, record in data.items():
        if record["executor"].lower() != name:
            raise ValueError(f"{name}.json 执行器标记不符")
        # Guest uname may be virtualized (e.g. 6.1.0-crest).
        required = ("repo", "page_bytes", "script_sha256", "work", "bind")
        if any(not record.get(key) for key in required):
            raise ValueError(f"{name} 缺少版本或环境信息")
        for key in (*required, "runner_sha256", "project"):
            if record.get(key) != data[base_engine].get(key):
                raise ValueError(f"{name} 的 {key} 与基准执行器不一致")
    modes = [mode for mode in ("c", "shell") if all(mode in d for d in data.values())]
    if not modes:
        raise ValueError("所选执行器没有共同的探针模式，请统一 cc 环境")
    summary = {}
    for mode in modes + ["python_ms"]:
        rows = {}
        for name, record in data.items():
            if mode == "python_ms":
                samples = record[mode]
                if any(len(v["samples"]) != 3 for v in samples.values()):
                    raise ValueError("Python 样本数量不符")
                rounds = [{k: v["samples"][i] for k, v in samples.items()} for i in range(3)]
            else:
                rounds = record[mode]["rounds"]
            rows[name] = medians(rounds)
            if rows[name].keys() != rows[base_engine].keys():
                raise ValueError(f"{mode} 指标不一致，请核对 Node 等运行时")
        summary[mode] = {}
        for metric in rows[base_engine]:
            entry = {k: row[metric] for k, row in rows.items()}
            for target, base in ((name, base_engine) for name in engines[1:]):
                a, b = entry[target], entry[base]
                entry[f"{target}_vs_{base}"] = round(a / b if metric == "seq_io_mbps" else b / a, 3)
            summary[mode][metric] = entry
    return summary


def compare_suite(reports):
    """Summarize repeated reports from the existing guest suite, not host proof."""
    records = [json.loads(path.read_text()) for path in reports]
    if not records:
        raise ValueError("缺少真机报告")
    identity = ("schema", "profile", "page_size", "guest-executor-suite.sh_sha256",
                "guest-bench.sh_sha256", "guest-app-workloads.sh_sha256", "fixture_set_sha256")
    for rec in records:
        if rec.get("schema") != 2 or any(not rec.get(k) or rec[k] == "unknown" for k in identity):
            raise ValueError("缺少新版脚本身份；旧报告继续使用历史比对入口")
        if any(rec[k] != records[0][k] for k in identity):
            raise ValueError("测试脚本、页大小或 profile 不同，不能直接比较")
        if rec.get("executor") not in RUN_ENGINES:
            raise ValueError("不认识的执行器标记")
    out = {"host_identity_verified": False,
           "notice": "仅按guest报告分组；必须另核实真实APP收据与同设备/rootfs/温度/二进制SHA",
           "profile": records[0]["profile"], "page_size": records[0]["page_size"], "engines": {}}
    for engine in sorted({r["executor"] for r in records}):
        rows = [r for r in records if r["executor"] == engine]
        cases = {}
        metrics = {}
        for row in rows:
            for name,status in row.get("checks",{}).items():
                cases.setdefault(name,{}).setdefault(status,0)
                cases[name][status] += 1
            for name,item in row.get("benchmarks",{}).items():
                value = item["value"]
                if not isinstance(value,(int,float)) or not math.isfinite(value) or value <= 0:
                    continue
                metrics.setdefault(name,[]).append((value,item["unit"]))
        stat={}
        for name,items in metrics.items():
            if len(items)!=len(rows) or len({u for _,u in items})!=1:
                continue
            values=sorted(v for v,_ in items)
            # Nearest-rank P95 is only descriptive of these observed samples,
            # not a tail-latency claim for three historical benchmark rounds.
            stat[name]={"n":len(values),"unit":items[0][1],"p50":statistics.median(values),
                        "p95_nearest_rank":values[math.ceil(.95*len(values))-1],"samples":values}
        out["engines"][engine]={"runs":len(rows),"checks":cases,"metrics":stat}
    return out


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=(*RUN_ENGINES, "compare", "compare-suite"), help="当前执行器标签或汇总操作")
    parser.add_argument("--output-dir", type=Path, default=ROOT / "output/linux-executors")
    parser.add_argument("--work-dir", type=Path, default=Path("/tmp"))
    parser.add_argument("--bind-dir", type=Path, default=ROOT)
    parser.add_argument("--engines", nargs="+", choices=RUN_ENGINES, default=list(EXECUTORS),
                        help="历史compare的执行器顺序，第一项为基准")
    parser.add_argument("--suite-report", type=Path, action="append", default=[],
                        help="compare-suite: 可重复指定同一测试批次的guest JSON")
    args = parser.parse_args()
    if args.action == "compare":
        if len(set(args.engines)) != len(args.engines) or len(args.engines)<2:
            parser.error("--engines 需要至少两个不同执行器")
        print(json.dumps(compare(args.output_dir,args.engines), indent=2))
        return
    if args.action == "compare-suite":
        print(json.dumps(compare_suite(args.suite_report), ensure_ascii=False, indent=2))
        return
    path = args.output_dir / f"{args.action}.json"
    if path.exists():
        parser.error(f"{path} 已存在，请为新一批指定 --output-dir")
    data = collect(args.action, args.work_dir.resolve(), args.bind_dir.resolve())
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x") as out:
        json.dump(data, out, indent=2)
        out.write("\n")
    print(path)


if __name__ == "__main__":
    try:
        main()
    except (OSError, subprocess.SubprocessError, ValueError, KeyError) as exc:
        sys.exit(f"测速失败：{exc}")
