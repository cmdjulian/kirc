#!/usr/bin/env python3
"""Prints Markdown tables (median, min-max) from benchmarks/build/real-compare/results.csv."""
import csv
import statistics
import sys
from collections import OrderedDict

path = sys.argv[1] if len(sys.argv) > 1 else "benchmarks/build/real-compare/results.csv"
groups = OrderedDict()
fails = OrderedDict()
with open(path) as f:
    for r in csv.DictReader(f):
        key = (r["image"], r["case"], r["tool"])
        if r["wall_s"] == "FAIL":
            fails[key] = fails.get(key, 0) + 1
            continue
        groups.setdefault(key, []).append(r)


def col(rows, name, scale=1.0):
    vals = [float(r[name]) / scale for r in rows if r[name] not in ("", "<not counted>")]
    return vals


def fmt(vals, digits=2):
    if not vals:
        return "-"
    med = statistics.median(vals)
    if len(vals) == 1:
        return f"{med:.{digits}f}"
    return f"{med:.{digits}f} ({min(vals):.{digits}f}-{max(vals):.{digits}f})"


cur = None
for (image, case, tool), rows in groups.items():
    if image != cur:
        cur = image
        print(f"\n### {image}\n")
        print("| Case | Tool | Wall s | CPU s (user+sys) | Max RSS MiB | Cycles G | Instr G | IPC | Ctx sw | Out MiB |")
        print("|---|---|---|---|---|---|---|---|---|---|")
    cpu = [float(r["user_s"]) + float(r["sys_s"]) for r in rows]
    ipc = [float(r["instructions"]) / float(r["cycles"]) for r in rows if r["cycles"] and r["instructions"]]
    out = col(rows, "out_bytes", 1024 * 1024)
    print(
        f"| {case} | {tool} | {fmt(col(rows, 'wall_s'))} | {fmt(cpu)} | {fmt(col(rows, 'rss_kb', 1024), 0)} | "
        f"{fmt(col(rows, 'cycles', 1e9), 1)} | {fmt(col(rows, 'instructions', 1e9), 1)} | {fmt(ipc)} | "
        f"{fmt(col(rows, 'ctx_switches'), 0)} | {fmt(out, 1) if out else '-'} |"
    )
for key, n in fails.items():
    print(f"\nFAILED {n}x: {key}")
