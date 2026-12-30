#!/usr/bin/env python3
"""Turns one run's numbers into a markdown table and checks them against a budget.

usage: summarize.py <work dir> <budget file or -> [--expect <metric>=<runs>]... <key=value>...

Each --expect names how many samples a metric must have. A metric with fewer is a failure, so a run that lost
samples cannot pass on the ones that are left.

Each file `<work dir>/<metric>.txt` holds one number per line. The budget file has lines `<metric>.<stat> <limit>`,
where stat is `median` or `p90`, for example `cold_open_ms.p90 3000`. Lines starting with # are comments.
Exit status: 0 all samples present and within budget, 1 a sample is missing, a budget was exceeded or a budgeted
metric has no data.
"""

import math
import os
import sys

LABELS = [
    ("launch_ms", "Process-cold launch to first frame (am start -W TotalTime)", "ms"),
    ("cold_open_ms", "Process-cold open of the long session, tap to bottom", "ms"),
    ("warm3_open_ms", "Warm reopen after 3 s, tap to bottom", "ms"),
    ("warm30_open_ms", "Warm reopen after 30 s, tap to bottom", "ms"),
    ("stream_jank_pct", "Streaming: janky frames", "%"),
    ("stream_p50_ms", "Streaming: frame time p50", "ms"),
    ("stream_p90_ms", "Streaming: frame time p90", "ms"),
    ("stream_p99_ms", "Streaming: frame time p99", "ms"),
    ("scroll_jank_pct", "Scroll up 200 rows: janky frames", "%"),
    ("scroll_p90_ms", "Scroll up 200 rows: frame time p90", "ms"),
    ("load_older_ms", "Load older, tap to new rows", "ms"),
    ("pss_kb", "Memory after open (TOTAL PSS)", "KB"),
]


def percentile(values, p):
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p / 100 * len(ordered)) - 1)]


def stats(values):
    return {"n": len(values), "median": percentile(values, 50), "p90": percentile(values, 90)}


def main():
    work, budget_file = sys.argv[1], sys.argv[2]
    meta = []
    expected = {}
    rest = sys.argv[3:]
    while rest:
        if rest[0] == "--expect":
            name, count = rest[1].split("=", 1)
            expected[name] = int(count)
            rest = rest[2:]
        else:
            meta.append(rest[0].split("=", 1))
            rest = rest[1:]
    results = {}
    for key, _, _ in LABELS:
        path = os.path.join(work, key + ".txt")
        if os.path.exists(path):
            values = [float(line) for line in open(path) if line.strip()]
            if values:
                results[key] = stats(values)

    print("| Item | Value |\n|---|---|")
    for key, value in meta:
        print("| %s | %s |" % (key, value))
    print("\n| Measure | Runs | Median | p90 |\n|---|---|---|---|")
    for key, label, unit in LABELS:
        if key in results:
            r = results[key]
            print("| %s | %d | %.0f %s | %.0f %s |" % (label, r["n"], r["median"], unit, r["p90"], unit))
        else:
            print("| %s | 0 | not measured | not measured |" % label)

    failures = []
    for name, count in sorted(expected.items()):
        have = results[name]["n"] if name in results else 0
        if have < count:
            failures.append("%s: %d of %d runs have a value" % (name, have, count))
    if budget_file != "-":
        for line in open(budget_file):
            line = line.split("#", 1)[0].strip()
            if not line:
                continue
            name, limit = line.split()
            metric, stat = name.rsplit(".", 1)
            if metric not in results:
                failures.append("%s: no data" % name)
            elif results[metric][stat] > float(limit):
                failures.append("%s: %.0f is over the budget of %s" % (name, results[metric][stat], limit))
    if failures:
        print("\nFailed:\n" + "\n".join("- " + f for f in failures))
        sys.exit(1)
    if budget_file != "-":
        print("\nAll budgets met.")


if __name__ == "__main__":
    main()
