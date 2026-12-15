#!/usr/bin/env bash

set -euo pipefail

usage() {
  echo "Usage: $0 <run-name> <jmh-runner-cmd> <group=benchmark-regex> [group=benchmark-regex ...]" >&2
  echo "  Examples of <jmh-runner-cmd>:" >&2
  echo "    \"sbt --server 'benchmarks/Jmh/run {args}'\"" >&2
  echo "    \"java -jar target/benchmarks.jar {args}\"" >&2
  echo "    \"java -jar benchmarks/build/libs/benchmarks-jmh.jar {args}\"" >&2
  exit 2
}

validate_id() {
  local label=$1
  local value=$2
  if [[ -z "$value" || "$value" == "." || "$value" == ".." || ! "$value" =~ ^[A-Za-z0-9._-]+$ ]]; then
    echo "Error: invalid $label '$value' (allowed: single path component matching [A-Za-z0-9._-]+)" >&2
    exit 2
  fi
}

resolve_abs_file() {
  python3 -c 'import pathlib, sys; print(pathlib.Path(sys.argv[1]).expanduser().resolve())' "$1"
}

[[ $# -ge 3 ]] || usage

script_root=$(cd "$(dirname "$0")" && pwd)
run_name=$1
jmh_runner=$2
shift 2
benchmarks=("$@")

validate_id "run-name" "$run_name"

# Preflight validation before any long-running benchmark starts
command -v java >/dev/null 2>&1 || { echo "Error: 'java' not found on PATH" >&2; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "Error: 'python3' not found on PATH" >&2; exit 1; }
python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)' || {
  echo "Error: Python 3.10+ is required (found: $(python3 --version 2>&1))" >&2
  exit 1
}

if [[ -z "${AP_LIB:-}" ]]; then
  echo "Error: AP_LIB must point to libasyncProfiler.dylib (macOS) or libasyncProfiler.so (Linux)" >&2
  exit 1
fi
AP_LIB=$(resolve_abs_file "$AP_LIB")
export AP_LIB
if [[ ! -f "$AP_LIB" ]]; then
  echo "Error: AP_LIB file does not exist: $AP_LIB" >&2
  exit 1
fi

if [[ -n "${PERFO_JFRCONV:-}" ]]; then
  PERFO_JFRCONV=$(resolve_abs_file "$PERFO_JFRCONV")
  export PERFO_JFRCONV
fi
"$script_root/profile_report.py" check-converter >/dev/null

# Validate benchmark specs, uniqueness, and output directory collisions upfront
repo_root=$(git rev-parse --show-toplevel 2>/dev/null || pwd)
project_dir=${PERFO_PROJECT_DIR:-"$repo_root"}
if [[ ! -d "$project_dir" ]]; then
  echo "Error: PERFO_PROJECT_DIR does not exist: $project_dir" >&2
  exit 1
fi
project_dir=$(cd "$project_dir" && pwd)
results_root=${PERFO_RESULTS_DIR:-"$project_dir/.perfo-boost/results"}

modes=()
if [[ "${PERFO_VERIFY:-0}" == "1" ]]; then
  modes+=(verify)
fi
modes+=(measure cpu alloc)

seen_groups="|"
for benchmark in "${benchmarks[@]}"; do
  if [[ "$benchmark" != *=* ]]; then
    echo "Error: invalid benchmark spec '$benchmark' (expected group=regex)" >&2
    usage
  fi
  group=${benchmark%%=*}
  pattern=${benchmark#*=}
  validate_id "group" "$group"
  if [[ -z "$pattern" ]]; then
    echo "Error: invalid benchmark spec '$benchmark' (expected non-empty regex)" >&2
    usage
  fi
  if [[ "$seen_groups" == *"|$group|"* ]]; then
    echo "Error: duplicate benchmark group name: $group" >&2
    exit 2
  fi
  seen_groups+="$group|"

  if [[ "${PERFO_SKIP_EXISTING:-0}" != "1" ]]; then
    for mode in "${modes[@]}"; do
      target_dir="$results_root/$run_name/$group/$mode"
      if [[ -e "$target_dir" ]]; then
        echo "Error: result directory already exists: $target_dir (use a new run name, remove it, or set PERFO_SKIP_EXISTING=1)" >&2
        exit 1
      fi
    done
  fi
done

for mode in "${modes[@]}"; do
  for benchmark in "${benchmarks[@]}"; do
    "$script_root/run-one.sh" "$mode" "$run_name" "$jmh_runner" "$benchmark"
  done
done
