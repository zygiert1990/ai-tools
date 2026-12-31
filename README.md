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
