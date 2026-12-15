#!/usr/bin/env python3

import argparse
import sys
from pathlib import Path

import jmh_report
import profile_report


def reports(run: Path) -> list[Path]:
    return sorted(run.glob("*/measure/jmh-result.json"))


def read_metadata(meta_path: Path) -> dict[str, str]:
    if not meta_path.is_file():
        return {}
    parsed = {}
    for line in meta_path.read_text(errors="replace").splitlines():
        if "=" not in line:
            break
        k, _, v = line.partition("=")
        parsed[k] = v
    return parsed


def read_run_metadata(run: Path) -> dict[str, str]:
    for meta in sorted(run.glob("*/measure/metadata.txt")):
        return read_metadata(meta)
    return {}


def profile_key(run: Path, collapsed: Path) -> tuple[str, str, str, bool]:
    """Key a collapsed profile by (group, mode, benchmark_subdir, is_focused)."""
    rel = collapsed.relative_to(run)
    parts = rel.parts
    group = parts[0] if len(parts) > 0 else ""
    mode = parts[1] if len(parts) > 1 else ""
    # parts[2] is "profiles"; parts[3:-1] is the JMH benchmark subdir (if any)
    sub = "/".join(parts[3:-1]) if len(parts) > 4 else ""
    is_focused = collapsed.stem.endswith("-focused")
    return (group, mode, sub, is_focused)


def match_profiles(before_run: Path, after_run: Path, groups: list[str]) -> list[tuple[Path, Path, Path]]:
    """Return bijective list of (before_path, after_path, output_relative_path) pairs."""
    for group in groups:
        for mode in ("cpu", "alloc"):
            before_mode = sorted((before_run / group / mode).rglob("*.collapsed"))
            after_mode = sorted((after_run / group / mode).rglob("*.collapsed"))
            if not before_mode:
                raise SystemExit(f"Missing {mode} profiles in before run for group '{group}'")
            if not after_mode:
                raise SystemExit(f"Missing {mode} profiles in after run for group '{group}'")

    before_files = sorted(before_run.rglob("*.collapsed"))
    after_files = sorted(after_run.rglob("*.collapsed"))

    before_by_rel = {p.relative_to(before_run): p for p in before_files}
    after_by_rel = {p.relative_to(after_run): p for p in after_files}

    pairs: list[tuple[Path, Path, Path]] = []
    matched_after: set[Path] = set()
    unmatched_before: list[Path] = []

    for rel, bp in sorted(before_by_rel.items()):
        key = profile_key(before_run, bp)
        if key[3]:  # focused profile: require identical profile_include filter
            b_inc = read_metadata(before_run / key[0] / key[1] / "metadata.txt").get("profile_include", "")
            a_inc = read_metadata(after_run / key[0] / key[1] / "metadata.txt").get("profile_include", "")
            if b_inc != a_inc:
                print(
                    f"Warning: skipping focused profile {rel} (profile_include changed: {b_inc!r} vs {a_inc!r})",
                    file=sys.stderr,
                )
                continue
        if rel in after_by_rel:
            ap = after_by_rel[rel]
            pairs.append((bp, ap, rel))
            matched_after.add(ap)
        else:
            unmatched_before.append(bp)

    remaining_after_by_key: dict[tuple[str, str, str, bool], list[Path]] = {}
    for ap in after_files:
        if ap in matched_after:
            continue
        remaining_after_by_key.setdefault(profile_key(after_run, ap), []).append(ap)

    unmatched_before_by_key: dict[tuple[str, str, str, bool], list[Path]] = {}
    for bp in unmatched_before:
        unmatched_before_by_key.setdefault(profile_key(before_run, bp), []).append(bp)

    for key, b_list in sorted(unmatched_before_by_key.items()):
        a_list = remaining_after_by_key.get(key, [])
        if len(b_list) == 1 and len(a_list) == 1:
            bp, ap = b_list[0], a_list[0]
            pairs.append((bp, ap, bp.relative_to(before_run)))
            matched_after.add(ap)
        elif key[3]:
            for bp in b_list:
                print(
                    f"Warning: skipping focused profile without unique match: {bp.relative_to(before_run)}",
                    file=sys.stderr,
                )
        else:
            raise SystemExit(
                f"Non-bijective profile match for key {key}: "
                f"before={[str(p.relative_to(before_run)) for p in b_list]}, "
                f"after={[str(p.relative_to(after_run)) for p in a_list]}"
            )

    extra_after = [
        p.relative_to(after_run)
        for p in after_files
        if p not in matched_after and not p.stem.endswith("-focused")
    ]
    if extra_after:
        raise SystemExit(f"Unmatched profiles present only in after run: {[str(p) for p in extra_after]}")

    return pairs


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Compare two perfo-boost run directories (<results-dir>/<run-name>)."
    )
    parser.add_argument("before", type=Path, help="Before run directory (<results>/<run-name>)")
    parser.add_argument("after", type=Path, help="After run directory (<results>/<run-name>)")
    parser.add_argument("output", type=Path, help="Comparison output directory")
    parser.add_argument(
        "--threshold",
        type=float,
        default=jmh_report.default_threshold(),
        help="Primary metric improvement threshold in percent (default: PERFO_THRESHOLD_PCT or 5.0)",
    )
    args = parser.parse_args()

    before_results = reports(args.before)
    after_results = reports(args.after)
    if not before_results or not after_results:
        raise SystemExit(
            "Both runs must be <results>/<run-name> directories containing */measure/jmh-result.json files"
        )

    before_groups = [p.parts[-3] for p in before_results]
    after_groups = [p.parts[-3] for p in after_results]
    if before_groups != after_groups:
        raise SystemExit(f"Benchmark groups differ: before={before_groups}, after={after_groups}")

    args.output.mkdir(parents=True, exist_ok=True)
    measurement_report = jmh_report.compare(
        before_results, after_results, threshold_pct=args.threshold, require_gc=True
    )

    before_meta = read_run_metadata(args.before)
    after_meta = read_run_metadata(args.after)
    header = (
        f"- **Before:** `{args.before.name}` "
        f"(commit `{before_meta.get('commit', '?')}`, patch `{before_meta.get('patch_sha256', '?')[:12]}`)\n"
        f"- **After:** `{args.after.name}` "
        f"(commit `{after_meta.get('commit', '?')}`, patch `{after_meta.get('patch_sha256', '?')[:12]}`)\n\n"
    )
    full_report = header + measurement_report
    (args.output / "measurements.md").write_text(full_report)

    profile_root = args.output / "profiles"
    for before_profile, after_profile, relative in match_profiles(args.before, args.after, before_groups):
        output = profile_root / relative.with_suffix(".md")
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(profile_report.compare(before_profile, after_profile, limit=40))

    print(full_report, end="")


if __name__ == "__main__":
    main()
