#!/usr/bin/env python3

import argparse
import json
import math
import os
from pathlib import Path


PERCENTILES = ("50.0", "90.0", "95.0", "99.0")
SECONDARY_METRICS = ("gc.alloc.rate.norm", "gc.alloc.rate", "gc.count", "gc.time")

# Canonical conversion to nanoseconds per op (for time modes) or ops per second (for throughput)
TIME_UNITS_TO_NS = {
    "ns/op": 1.0,
    "us/op": 1e3,
    "µs/op": 1e3,
    "μs/op": 1e3,
    "ms/op": 1e6,
    "s/op": 1e9,
    "m/op": 60e9,
    "min/op": 60e9,
}

THRPT_UNITS_TO_OPS_S = {
    "ops/ns": 1e9,
    "ops/us": 1e6,
    "ops/µs": 1e6,
    "ops/μs": 1e6,
    "ops/ms": 1e3,
    "ops/s": 1.0,
    "ops/m": 1.0 / 60.0,
    "ops/min": 1.0 / 60.0,
}

ALLOC_NORM_UNITS_TO_BYTES = {
    "B/op": 1.0,
    "KB/op": 1024.0,
    "MB/op": 1024.0 ** 2,
    "GB/op": 1024.0 ** 3,
}


def parse_finite(raw) -> float | None:
    if raw is None:
        return None
    try:
        val = float(raw)
    except (TypeError, ValueError):
        return None
    return val if math.isfinite(val) else None


def benchmark_key(entry: dict) -> str:
    mode = entry.get("mode", "")
    params = entry.get("params") or {}
    base = entry["benchmark"]
    if params:
        formatted = ",".join(f"{k}={v}" for k, v in sorted(params.items()))
        base = f"{base}[{formatted}]"
    return f"{base}::{mode}" if mode else base


def load_results(paths: list[Path], require_gc: bool = False) -> dict[str, dict]:
    results = {}
    for path in paths:
        if not path.is_file():
            raise SystemExit(f"JMH result file not found: {path}")
        entries = json.loads(path.read_text())
        if not isinstance(entries, list) or not entries:
            raise SystemExit(f"JMH result file contains no benchmark entries: {path}")
        for entry in entries:
            key = benchmark_key(entry)
            if key in results:
                raise SystemExit(f"Duplicate benchmark in reports: {key}")
            if require_gc and metric_value(entry, "gc.alloc.rate.norm") is None:
                raise SystemExit(
                    f"Missing required gc.alloc.rate.norm metric for {key} in {path} (ensure -prof gc is enabled)"
                )
            results[key] = entry
    return results


def metric_value(entry: dict, name: str) -> tuple[float, str] | None:
    metric = entry.get("secondaryMetrics", {}).get(name)
    if metric is None:
        return None
    score = parse_finite(metric.get("score"))
    if score is None:
        return None
    return (score, metric.get("scoreUnit", ""))


def percentile_or_none(entry: dict, value: str) -> float | None:
    percentiles = entry.get("primaryMetric", {}).get("scorePercentiles") or {}
    return parse_finite(percentiles.get(value))


def primary_stat(entry: dict) -> tuple[str, float, str, bool]:
    """Return (label, value, unit, higher_is_better) for the benchmark's JMH mode."""
    mode = entry.get("mode", "").lower()
    unit = entry.get("primaryMetric", {}).get("scoreUnit", "")
    if mode == "sample":
        p90 = percentile_or_none(entry, "90.0")
        if p90 is not None:
            return ("p90", p90, unit, False)
    score = parse_finite(entry.get("primaryMetric", {}).get("score"))
    if score is None:
        raise SystemExit(f"Primary metric score is missing or non-finite for {benchmark_key(entry)}")
    higher_is_better = mode == "thrpt"
    return ("score", score, unit, higher_is_better)


def normalize_pair(
    old_val: float, old_unit: str, new_val: float, new_unit: str, higher_is_better: bool, label: str
) -> tuple[float, float, str]:
    if old_unit == new_unit:
        return (old_val, new_val, old_unit)
    table = THRPT_UNITS_TO_OPS_S if higher_is_better else TIME_UNITS_TO_NS
    if old_unit in table and new_unit in table:
        # Convert new_val into old_unit so numbers remain directly comparable in old_unit
        scale = table[new_unit] / table[old_unit]
        return (old_val, new_val * scale, old_unit)
    raise SystemExit(f"Incompatible units for {label}: {old_unit!r} vs {new_unit!r}")


def normalize_secondary_pair(
    old: tuple[float, str] | None, new: tuple[float, str] | None, metric_name: str
) -> tuple[tuple[float, str] | None, tuple[float, str] | None]:
    if old is None or new is None or old[1] == new[1]:
        return (old, new)
    if metric_name == "gc.alloc.rate.norm" and old[1] in ALLOC_NORM_UNITS_TO_BYTES and new[1] in ALLOC_NORM_UNITS_TO_BYTES:
        scale = ALLOC_NORM_UNITS_TO_BYTES[new[1]] / ALLOC_NORM_UNITS_TO_BYTES[old[1]]
        return (old, (new[0] * scale, old[1]))
    raise SystemExit(f"Incompatible units for secondary metric {metric_name}: {old[1]!r} vs {new[1]!r}")


def short_name(key: str) -> str:
    without_mode = key.rsplit("::", 1)[0]
    base, sep, params = without_mode.partition("[")
    parts = base.split(".")
    short = ".".join(parts[-2:]) if len(parts) >= 2 else base
    return f"{short}[{params}" if sep else short


def format_score(metric: dict) -> str:
    score = parse_finite(metric.get("score"))
    if score is None:
        return "N/A"
    err = parse_finite(metric.get("scoreError"))
    if err is None:
        return f"{score:.3f}"
    return f"{score:.3f} ± {err:.3f}"


def summarize(paths: list[Path], require_gc: bool = False) -> str:
    rows = []
    for key, entry in sorted(load_results(paths, require_gc=require_gc).items()):
        metric = entry["primaryMetric"]
        mode = entry.get("mode", "-")
        values = [short_name(key), mode, metric.get("scoreUnit", ""), format_score(metric)]
        for p in PERCENTILES:
            pv = percentile_or_none(entry, p)
            values.append("-" if pv is None else f"{pv:.3f}")
        for name in SECONDARY_METRICS:
            value = metric_value(entry, name)
            values.append("-" if value is None else f"{value[0]:.3f} {value[1]}".strip())
        rows.append(values)
    return markdown_table(
        ["benchmark", "mode", "unit", "score", "p50", "p90", "p95", "p99", *SECONDARY_METRICS],
        rows,
    )


def format_secondary_change(
    before: tuple[float, str] | None, after: tuple[float, str] | None, metric_name: str
) -> str:
    before, after = normalize_secondary_pair(before, after, metric_name)
    if before is None or after is None:
        return "-"
    old_v, unit = before
    new_v, _ = after
    if old_v == 0.0:
        if new_v == 0.0:
            return "0.00%"
        suffix = f" {unit}" if unit else ""
        return f"new ({new_v:+.3f}{suffix})"
    return f"{(new_v - old_v) / old_v * 100:+.2f}%"


def compare(
    before_paths: list[Path],
    after_paths: list[Path],
    threshold_pct: float = 5.0,
    require_gc: bool = False,
) -> str:
    before = load_results(before_paths, require_gc=require_gc)
    after = load_results(after_paths, require_gc=require_gc)
    if before.keys() != after.keys():
        raise SystemExit(
            f"Benchmark sets differ; missing={sorted(before.keys() - after.keys())}, "
            f"added={sorted(after.keys() - before.keys())}"
        )

    threshold_label = f"{threshold_pct:g}%"
    rows = []
    for key in sorted(before):
        old = before[key]
        new = after[key]
        old_mode = old.get("mode", "")
        new_mode = new.get("mode", "")
        if old_mode != new_mode:
            raise SystemExit(f"JMH mode mismatch for {key}: {old_mode} vs {new_mode}")

        old_stat_label, old_raw, old_unit, higher_is_better = primary_stat(old)
        new_stat_label, new_raw, new_unit, _ = primary_stat(new)
        if old_stat_label != new_stat_label:
            raise SystemExit(
                f"Primary statistic mismatch for {key}: {old_stat_label} vs {new_stat_label}"
            )

        old_val, new_val, unit = normalize_pair(
            old_raw, old_unit, new_raw, new_unit, higher_is_better, key
        )
        if old_val == 0.0:
            improvement_str = "0.00%" if new_val == 0.0 else "N/A (0 baseline)"
            meets = "-"
        else:
            improvement = (
                (new_val - old_val) / old_val * 100
                if higher_is_better
                else (old_val - new_val) / old_val * 100
            )
            improvement_str = f"{improvement:+.2f}%"
            meets = (
                f"MEETS {threshold_label}"
                if improvement >= threshold_pct
                else f"BELOW {threshold_label}"
            )

        old_alloc = metric_value(old, "gc.alloc.rate.norm")
        new_alloc = metric_value(new, "gc.alloc.rate.norm")
        alloc_change = format_secondary_change(old_alloc, new_alloc, "gc.alloc.rate.norm")
        rows.append(
            [
                short_name(key),
                f"{old_mode or '-'} ({old_stat_label}, {unit})",
                f"{old_val:.3f}",
                f"{new_val:.3f}",
                improvement_str,
                alloc_change,
                format_secondary_change(
                    metric_value(old, "gc.count"), metric_value(new, "gc.count"), "gc.count"
                ),
                format_secondary_change(
                    metric_value(old, "gc.time"), metric_value(new, "gc.time"), "gc.time"
                ),
                meets,
            ]
        )
    return markdown_table(
        [
            "benchmark",
            "metric",
            "before",
            "after",
            "improvement",
            "allocation change",
            "GC count change",
            "GC time change",
            f"threshold ({threshold_label})",
        ],
        rows,
    )


def markdown_table(headers: list[str], rows: list[list[str]]) -> str:
    lines = ["| " + " | ".join(headers) + " |", "|" + "|".join("---" for _ in headers) + "|"]
    lines.extend("| " + " | ".join(row) + " |" for row in rows)
    return "\n".join(lines) + "\n"


def default_threshold() -> float:
    raw = os.environ.get("PERFO_THRESHOLD_PCT", "5.0")
    try:
        val = float(raw)
    except ValueError as exc:
        raise SystemExit(f"Invalid PERFO_THRESHOLD_PCT value: {raw!r}") from exc
    if not math.isfinite(val):
        raise SystemExit(f"Invalid PERFO_THRESHOLD_PCT value: {raw!r}")
    return val


def main() -> None:
    parser = argparse.ArgumentParser()
    subparsers = parser.add_subparsers(dest="command", required=True)
    summarize_parser = subparsers.add_parser("summarize")
    summarize_parser.add_argument("results", nargs="+", type=Path)
    summarize_parser.add_argument("--require-gc", action="store_true")
    summarize_parser.add_argument("--output", type=Path)
    compare_parser = subparsers.add_parser("compare")
    compare_parser.add_argument("--before", nargs="+", required=True, type=Path)
    compare_parser.add_argument("--after", nargs="+", required=True, type=Path)
    compare_parser.add_argument("--threshold", type=float, default=default_threshold())
    compare_parser.add_argument("--require-gc", action="store_true")
    compare_parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    report = (
        summarize(args.results, require_gc=args.require_gc)
        if args.command == "summarize"
        else compare(
            args.before,
            args.after,
            threshold_pct=args.threshold,
            require_gc=args.require_gc,
        )
    )
    if args.output:
        args.output.write_text(report)
    print(report, end="")


if __name__ == "__main__":
    main()
