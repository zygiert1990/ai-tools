# Perfo Boost: agent machine setup

Prepare these tools on the machine where the agent will run JMH benchmarks and async-profiler.

1. **OS:** macOS or Linux (Bash 3.2+).

2. **Python 3.10+:** `python3` on `PATH` (standard library only; no `pip` packages needed).
   - macOS ships Python 3.9 as `/usr/bin/python3`; install Python 3.10+ (e.g., via Homebrew `brew install python`) and ensure it comes first on `PATH`.

3. **Java / JDK & JMH build tool:**
   - `java` on `PATH` matching the target project's JDK.
   - Your project's build tool (`sbt`, `mvn`, `./gradlew`, `mill`) or a prebuilt JMH uber-jar (JMH ≥ 1.33 recommended for `-prof gc` and `-prof async`).

4. **async-profiler (≥ 2.9, including `jfrconv`):**
   - Download an official release from <https://github.com/async-profiler/async-profiler/releases> (or install via Homebrew on macOS: `brew install async-profiler`).
   - Export `AP_LIB` pointing to the shared library:
     - macOS: `export AP_LIB=/path/to/async-profiler/lib/libasyncProfiler.dylib`
     - Linux: `export AP_LIB=/path/to/async-profiler/lib/libasyncProfiler.so`
   - Ensure `jfrconv` is executable at `$AP_LIB/../../bin/jfrconv`, on `PATH`, or pointed to via `export PERFO_JFRCONV=/path/to/jfrconv`.
   - **macOS Gatekeeper:** if you extracted a GitHub release tarball manually, clear quarantine once:
     ```bash
     xattr -dr com.apple.quarantine /path/to/async-profiler
     ```
   - **Linux `perf_events`:** enable kernel profiling permissions for hardware CPU sampling (otherwise async-profiler falls back to `itimer`):
     ```bash
     sudo sysctl kernel.perf_event_paranoid=1
     sudo sysctl kernel.kptr_restrict=0
     ```
     *(In Docker, run with `--cap-add SYS_ADMIN` or an appropriate seccomp profile.)*

5. **Git & results directory:**
   - Start from a clean `git status` before creating the baseline.
   - Add `.perfo-boost/` to `.gitignore` (or `.git/info/exclude`), or set `PERFO_RESULTS_DIR` to a directory outside the repository.
