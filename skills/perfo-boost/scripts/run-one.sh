#!/usr/bin/env bash

set -euo pipefail

usage() {
  echo "Usage: $0 <verify|measure|cpu|alloc> <run-name> <jmh-runner-cmd> <group=benchmark-regex>" >&2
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

[[ $# -eq 4 ]] || usage

mode=$1
run_name=$2
jmh_runner=$3
benchmark_spec=$4

if [[ "$benchmark_spec" != *=* ]]; then
  usage
fi

benchmark_group=${benchmark_spec%%=*}
benchmark_pattern=${benchmark_spec#*=}
validate_id "run-name" "$run_name"
validate_id "group" "$benchmark_group"
[[ -n "$benchmark_pattern" ]] || usage

case "$mode" in
  verify | measure | cpu | alloc) ;;
  *) usage ;;
esac

command -v java >/dev/null 2>&1 || { echo "Error: 'java' not found on PATH" >&2; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "Error: 'python3' not found on PATH" >&2; exit 1; }
python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)' || {
  echo "Error: Python 3.10+ is required (found: $(python3 --version 2>&1))" >&2
  exit 1
}

script_root=$(cd "$(dirname "$0")" && pwd)

is_git_repo=0
if repo_root=$(git rev-parse --show-toplevel 2>/dev/null); then
  is_git_repo=1
  repo_root=$(cd "$repo_root" && pwd -P)
else
  repo_root=$(pwd -P)
fi

project_dir=${PERFO_PROJECT_DIR:-"$repo_root"}
if [[ ! -d "$project_dir" ]]; then
  echo "Error: PERFO_PROJECT_DIR does not exist: $project_dir" >&2
  exit 1
fi
project_dir=$(cd "$project_dir" && pwd -P)

results_root=${PERFO_RESULTS_DIR:-"$project_dir/.perfo-boost/results"}
mkdir -p "$results_root"
results_root_abs=$(cd "$results_root" && pwd -P)
run_dir="$results_root_abs/$run_name/$benchmark_group/$mode"

if [[ -n "${AP_LIB:-}" ]]; then
  AP_LIB=$(resolve_abs_file "$AP_LIB")
  export AP_LIB
fi
if [[ -n "${PERFO_JFRCONV:-}" ]]; then
  PERFO_JFRCONV=$(resolve_abs_file "$PERFO_JFRCONV")
  export PERFO_JFRCONV
fi

if [[ "$mode" == "cpu" || "$mode" == "alloc" ]]; then
  : "${AP_LIB:?AP_LIB must point to libasyncProfiler.dylib (macOS) or libasyncProfiler.so (Linux)}"
  if [[ ! -f "$AP_LIB" ]]; then
    echo "Error: AP_LIB file does not exist: $AP_LIB" >&2
    exit 1
  fi
  "$script_root/profile_report.py" check-converter >/dev/null
fi

sha256_file() {
  local file=$1
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$file" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$file" | awk '{print $1}'
  else
    python3 -c 'import hashlib, pathlib, sys; print(hashlib.sha256(pathlib.Path(sys.argv[1]).read_bytes()).hexdigest())' "$file"
  fi
}

hardware_info() {
  if [[ "$(uname -s)" == "Darwin" ]]; then
    sysctl -n machdep.cpu.brand_string 2>/dev/null || true
    sysctl -n hw.memsize 2>/dev/null || true
  else
    if command -v lscpu >/dev/null 2>&1; then
      lscpu 2>/dev/null | grep -E '^(Model name|CPU\(s\)):' || true
    elif [[ -r /proc/cpuinfo ]]; then
      grep -m1 '^model name' /proc/cpuinfo || true
    fi
    if [[ -r /proc/meminfo ]]; then
      grep -m1 '^MemTotal:' /proc/meminfo || true
    fi
  fi
}

capture_patch() {
  local out_file=$1
  : >"$out_file"
  if [[ "$is_git_repo" -ne 1 ]]; then
    return 0
  fi
  if git -C "$repo_root" rev-parse --verify HEAD >/dev/null 2>&1; then
    git -C "$repo_root" diff HEAD --binary >"$out_file"
  else
    git -C "$repo_root" diff --cached --binary >"$out_file"
  fi
  (
    cd "$repo_root"
    while IFS= read -r -d '' untracked; do
      abs_path="$repo_root/$untracked"
      case "$abs_path" in
        "$results_root_abs" | "$results_root_abs"/*) continue ;;
      esac
      if [[ -f "$untracked" ]]; then
        rc=0
        git diff --no-index --binary /dev/null "$untracked" >>"$out_file" || rc=$?
        if [[ "$rc" -ne 0 && "$rc" -ne 1 ]]; then
          echo "Error: git diff --no-index failed (exit $rc) for $untracked" >&2
          exit "$rc"
        fi
      fi
    done < <(git ls-files --others --exclude-standard -z)
  )
}

tmp_patch=$(mktemp)
trap 'rm -f "$tmp_patch"' EXIT
capture_patch "$tmp_patch"
patch_hash=$(sha256_file "$tmp_patch")

if [[ "$is_git_repo" -eq 1 ]]; then
  commit_id=$(git -C "$repo_root" rev-parse HEAD 2>/dev/null || echo unborn)
  branch_name=$(git -C "$repo_root" branch --show-current 2>/dev/null || true)
else
  commit_id="non-git"
  branch_name="non-git"
fi

verify_args_effective=""
if [[ "$mode" == "verify" ]]; then
  verify_args_effective=${PERFO_VERIFY_ARGS:--f 1 -wi 0 -i 1}
fi

provenance_string() {
  cat <<EOF
mode=$mode
benchmark_group=$benchmark_group
benchmark_pattern=$benchmark_pattern
jmh_runner=$jmh_runner
project_dir=$project_dir
commit=$commit_id
patch_sha256=$patch_hash
verify_args=$verify_args_effective
profile_include=${PERFO_PROFILE_INCLUDE:-}
EOF
}

if [[ -e "$run_dir" ]]; then
  if [[ "${PERFO_SKIP_EXISTING:-0}" == "1" ]]; then
    marker="$run_dir/.completed"
    if [[ ! -f "$marker" ]]; then
      echo "Error: existing directory is incomplete (no .completed marker): $run_dir — inspect console.log and remove it before resuming" >&2
      exit 1
    fi
    expected_prov=$(provenance_string)
    actual_prov=$(cat "$marker")
    if [[ "$expected_prov" != "$actual_prov" ]]; then
      echo "Error: provenance mismatch for existing completed run: $run_dir — use a new run name or remove the old directory" >&2
      exit 1
    fi
    echo "Skipping completed result directory (provenance verified): $run_dir" >&2
    exit 0
  fi
  echo "Result directory already exists: $run_dir" >&2
  exit 1
fi

mkdir -p "$run_dir"
mv "$tmp_patch" "$run_dir/repository.patch"

{
  echo "timestamp=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "mode=$mode"
  echo "run_name=$run_name"
  echo "benchmark_group=$benchmark_group"
  echo "benchmark_pattern=$benchmark_pattern"
  echo "jmh_runner=$jmh_runner"
  echo "repository=$repo_root"
  echo "project_dir=$project_dir"
  echo "commit=$commit_id"
  echo "branch=$branch_name"
  echo "patch_sha256=$patch_hash"
  echo "verify_args=$verify_args_effective"
  echo "java_home=${JAVA_HOME:-}"
  echo "ap_lib=${AP_LIB:-}"
  echo "profile_include=${PERFO_PROFILE_INCLUDE:-}"
  java -version 2>&1
  echo
  uname -a
  hardware_info
  echo
  if [[ "$is_git_repo" -eq 1 ]]; then
    git -C "$repo_root" status --short
  else
    echo "(not a git repository)"
  fi
} >"$run_dir/metadata.txt"

jmh_args=("$benchmark_pattern" -foe true)
case "$mode" in
  verify)
    verify_tokens_file="$(mktemp)"
    if ! python3 -c 'import shlex, sys; sys.stdout.write("\0".join(shlex.split(sys.argv[1])) + "\0")' "$verify_args_effective" >"$verify_tokens_file"; then
      rm -f "$verify_tokens_file"
      echo "ERROR: failed to parse PERFO_VERIFY_ARGS: $verify_args_effective" >&2
      exit 1
    fi
    while IFS= read -r -d '' tok; do
      [[ -n "$tok" ]] && jmh_args+=("$tok")
    done <"$verify_tokens_file"
    rm -f "$verify_tokens_file"
    ;;
  measure)
    jmh_args+=(-prof gc -rf json -rff "$run_dir/jmh-result.json")
    ;;
  cpu | alloc)
    profile_dir="$run_dir/profiles"
    mkdir -p "$profile_dir"
    jmh_args+=(-f 1 -prof "async:libPath=$AP_LIB;event=$mode;output=jfr;dir=$profile_dir")
    ;;
esac

"$script_root/exec_jmh.py" \
  --runner "$jmh_runner" \
  --cwd "$project_dir" \
  --log "$run_dir/console.log" \
  --command-out "$run_dir/command.txt" \
  -- "${jmh_args[@]}"

if [[ "$mode" == "measure" ]]; then
  "$script_root/jmh_report.py" summarize "$run_dir/jmh-result.json" --require-gc --output "$run_dir/summary.md"
elif [[ "$mode" == "cpu" || "$mode" == "alloc" ]]; then
  profile_args=(convert "$profile_dir" --event "$mode" --output "$run_dir/profile-summary.md")
  if [[ -n "${PERFO_PROFILE_INCLUDE:-}" ]]; then
    profile_args+=(--include "$PERFO_PROFILE_INCLUDE")
  fi
  "$script_root/profile_report.py" "${profile_args[@]}"
fi

provenance_string >"$run_dir/.completed"
