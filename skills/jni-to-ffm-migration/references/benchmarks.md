# Benchmark project

Model it on [brotli-benchmarks](https://github.com/zygiert1990/brotli-benchmarks) (the more complete
pattern: automatic builds, run directories, comparison script) and
[zstd-benchmarks](https://github.com/zygiert1990/zstd-benchmarks). Read both before writing anything
(if network/GitHub access is restricted, follow the layout and protocol below directly and ask the user
for local copies if needed); adapt to the library's API instead of copying the matrix. The host will
differ from theirs.

## Layout

A separate local git repository next to the project (no remote; the user publishes it). JMH with a
shaded `benchmarks.jar`, `scripts/`, results under `docs/<Benchmark>/<run-id>/`, a readme with the
benchmark table, settings and commands.

## Targets

| Target | Build | Backend |
|---|---|---|
| `main` | pinned baseline: the feature branch's merge base with `upstream/<default>` (after the upstream check at Gate 2) | JNI |
| `jni` | the feature branch | JNI forced (property or `enableMultiRelease=false`) |
| `ffm` | the same build as `jni` | FFM |

- Build every target locally from its commit in a temporary git worktree, same JDK and C toolchain,
  installed as `<version>-MAIN-<commit>` / `<version>-FFM-<commit>`: a new commit is built automatically,
  an outdated build can't be measured by mistake.
- `main` vs `jni` shows what the new Java structure costs on the JNI path; `jni` vs `ffm` compares bindings.
  Native build changes (visibility, LTO, flags) affect `jni`/`ffm` but not `main`: say so when reading it.

## Benchmark classes

Cover every performance-sensitive native call and realistic use. Typical set:

- lifecycle: create + destroy each native object and stream, also on 4 threads;
- one-shot calls: small / medium / large inputs (e.g. 256 B, 16 KiB, 128 KiB), compressible and random,
  a fast and a typical level;
- streaming: buffer sizes from 64 B to 64 KiB; small messages with flush vs buffered;
- output capped per call (many short native calls);
- dictionaries: prepare/close, use;
- anything library-specific (training, frame progression, direct vs heap buffers).

Each class verifies its output outside the measured code (round trips, dictionary really used) and fails
unless the expected backend is active. Fixed-seed random data; a checked-in dataset.

## Settings and runner

- 3 forks, 3 × 3 s warmup, 5 × 5 s measurement; fixed pre-touched heap (e.g. 2 GB G1);
  `--enable-native-access=ALL-UNNAMED`. Profiling: 1 fork, 3 + 3 iterations.
- Modes: `ALL` (default), `GC` (time + heap, `-prof gc`), `NATIVEMEM` and `FLAMEGRAPH` (async-profiler).
- Every invocation creates a new run directory; never overwrite or merge runs. Record JDK, kernel, CPU,
  RAM, commits, JAR and dataset hashes, JMH arguments. Replace the home directory with `~` in all results.
- One runner per checkout (`flock`); prevent suspend on desktops; `--dry-run`; `--fail-fast`.
- A comparison script (Python, no dependencies): per run `comparison.md` + SVG charts for time, heap and
  native allocation; verdicts faster/same/slower from the JMH 99.9% error margins; `docs/summary.md`
  with the geometric mean of ffm/jni per benchmark. Add FFM's own `malloc` to native allocation (the
  profiler doesn't see it).
- Reports use the latest run of each benchmark, and a `GC`-only run has no native chart. When replacing
  results, rerun in `ALL` mode and delete the old runs in one commit.

## Estimating the full run (Gate 2)

Count JMH configurations (method × parameter combination) per benchmark, then per target:

```
GC time        ≈ configs × forks × (warmup + measurement + ~3 s JVM start)   # 3 forks: ~111 s per config
profiling time ≈ profiled cases × modes × (1 fork: 3×3 s + 3×5 s + start ≈ 30 s)
total          ≈ targets × (GC time + profiling time) × ~1.25                # setup, multi-thread cases
```

Calibrate with one smoke benchmark on the actual host and report per-benchmark and total estimates.
Reference: Brotli4j, 54 configurations and 34 profiled cases per target, 3 targets, `ALL` mode:
formula 8.4 h, measured 8.5 h on an i5-8500 (6 cores).

## Host

- Dedicated CPU cores; shared vCPUs make a tight tolerance meaningless. Check steal time
  (`vmstat 1`, `st` column), CPU model, governor/turbo, other load; record them in the run metadata.
- Noise check before Gate 2: run one short benchmark twice and report the run-to-run difference. If it
  exceeds the planned tolerance, say so at the gate: results won't be judgeable on this host.
- Everything for all targets on the same host in the same run.
