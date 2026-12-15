---
name: perfo-boost
description: Run a rigorous JVM JMH optimization workflow (build-tool agnostic: sbt, Maven, Gradle, Mill, or standalone JMH jar; macOS and Linux) with baseline traceability, mandatory GC measurements, CPU and allocation flamegraphs, comparisons, correctness verification when supported, and code review. Use for JVM performance investigations and iterative benchmark-driven optimizations.
---

# Perfo Boost

Use this skill for one optimization at a time on macOS or Linux with any JVM build tool that runs JMH.

## Prerequisites

See [SETUP.md](SETUP.md) for machine setup. Required tools:

- **OS:** macOS or Linux (Bash 3.2+).
- **Python 3.10+** (`python3` on `PATH`, standard library only).
- **Java / JDK** (`java` on `PATH`), a JMH-enabled project (JMH supporting `-prof gc` and `-prof async`, e.g., JMH ≥ 1.33), and your build tool or prebuilt JMH uber-jar.
- **async-profiler** (≥ 2.9, including `jfrconv`): `AP_LIB` pointing to `libasyncProfiler.dylib` (macOS) or `libasyncProfiler.so` (Linux).
- **Git:** recommended (required for patch/commit traceability and commit-per-step workflow; scripts still run without Git).

## Required user input

Before running anything, collect all 7 items once per session:

1. **JMH runner command template** (`<jmh-runner>`), parsed via `shlex` and executed directly without shell re-parsing (`shell=False`). Use `{args}` where JMH arguments should be spliced (or embedded inside a single command-string argument like sbt's); if `{args}` is omitted, JMH arguments are appended as argv elements. Examples:
   - sbt 1: `sbt 'benchmarks/Jmh/run {args}'`
   - sbt 2: `sbt --server 'benchmarks/Jmh/run {args}'`
   - Maven uber-jar: `java -jar target/benchmarks.jar {args}`
   - Gradle (build jar once with `./gradlew :benchmarks:jmhJar`, then run): `java -jar benchmarks/build/libs/benchmarks-jmh.jar {args}` *(or a custom Gradle `JavaExec` task that forwards JMH args)*
   - Mill: `mill benchmarks.runJmh {args}`
   *(Requires Python 3.10+ and Java on `PATH`. All modes automatically pass `-foe true` so benchmark exceptions fail the run.)*
2. **Benchmark groups:** Every benchmark class or regex to run, each with a short unique group name (`<group-name>=<benchmark-regex>`).
3. **Run name:** Baseline or candidate run name (`baseline`, `baseline-2`, or `<proposal>-iteration-<n>`).
4. **Correctness verification:** Whether these benchmarks support correctness verification.
   - If yes, ask for the exact environment variables, JVM system properties (`-jvmArgs`), and JMH arguments needed to trigger and pass verification (note: build tools with forked JMH JVMs may require passing properties explicitly via `PERFO_VERIFY_ARGS`, e.g. `-f 1 -wi 0 -i 1 -jvmArgsAppend -Dbenchmark.verify=true`).
   - If no, record that verification is unavailable and identify the unit/integration tests protecting behavior.
5. **Optional profile include glob** (`PERFO_PROFILE_INCLUDE`, passed to `jfrconv -I`, e.g. `*MyHotClass*`) when focused flamegraphs are wanted.
6. **Preferred code-review model** (and optional reasoning effort). Ask the user to pick one before starting any optimization, record it, and pass it explicitly when launching the review agent. If the chosen model cannot be selected, stop and ask — never silently substitute.
7. **Execution mode:**
   - **Semi-automated (default):** after each step's tests, verification, measurement, and code review, stop and ask the user to accept or reject; create one commit for the accepted step before moving to the next step.
   - **Automatic:** if a step passes tests, verification, measurable improvement criteria, and code review with no unresolved blocking findings, automatically create one commit for that step before moving to the next step (otherwise revert to the last accepted commit).

Never assume that verification exists.

## Execution

Run from the project or repository root using `<skill-dir>/scripts/run-all.sh` (where `<skill-dir>` is where this skill is installed, e.g. `~/.copilot/skills/perfo-boost`, `~/.codex/skills/perfo-boost`, or `~/.claude/skills/perfo-boost`):

```bash
<skill-dir>/scripts/run-all.sh \
  <run-name> \
  '<jmh-runner>' \
  '<group-name>=<benchmark-regex>' \
  ['<group-name>=<benchmark-regex>' ...]
```

Before running any benchmark, `run-all.sh` performs preflight checks (`java`, `python3` ≥ 3.10, `AP_LIB`, `jfrconv`, argument syntax, and output directory collisions). It then runs all groups sequentially per phase:

1. Optional verification (`verify`), when `PERFO_VERIFY=1` (uses `PERFO_VERIFY_ARGS`, default `-f 1 -wi 0 -i 1`).
2. Full measurement (`measure`) with JMH's `gc` profiler and unchanged benchmark annotations.
3. CPU profiling (`cpu`) with async-profiler (`-f 1` for single-fork JFR capture).
4. Allocation profiling (`alloc`) with async-profiler (`-f 1` for single-fork JFR capture).

Supported environment variables:

```bash
export AP_LIB=/path/to/libasyncProfiler.dylib       # macOS (.dylib) or Linux (.so)
export PERFO_JFRCONV=/optional/path/to/jfrconv      # default: $AP_LIB/../../bin/jfrconv or jfrconv on PATH
export PERFO_PROJECT_DIR=/optional/build/subdir     # default: git root (or $PWD if not a git repo)
export PERFO_RESULTS_DIR=/optional/results/path     # default: <project>/.perfo-boost/results (add to .gitignore)
export PERFO_VERIFY=1                               # enable verify phase before measure
export PERFO_VERIFY_ARGS='-f 1 -wi 0 -i 1'          # extra JMH args for verify phase
export PERFO_PROFILE_INCLUDE='*optional*glob*'      # generate additional focused flamegraphs (jfrconv -I glob)
export PERFO_SKIP_EXISTING=1                        # resume a partial run by skipping existing mode dirs
export PERFO_THRESHOLD_PCT=5.0                      # primary-metric improvement threshold (%)
```

## Workflow

Read [references/workflow.md](references/workflow.md) before implementation. Use scripts under `scripts/` for runs and comparisons.

Compare two run directories (`<results-dir>/<run-name>`, each containing `<group>/measure/jmh-result.json`):

```bash
<skill-dir>/scripts/compare_runs.py \
  <before-run-directory> \
  <after-run-directory> \
  <comparison-output-directory>
```

## Non-negotiable rules

- Never overlap benchmark or profiler processes; keep the machine otherwise idle during measurement.
- Do not override forks, warmups, iterations, or timing in **`measure`** mode (profiling uses `-f 1` and verification uses `PERFO_VERIFY_ARGS`).
- Always collect normalized allocation (`gc.alloc.rate.norm`), CPU flamegraphs, and allocation flamegraphs.
- After **each** optimization step, re-evaluate all proposed/planned next steps against the newest CPU and allocation flamegraphs: for an accepted step use the newly accepted run's profiles; for a rejected step inspect the rejected run's profiles to learn why it failed, restore the working tree to the last accepted state, and justify the next proposal from the latest accepted run's profiles.
- Preserve raw reports, logs, patches (including untracked files), metadata, JFR recordings, collapsed stacks, and HTML flamegraphs.
- Validate behavior before treating performance numbers as acceptable.
- Prefer maintainable changes over clever low-level representations.
- Always use the user-selected review model and give review agents complete rationale, benchmark evidence, rejected alternatives, and explicit instructions to prefer LSP / Cellar when available.
- Create one commit per accepted optimization step before starting the next step: in **semi-automated mode** (default) require explicit user approval before committing; in **automatic mode** commit automatically once tests, verification, benchmark criteria, and code review pass (or revert on failure/rejection).
