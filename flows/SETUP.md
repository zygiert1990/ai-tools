# Host Setup Guide for Orca Flows

Step-by-step guide to prepare a host machine (macOS or Linux) to run `flows/perfo-boost.sc` and `flows/jni-to-ffm-migration.sc`.

No local clone of `VirtusLab/orca` is required — both scripts declare `//> using dep "org.virtuslab::orca:0.2.3"` and `scala-cli` fetches Orca automatically using your host JDK.

---

## 1. Install base host tools

Install the following and make sure they are on `PATH`:

| Tool | Needed for | Notes |
|---|---|---|
| **JDK 22+** (JDK 25 recommended) | Both flows | Scripts use the host JDK directly (no Coursier JVM download). `jni-to-ffm-migration` requires JDK 22+ for FFM. |
| **`scala-cli`** | Both flows | Compiles and runs the `.sc` flow scripts. |
| **`git`** (2.38+ recommended) | Both flows | 2.38+ enables `git merge-tree --write-tree` conflict checks in `jni-to-ffm-migration`. |
| **`python3`** | `perfo-boost` | Used by `skills/perfo-boost/scripts/` (`compare_runs.py`, `jmh_report.py`, `exec_jmh.py`). |
| **`async-profiler`** | `perfo-boost` | Needed for CPU & allocation JFR flamegraphs (`AP_LIB` points to `libasyncProfiler.dylib` or `.so`). |
| **`gh` (GitHub CLI)** | `jni-to-ffm-migration` | Watches and verifies GitHub Actions CI runs on your fork (`gh run list` / `gh run watch`). |
| **Target repo build tool** | Both flows | e.g. `sbt`, `mvn`, `./gradlew`, `cmake`/`gcc`/`clang` as required by the target repository. |

Quick sanity check:

```bash
java -version
scala-cli --version
git --version
python3 --version
gh --version
```

---

## 2. Install and log into the coding agent CLIs

Orca does not call provider APIs directly; it spawns the locally installed agent CLIs as separate subprocesses and uses each CLI's own login/subscription.

Install whichever harnesses you plan to use (supported by Orca `0.2.3`: `claude`, `codex`, `opencode`, `pi`, `gemini`, `grok`, `antigravity`).

For example, if you have both an **Anthropic** subscription and an **OpenAI** subscription:

1. **Claude Code (`claude`)**
   ```bash
   # Install per Anthropic docs, then log in:
   claude
   # Verify non-interactive invocation works:
   claude --version
   ```

2. **OpenAI Codex CLI (`codex`)**
   ```bash
   # Install per OpenAI docs, then log in:
   codex login
   # Verify CLI is on PATH:
   codex --version
   ```

---

## 3. Configure Orca role agents and models

Create **`~/.config/orca/settings.properties`** (global per-user config, never committed; same path on macOS and Linux, or under `$XDG_CONFIG_HOME/orca/settings.properties`):

```bash
mkdir -p ~/.config/orca
cat <<'EOF' > ~/.config/orca/settings.properties
# Format: harness[:model][@effort]
# Omit :model to let the CLI pick its own default model.
planningAgent = claude:opus@high
codingAgent   = claude:sonnet@high
reviewAgent   = codex@high
EOF
```

Key rules:
- **Per-project overrides:** `.orca/settings.properties` inside a target repo overrides `~/.config/orca/settings.properties`.
- **Model IDs:** Orca validates the `harness` name and `@effort` level up front, and passes `:model` verbatim to the harness CLI.
- **Startup confirmation:** At the start of every run, Orca prints the resolved `agents: planning=..., coding=..., review=...` line so you can verify what will run.

---

## 4. Clone `ai-tools` and verify compilation

Clone this repository somewhere convenient on the host (e.g. `~/workspace/ai-tools`):

```bash
git clone <ai-tools-repo-url> ~/workspace/ai-tools
```

Verify both flow scripts compile cleanly on your host JDK (this also warms the Coursier cache for `org.virtuslab::orca:0.2.3`):

```bash
scala-cli compile --workspace "$(mktemp -d)" ~/workspace/ai-tools/flows/perfo-boost.sc
scala-cli compile --workspace "$(mktemp -d)" ~/workspace/ai-tools/flows/jni-to-ffm-migration.sc
```

*(Optional)* If you also want the skills available for interactive sessions, copy `skills/perfo-boost` and `skills/jni-to-ffm-migration` into `~/.claude/skills/` and/or `~/.codex/skills/`. The Orca flows can find them there automatically, or directly via `PERFO_SCRIPTS_DIR` / `FFM_SKILL_DIR`.

---

## 5. Running `perfo-boost.sc`

1. Follow `skills/perfo-boost/SETUP.md` for your target repository (verify `async-profiler` permissions on Linux `perf_event_paranoid` if needed, and verify your JMH runner command works standalone).
2. `cd` into the **target repository root** on a clean working tree.
3. Export the required environment variables and run:

```bash
export AP_LIB=/path/to/libasyncProfiler.dylib          # or libasyncProfiler.so on Linux
export PERFO_SCRIPTS_DIR=~/workspace/ai-tools/skills/perfo-boost/scripts
export PERFO_JMH_RUNNER="sbt 'benchmarks/Jmh/run {args}'"
export PERFO_GROUPS="core=MyBenchmark"                 # comma-separated group=regex list

# Optional:
export PERFO_TEST_CMD="sbt 'core/testOnly *MySpec*'"
export PERFO_MODE=semi-automated                       # or: automatic
export PERFO_MAX_STEPS=5
export PERFO_DOUBLE_BASELINE=1                         # measures baseline-vs-baseline-2 noise
export PERFO_THRESHOLD_PCT=5.0
# export PERFO_VERIFY=1
# export PERFO_VERIFY_ARGS="-Dbenchmark.verify=true -f 1 -wi 0 -i 1"
# export PERFO_MT_CHECK_CMD="..."                      # required in automatic mode for alloc-only >=20% acceptance
# export PERFO_RESULTS_DIR=.perfo-boost/results        # auto-excluded via .git/info/exclude; each run gets run-<ts>-<sha>/

scala-cli run --workspace "$(mktemp -d)" ~/workspace/ai-tools/flows/perfo-boost.sc -- \
  "Optimize MyHotMethod p90 latency and allocations"
```

---

## 6. Running `jni-to-ffm-migration.sc`

1. Authenticate `gh` with access to your fork (including Actions read/watch permissions):
   ```bash
   gh auth login
   gh auth status
   ```
2. Follow `skills/jni-to-ffm-migration/SETUP.md` for the target repository:
   - Fork the repo and clone your fork as `origin`.
   - Add the original repository as `upstream`.
   - Check out your prepared feature branch (and open a draft/empty fork PR if the repo's CI only runs on PR events).
3. `cd` into the **target repository root** on that prepared feature branch and run with `--skip-branch`:

```bash
export FFM_SKILL_DIR=~/workspace/ai-tools/skills/jni-to-ffm-migration

# Optional:
# export FFM_UPSTREAM_REMOTE=upstream
# export FFM_UPSTREAM_BRANCH=main
# export FFM_PLAN_FILE=FFM_MIGRATION_PLAN.md           # auto-excluded via .git/info/exclude
# export FFM_PR_DRAFT_FILE=FFM_PR_DRAFT.md             # auto-excluded via .git/info/exclude
# export FFM_SKIP_CI_CHECK=1                           # only for offline testing without GitHub Actions

scala-cli run --workspace "$(mktemp -d)" ~/workspace/ai-tools/flows/jni-to-ffm-migration.sc -- --skip-branch \
  "Port native bindings to JDK 22+ FFM while retaining JNI for older JDKs"
```

- Pass `--skip-branch` so Orca stays on your prepared feature branch (otherwise Orca creates a new branch and pushes won't update a prepared fork PR).
- At **Gate 1**, **Gate 2**, and **Gate 3**, the flow pauses for your interactive `[y/N]` approval.
- After **Gate 3**, review `FFM_PR_DRAFT.md` (local-only, never committed), squash/rebase out Orca's `.orca/runs/*.progress.json` bookkeeping commits if upstream expects clean history, and open the upstream PR manually.

---

## 7. Resuming after interruptions or provider usage limits

Orca caches every completed stage in `.orca/runs/<key>.progress.json` on the feature branch.

If a run stops mid-way (Ctrl-C, CI failure, or hitting a provider usage limit such as Codex's 6-hour window):

1. **Completed stages are already committed and preserved.** Only the interrupted stage's partial working-tree edits are rolled back.
2. **To resume:** re-run the **exact same `scala-cli run ...` command and prompt** (with the same flags such as `--skip-branch`). Orca automatically skips completed stages and resumes from the interrupted stage.
3. **If one provider hits a usage limit and you don't want to wait:** edit `~/.config/orca/settings.properties` to point that role to another logged-in CLI (for example, switch `reviewAgent = codex@high` to `reviewAgent = claude:opus@high`) and re-run the exact same command. Orca re-reads `settings.properties` on every attempt.
