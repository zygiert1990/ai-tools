# AI tools

Reusable skills for AI-assisted development.

## Skills

| Skill | What it does | Setup |
|---|---|---|
| [jni-to-ffm-migration](skills/jni-to-ffm-migration/SKILL.md) | Port Java native bindings from JNI to FFM while retaining JNI, end to end with three user approval gates (plan, benchmarks, PR description). | [SETUP.md](skills/jni-to-ffm-migration/SETUP.md) |
| [perfo-boost](skills/perfo-boost/SKILL.md) | Build-tool-agnostic JVM JMH optimization workflow (macOS & Linux) with baseline traceability, GC measurements, CPU & allocation flamegraphs, comparisons, verification, and code review. | [SETUP.md](skills/perfo-boost/SETUP.md) |

## Layout

Each skill is a self-contained directory under `skills/`:

- `SKILL.md`: the instructions the agent loads;
- `references/`: longer guides the skill points to (optional);
- `scripts/`: helper scripts (optional);
- `SETUP.md`: what you prepare before an agent uses the skill (optional).

## Installing a skill

Copy the skill's whole directory into the agent's skills directory, e.g. `~/.codex/skills/`,
`~/.claude/skills/`, or `~/.copilot/skills/`, then follow its `SETUP.md` if it has one.

## Orca flows

[Orca](https://github.com/VirtusLab/orca) scripts under `flows/` turn each skill into a resumable, stage-enforced workflow. They pull `org.virtuslab::orca:0.2.3` via `scala-cli` using the host JDK (no local Orca checkout required). See [flows/SETUP.md](flows/SETUP.md) for the step-by-step host setup guide.

| Flow | What it orchestrates |
|---|---|
| [perfo-boost.sc](flows/perfo-boost.sc) | Baseline → iterative optimization steps (profile analysis → implement → deterministic `run-all.sh` + `compare_runs.py` → independent review → accept/revert) → summary. |
| [jni-to-ffm-migration.sc](flows/jni-to-ffm-migration.sc) | Discovery → plan (Gate 1) → JNI tests first → CI first → incremental porting (one stage/commit + review per task) → benchmarks (Gate 2) → final review + local PR draft (Gate 3). |

Run from the target repository root:

```bash
scala-cli run --workspace "$(mktemp -d)" /path/to/ai-tools/flows/perfo-boost.sc -- "<goal>"
scala-cli run --workspace "$(mktemp -d)" /path/to/ai-tools/flows/jni-to-ffm-migration.sc -- --skip-branch "<goal>"
```

Pass `--skip-branch` to `jni-to-ffm-migration.sc` when running on the feature branch / fork PR prepared by `SETUP.md` (otherwise Orca creates a new branch and pushes won't trigger PR-only CI workflows). Note that Orca records `.orca/runs/*.progress.json` bookkeeping commits on the branch during execution (cleaned up in a final commit on exit); squash or rebase them out before opening an upstream PR if clean commit history is expected.

Both flows use Orca's role agents (`planningAgent`, `codingAgent`, `reviewAgent`, `reviewAgent.cheap`) rather than hardcoded models.

### Choosing agents and models

Configure which CLI and model backs each role in `~/.config/orca/settings.properties` (global, personal) or `.orca/settings.properties` (per-repo override, takes precedence over global). Each key uses `harness[:model][@effort]`, so you can mix providers (e.g. Anthropic via `claude` and OpenAI via `codex`):

```properties
planningAgent = claude:opus@high
codingAgent   = claude:sonnet@high
reviewAgent   = codex@high
```

- Supported harnesses: `claude`, `codex`, `opencode`, `pi`, `gemini`, `grok`, `antigravity`.
- Omit `:model` (e.g. `codex@high` or `claude`) to use that CLI's own default model.
- Each CLI uses its own local login/subscription; Orca passes model IDs verbatim to the CLI and prints the resolved `agents:` line at startup.

