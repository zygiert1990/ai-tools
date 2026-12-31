# Benchmark-driven optimization workflow

## Session setup (once before starting)

- Collect all 7 required inputs from `SKILL.md`, including the user's **preferred code-review model** and **execution mode** (`semi-automated` default vs `automatic`).
- Require a **clean `git status`** before creating the baseline (ask the user to commit or stash unrelated edits first) and record the baseline commit SHA as the initial "last accepted commit".
- Ensure the results directory (default `.perfo-boost/results`) is gitignored (or set `PERFO_RESULTS_DIR` outside the repository) so benchmark artifacts do not pollute `git status`.
- Verify the machine is idle (no overlapping builds, tests, or heavy background load).

## Baseline

- Create an independent baseline (`baseline`) before changing code.
- When run-to-run stability is unknown, run a second identical baseline (`baseline-2`) and run `compare_runs.py` between `baseline` and `baseline-2` to measure observed noise before setting expectations.
- Run all named benchmark groups sequentially.
- Use benchmark annotations unchanged in `measure` mode (do not override forks, warmups, iterations, or timing).
- Attach JMH's `gc` profiler to every baseline and candidate measurement.
- Always collect CPU and allocation JFR recordings and flamegraphs (`-f 1` in `cpu`/`alloc` modes).
- Treat `gc.alloc.rate.norm` as the primary allocation signal.

## Traceability

- Name candidate runs `<proposal>-iteration-<n>`.
- Each run captures timestamp, commit, branch, dirty state, binary patch (`repository.patch` including untracked non-result files), patch hash, Java version, OS, CPU, memory, command, and console output.
- Keep one logical optimization per accepted commit, and always commit an accepted step before starting the next step:
  - In **semi-automated mode** (default), wait for explicit user approval before committing.
  - In **automatic mode**, commit automatically once tests, verification, benchmark criteria, and code review pass with no unresolved blocking issues.
- Record the previous accepted run and both incremental (vs previous accepted) and cumulative (vs baseline) results.
- If a run fails partway through, inspect the failed mode's `console.log`, remove only the failed mode directory (it has no `.completed` marker), and re-run with `PERFO_SKIP_EXISTING=1` (which verifies provenance against `.completed` before skipping), or start a fresh run name.

## Optimization cycle

1. Inspect CPU and allocation `profile-summary.md` and flamegraphs (`.collapsed` and `.html`) from the **latest accepted run** (not from an earlier plan or stale baseline).
2. Select one bounded optimization justified by frame shares in the latest profiles.
3. Add characterization tests first when behavior is unclear.
4. Implement the smallest maintainable change.
5. Run focused unit/integration tests.
6. If benchmark verification exists (`PERFO_VERIFY=1`), confirm it passes (exit code 0 and verification assertions succeeded in `console.log`) before trusting measurements.
7. Run full GC measurement, CPU profile, and allocation profile via `run-all.sh`.
8. Compare with the previous accepted run via `compare_runs.py`.
9. Run code review using the user-selected review model (before accepting/committing the step). If the review requires any code changes, apply them and re-run steps 5–8 as `<proposal>-iteration-<n+1>` so measurements match the final code.
10. **Accept/reject and commit before proceeding:**
    - **Semi-automated mode (default):** present the comparison, profile diff, and review findings, then **stop and ask the user** to accept or reject. Once accepted, create a commit for this step (referencing the run name in the commit message) before starting the next step.
    - **Automatic mode:** accept and **create a commit for this step** before moving to step 11 only when all of the following hold:
      1. Unit/integration tests and benchmark verification (`PERFO_VERIFY=1`, if supported) pass.
      2. Code review has no unresolved blocking findings.
      3. Target benchmark(s) meet `PERFO_THRESHOLD_PCT` (or deliver a `≥ 20%` `gc.alloc.rate.norm` reduction confirmed by a multi-threaded check, unless the user specified another threshold) and exceed observed baseline-vs-`baseline-2` noise.
      4. No other benchmark group regresses beyond observed noise, and `gc.alloc.rate.norm` does not regress.
      Otherwise reject the step and restore the working tree to the last accepted commit (reverting only this step's modified and newly created files — never wiping unrelated user edits).
11. **Mandatory re-evaluation after every step:**
    - **If accepted:** re-read the newly accepted run's CPU and allocation `profile-summary.md`, flamegraphs (`.collapsed` / `.html`), and `compare_runs.py` profile diffs (`profiles/*.md`). Treat any earlier optimization plan or candidate list as hypotheses only — re-rank remaining candidates, drop any whose hotspot shrank or shifted, and justify the next proposal using frame shares from the newest profiles.
    - **If rejected:** inspect the just-measured rejected run's profiles to record why it underperformed, restore the working tree to the last accepted commit, and re-evaluate the remaining candidates against the latest accepted run's profiles (incorporating what the rejected attempt revealed).

Attempt at most three measured iterations for a single proposal before reassessing or abandoning it.

## Interpretation

- Respect the JMH benchmark mode:
  - `SampleTime` (`sample`): primary metric is `p90` (lower is better; improvement = `(before - after) / before`).
  - `AverageTime` (`avgt`) / `SingleShotTime` (`ss`): primary metric is `score` (lower is better; improvement = `(before - after) / before`).
  - `Throughput` (`thrpt`): primary metric is `score` (higher is better; improvement = `(after - before) / before`).
- Lower normalized bytes per operation (`gc.alloc.rate.norm`) is better.
- Require primary-metric gains to exceed observed run-to-run variance.
- The default 5% threshold (`PERFO_THRESHOLD_PCT=5.0`) is a guide, not a substitute for distribution, allocation, and profile evidence.
- Never accept an optimization solely from one noisy percentile.
- For large allocation-reduction wins (`gc.alloc.rate.norm`) whose single-threaded latency looks flat (short-lived Eden TLAB allocations have tiny single-thread GC pauses), run a supplementary multi-threaded JMH check (e.g., `-t 4`, only after confirming benchmark `@State` thread-safety, and repeat to check stability) to measure real wall-clock and GC-pause impact under concurrent load — while keeping standard single-threaded measurements unchanged for baseline continuity.

## Review

Launch a code-review agent before committing each candidate optimization step using the **user-selected review model** chosen at session start (if unavailable, stop and ask — never silently substitute). Provide the reviewer with:

- Captured `repository.patch` (or diff against the last accepted commit).
- Design rationale and invariants.
- Characterization/unit tests added or run.
- Previous and candidate result directories.
- Raw and percentage comparisons (`measurements.md`).
- Profile changes and remaining hotspots.
- Rejected approaches and why.

Instruct reviewers to prefer LSP for workspace code relationships and Cellar for unfamiliar JVM dependency APIs **when those tools are available**, and to state any tool failures before falling back.
