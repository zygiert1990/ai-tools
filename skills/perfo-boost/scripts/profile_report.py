#!/usr/bin/env python3

import argparse
import collections
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path


COMPILATION_TAG = re.compile(r"_\[[a-z0-9]+\]$")


def converter_path() -> Path:
    override = os.environ.get("PERFO_JFRCONV")
    if override:
        candidate = Path(override).expanduser().resolve()
        if not (candidate.is_file() and os.access(candidate, os.X_OK)):
            raise SystemExit(f"PERFO_JFRCONV is not an executable file: {candidate}")
        return candidate

    ap_lib_raw = os.environ.get("AP_LIB")
    if ap_lib_raw:
        ap_lib = Path(ap_lib_raw).expanduser().resolve()
        for rel in (
            ap_lib.parent.parent / "bin" / "jfrconv",
            ap_lib.parent / "jfrconv",
        ):
            if rel.is_file() and os.access(rel, os.X_OK):
                return rel

    on_path = shutil.which("jfrconv")
    if on_path:
        return Path(on_path)

    raise SystemExit(
        "Executable async-profiler 'jfrconv' converter not found. "
        "Checked PERFO_JFRCONV, $AP_LIB/../../bin/jfrconv, and 'jfrconv' on PATH."
    )


def convert(profile_dir: Path, event: str, include: str | None) -> str:
    recordings = sorted(profile_dir.rglob("*.jfr"))
    if not recordings:
        raise SystemExit(f"No JFR recordings found under {profile_dir}")

    converter = converter_path()
    event_options = ["--cpu"] if event == "cpu" else ["--alloc", "--total"]
    summaries = []
    for recording in recordings:
        full_html = recording.with_suffix(".html")
        full_collapsed = recording.with_suffix(".collapsed")
        subprocess.run([converter, *event_options, "-o", "html", recording, full_html], check=True)
        subprocess.run([converter, *event_options, "-o", "collapsed", recording, full_collapsed], check=True)
        summarized = full_collapsed
        if include:
            focused_html = recording.with_name(recording.stem + "-focused.html")
            focused_collapsed = recording.with_name(recording.stem + "-focused.collapsed")
            subprocess.run(
                [converter, *event_options, "-I", include, "-o", "html", recording, focused_html],
                check=True,
            )
            subprocess.run(
                [converter, *event_options, "-I", include, "-o", "collapsed", recording, focused_collapsed],
                check=True,
            )
            if has_samples(focused_collapsed):
                summarized = focused_collapsed
            else:
                print(
                    f"Warning: focused filter {include!r} matched 0 samples in {recording.name}; "
                    f"falling back to full profile",
                    file=sys.stderr,
                )
                focused_collapsed.unlink(missing_ok=True)
                focused_html.unlink(missing_ok=True)
        summaries.append(summarize_collapsed(summarized, 40))
    return "\n\n".join(summaries) + "\n"


def has_samples(path: Path) -> bool:
    for line in path.read_text(errors="replace").splitlines():
        _, separator, raw_count = line.rpartition(" ")
        if separator and int(raw_count) > 0:
            return True
    return False


def read_collapsed(path: Path) -> tuple[collections.Counter, collections.Counter, int]:
    inclusive = collections.Counter()
    self_samples = collections.Counter()
    total = 0
    for line in path.read_text(errors="replace").splitlines():
        stack, separator, raw_count = line.rpartition(" ")
        if not separator:
            continue
        count = int(raw_count)
        frames = [COMPILATION_TAG.sub("", frame) for frame in stack.split(";")]
        total += count
        self_samples[frames[-1]] += count
        for frame in set(frames):
            inclusive[frame] += count
    if total <= 0:
        raise SystemExit(f"Collapsed profile contains no samples: {path}")
    return inclusive, self_samples, total


def summarize_collapsed(path: Path, limit: int) -> str:
    inclusive, self_samples, total = read_collapsed(path)
    lines = [f"## {path.name}", "", f"Total sampled weight: `{total}`", "", "### Top inclusive frames", ""]
    lines.extend(table(inclusive, total, limit))
    lines.extend(["", "### Top self frames", ""])
    lines.extend(table(self_samples, total, limit))
    return "\n".join(lines)


def compare(before: Path, after: Path, limit: int) -> str:
    before_inclusive, _, before_total = read_collapsed(before)
    after_inclusive, _, after_total = read_collapsed(after)
    changes = []
    for frame in set(before_inclusive) | set(after_inclusive):
        old_share = before_inclusive[frame] / before_total if before_total else 0
        new_share = after_inclusive[frame] / after_total if after_total else 0
        changes.append((abs(new_share - old_share), frame, old_share, new_share))
    lines = ["| frame | before | after | change |", "|---|---:|---:|---:|"]
    for _, frame, old_share, new_share in sorted(changes, reverse=True)[:limit]:
        lines.append(
            f"| `{frame}` | {old_share * 100:.2f}% | {new_share * 100:.2f}% | "
            f"{(new_share - old_share) * 100:+.2f} pp |"
        )
    return "\n".join(lines) + "\n"


def table(counter: collections.Counter, total: int, limit: int) -> list[str]:
    lines = ["| frame | share | weight |", "|---|---:|---:|"]
    for frame, count in counter.most_common(limit):
        share = count / total * 100 if total else 0
        lines.append(f"| `{frame}` | {share:.2f}% | {count} |")
    return lines


def main() -> None:
    parser = argparse.ArgumentParser()
    subparsers = parser.add_subparsers(dest="command", required=True)
    subparsers.add_parser("check-converter")
    convert_parser = subparsers.add_parser("convert")
    convert_parser.add_argument("profile_dir", type=Path)
    convert_parser.add_argument("--event", choices=("cpu", "alloc"), required=True)
    convert_parser.add_argument("--include")
    convert_parser.add_argument("--output", type=Path)
    summarize_parser = subparsers.add_parser("summarize")
    summarize_parser.add_argument("collapsed", type=Path)
    summarize_parser.add_argument("--limit", type=int, default=40)
    summarize_parser.add_argument("--output", type=Path)
    compare_parser = subparsers.add_parser("compare")
    compare_parser.add_argument("before", type=Path)
    compare_parser.add_argument("after", type=Path)
    compare_parser.add_argument("--limit", type=int, default=40)
    compare_parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.command == "check-converter":
        print(converter_path())
        return
    if args.command == "convert":
        report = convert(args.profile_dir, args.event, args.include)
    elif args.command == "summarize":
        report = summarize_collapsed(args.collapsed, args.limit) + "\n"
    else:
        report = compare(args.before, args.after, args.limit)
    if args.output:
        args.output.write_text(report)
    print(report, end="")


if __name__ == "__main__":
    main()
