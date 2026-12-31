// Iterative JVM JMH optimization flow powered by the perfo-boost scripts.
//> using scala 3.10.1
//> using dep "org.virtuslab::orca:0.2.3"

/** Deterministic outer loop for the `perfo-boost` skill.
  *
  * Mechanical steps (baseline, JMH + GC measurement, async-profiler CPU/alloc
  * flamegraphs, run comparisons, git commits) run in Scala via `os.proc` and
  * Orca stages; AI agents only analyze profiles, implement bounded changes,
  * and perform independent code reviews.
  *
  * Required environment variables:
  *   - `AP_LIB`: path to `libasyncProfiler.dylib` (macOS) or `.so` (Linux)
  *   - `PERFO_JMH_RUNNER`: runner template, e.g. `sbt 'benchmarks/Jmh/run {args}'`
  *   - `PERFO_GROUPS`: comma-separated `group=regex` list, e.g. `core=MyBench`
  *
  * Optional environment variables:
  *   - `PERFO_SCRIPTS_DIR`: path to `skills/perfo-boost/scripts`
  *     (defaults to `<workDir>/skills/perfo-boost/scripts` or `~/.{copilot,claude,codex}/skills/perfo-boost/scripts`)
  *   - `PERFO_RESULTS_DIR`: results root (defaults to `<workDir>/.perfo-boost/results`)
  *   - `PERFO_TEST_CMD`: shell command for focused unit/integration tests
  *   - `PERFO_MT_CHECK_CMD`: optional multi-threaded concurrency check command
  *     (required in `automatic` mode to accept an allocation-only >= 20% reduction)
  *   - `PERFO_MODE`: `semi-automated` (default) or `automatic`
  *   - `PERFO_MAX_STEPS`: maximum optimization steps (default: `5`)
  *   - `PERFO_DOUBLE_BASELINE`: `1` to run `baseline-2` and measure noise
  *   - `PERFO_VERIFY`, `PERFO_VERIFY_ARGS`, `PERFO_PROFILE_INCLUDE`, `PERFO_THRESHOLD_PCT`
  *
  * Example:
  * ```bash
  * export AP_LIB=/opt/homebrew/opt/async-profiler/lib/libasyncProfiler.dylib
  * export PERFO_JMH_RUNNER="sbt 'benchmarks/Jmh/run {args}'"
  * export PERFO_GROUPS="solver=SolverWorkerBenchmark"
  * export PERFO_TEST_CMD="sbt 'core-server-infra-base/testOnly *SolverWorker*'"
  * scala-cli run --workspace "$(mktemp -d)" flows/perfo-boost.sc -- \
  *   "Optimize SolverWorker.processTaskBatch p90 and allocations"
  * ```
  */

import orca.{*, given}
import orca.review.OpenReason

case class PerfoConfig(
    jmhRunner: String,
    groups: List[String],
    scriptsDir: String,
    resultsDir: String,
    testCmd: Option[String],
    mtCheckCmd: Option[String],
    mode: String,
    maxSteps: Int,
    doubleBaseline: Boolean,
    thresholdPct: Double
) derives JsonData

case class OptimizationProposal(
    stop: Boolean,
    stopReason: Option[String],
    slug: String,
    title: String,
    hotspotEvidence: String,
    implementationPlan: String,
    expectedImpact: String
) derives JsonData

case class StepOutcome(
    step: Int,
    runName: String,
    accepted: Boolean,
    summary: String
) derives JsonData

case class AutoVerdict(
    accept: Boolean,
    reason: String
) derives JsonData

def requireEnv(name: String): String =
  sys.env.get(name).map(_.trim).filter(_.nonEmpty).getOrElse(
    throw new IllegalArgumentException(s"Missing required environment variable: $name")
  )

def resolveScriptsDir(workDir: os.Path): String =
  sys.env.get("PERFO_SCRIPTS_DIR").map(_.trim).filter(_.nonEmpty).getOrElse {
    val candidates = List(
      workDir / "skills" / "perfo-boost" / "scripts",
      os.home / ".copilot" / "skills" / "perfo-boost" / "scripts",
      os.home / ".claude" / "skills" / "perfo-boost" / "scripts",
      os.home / ".codex" / "skills" / "perfo-boost" / "scripts"
    )
    candidates.find(p => os.exists(p / "run-all.sh")).map(_.toString).getOrElse(
      throw new IllegalArgumentException(
        "Cannot locate perfo-boost scripts/run-all.sh; set PERFO_SCRIPTS_DIR"
      )
    )
  }

def loadConfig(workDir: os.Path): PerfoConfig =
  val groups = requireEnv("PERFO_GROUPS").split(",").map(_.trim).filter(_.nonEmpty).toList
  if groups.isEmpty then throw new IllegalArgumentException("PERFO_GROUPS must list at least one group=regex")
  val mode = sys.env.getOrElse("PERFO_MODE", "semi-automated").trim.toLowerCase
  if mode != "semi-automated" && mode != "automatic" then
    throw new IllegalArgumentException(s"PERFO_MODE must be 'semi-automated' or 'automatic', got: $mode")
  PerfoConfig(
    jmhRunner = requireEnv("PERFO_JMH_RUNNER"),
    groups = groups,
    scriptsDir = resolveScriptsDir(workDir),
    resultsDir = sys.env.get("PERFO_RESULTS_DIR").map(_.trim).filter(_.nonEmpty)
      .getOrElse((workDir / ".perfo-boost" / "results").toString),
    testCmd = sys.env.get("PERFO_TEST_CMD").map(_.trim).filter(_.nonEmpty),
    mtCheckCmd = sys.env.get("PERFO_MT_CHECK_CMD").map(_.trim).filter(_.nonEmpty),
    mode = mode,
    maxSteps = sys.env.get("PERFO_MAX_STEPS").flatMap(_.toIntOption).getOrElse(5),
    doubleBaseline = sys.env.get("PERFO_DOUBLE_BASELINE").contains("1"),
    thresholdPct = sys.env.get("PERFO_THRESHOLD_PCT").flatMap(_.toDoubleOption).getOrElse(5.0)
  )

def sanitizeSlug(raw: String): String =
  val cleaned = raw.trim.toLowerCase.replaceAll("[^A-Za-z0-9._-]+", "-").replaceAll("^-+|-+$", "")
  if cleaned.isEmpty then "opt" else cleaned.take(48)

def ensureExcludedDir(workDir: os.Path, dir: os.Path): Unit =
  if dir.startsWith(workDir) then
    val rel = dir.relativeTo(workDir).toString.stripSuffix("/") + "/"
    val excludeFile = os.Path(
      os.proc("git", "rev-parse", "--git-path", "info/exclude").call(cwd = workDir).out.text().trim,
      workDir
    )
    val existing = if os.exists(excludeFile) then os.read.lines(excludeFile).map(_.trim) else Seq.empty
    if !existing.contains(rel) then
      os.makeDir.all(excludeFile / os.up)
      os.write.append(excludeFile, s"\n$rel\n")

def runBenchmarks(cfg: PerfoConfig, runName: String, workDir: os.Path): Unit =
  val script = s"${cfg.scriptsDir}/run-all.sh"
  val cmd = List(script, runName, cfg.jmhRunner) ++ cfg.groups
  os.proc(cmd).call(
    cwd = workDir,
    env = Map("PERFO_RESULTS_DIR" -> cfg.resultsDir),
    stdout = os.Inherit,
    stderr = os.Inherit
  )

def runBenchmarksChecked(cfg: PerfoConfig, runName: String, workDir: os.Path): Either[String, Unit] =
  val script = s"${cfg.scriptsDir}/run-all.sh"
  val cmd = List(script, runName, cfg.jmhRunner) ++ cfg.groups
  val res = os.proc(cmd).call(
    cwd = workDir,
    env = Map("PERFO_RESULTS_DIR" -> cfg.resultsDir),
    check = false,
    mergeErrIntoOut = true
  )
  if res.exitCode == 0 then Right(())
  else Left(s"`run-all.sh $runName` exited with ${res.exitCode}:\n${res.out.text().takeRight(3000)}")

def compareRuns(cfg: PerfoConfig, beforeRun: String, afterRun: String, outName: String, workDir: os.Path): os.Path =
  val beforeDir = os.Path(cfg.resultsDir, workDir) / beforeRun
  val afterDir = os.Path(cfg.resultsDir, workDir) / afterRun
  val outDir = os.Path(cfg.resultsDir, workDir) / "comparisons" / outName
  os.proc("python3", s"${cfg.scriptsDir}/compare_runs.py", beforeDir.toString, afterDir.toString, outDir.toString).call(
    cwd = workDir,
    stdout = os.Inherit,
    stderr = os.Inherit
  )
  outDir

def compareRunsChecked(cfg: PerfoConfig, beforeRun: String, afterRun: String, outName: String, workDir: os.Path): Either[String, os.Path] =
  val beforeDir = os.Path(cfg.resultsDir, workDir) / beforeRun
  val afterDir = os.Path(cfg.resultsDir, workDir) / afterRun
  val outDir = os.Path(cfg.resultsDir, workDir) / "comparisons" / outName
  val res = os.proc("python3", s"${cfg.scriptsDir}/compare_runs.py", beforeDir.toString, afterDir.toString, outDir.toString).call(
    cwd = workDir,
    check = false,
    mergeErrIntoOut = true
  )
  if res.exitCode == 0 then Right(outDir)
  else Left(s"`compare_runs.py $beforeRun $afterRun` exited with ${res.exitCode}:\n${res.out.text().takeRight(3000)}")

def collectProfileSummaries(cfg: PerfoConfig, runName: String, workDir: os.Path): String =
  val runDir = os.Path(cfg.resultsDir, workDir) / runName
  val groupNames = cfg.groups.map(_.takeWhile(_ != '='))
  groupNames.map { g =>
    val cpuPath = runDir / g / "cpu" / "profile-summary.md"
    val allocPath = runDir / g / "alloc" / "profile-summary.md"
    val cpu = if os.exists(cpuPath) then os.read(cpuPath) else "(missing cpu profile-summary.md)"
    val alloc = if os.exists(allocPath) then os.read(allocPath) else "(missing alloc profile-summary.md)"
    s"### Group `$g` ($runName)\n\n#### CPU\n$cpu\n\n#### Alloc\n$alloc"
  }.mkString("\n\n---\n\n")

def readIfExists(path: os.Path): String =
  if os.exists(path) then os.read(path) else s"(missing: $path)"

def askApproval(promptText: String)(using FlowContext, Host): Boolean =
  display(promptText)
  print("Accept and commit this optimization step? [y/N]: ")
  val answer = Option(scala.io.StdIn.readLine()).map(_.trim.toLowerCase).getOrElse("")
  answer == "y" || answer == "yes"

flow(OrcaArgs(args)):
  val workDir = summon[FlowContext].workDir
  val baseCfg = loadConfig(workDir)
  // Exclude configured results root before any stage runs so JFRs/flamegraphs are never committed or sent to reviewers.
  ensureExcludedDir(workDir, os.Path(baseCfg.resultsDir, workDir))

  // Allocate a run-scoped results directory inside a cached stage so resumes reuse it
  // while independent fresh runs never collide on `baseline`.
  val runResultsDir = stage("Initialize results namespace"):
    val shortSha = os.proc("git", "rev-parse", "--short", "HEAD").call(cwd = workDir).out.text().trim
    val ts = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    val dir = os.Path(baseCfg.resultsDir, workDir) / s"run-$ts-$shortSha"
    os.makeDir.all(dir)
    ensureExcludedDir(workDir, dir)
    dir.toString

  val cfg = baseCfg.copy(resultsDir = runResultsDir)

  // Stage 0: Deterministic baseline (no LLM tokens spent running JMH).
  val baselineNoiseNote = stage("Baseline measurement"):
    val resultsRoot = os.Path(cfg.resultsDir, workDir)
    // Clean any partial baseline artifacts from an interrupted attempt before re-running.
    os.remove.all(resultsRoot / "baseline")
    os.remove.all(resultsRoot / "baseline-2")
    os.remove.all(resultsRoot / "comparisons" / "baseline-vs-baseline-2")
    display(s"Running baseline with groups: ${cfg.groups.mkString(", ")}")
    runBenchmarks(cfg, "baseline", workDir)
    if cfg.doubleBaseline then
      display("Running baseline-2 to measure run-to-run noise")
      runBenchmarks(cfg, "baseline-2", workDir)
      val noiseDir = compareRuns(cfg, "baseline", "baseline-2", "baseline-vs-baseline-2", workDir)
      readIfExists(noiseDir / "measurements.md")
    else
      "Single baseline captured (set PERFO_DOUBLE_BASELINE=1 to measure run-to-run noise)."

  var lastAcceptedRun = "baseline"
  var rejectedNotes = List.empty[String]
  var keepGoing = true
  var step = 1

  while keepGoing && step <= cfg.maxSteps do
    val currentStep = step
    val currentAccepted = lastAcceptedRun

    val proposal = stage(s"Step $currentStep: Analyze profiles ($currentAccepted)"):
      val profiles = collectProfileSummaries(cfg, currentAccepted, workDir)
      val rejectedContext =
        if rejectedNotes.isEmpty then "None."
        else rejectedNotes.mkString("\n- ", "\n- ", "")

      planningAgent.resultAs[OptimizationProposal].autonomous.run(
        s"""You are running the `perfo-boost` JVM optimization workflow.
           |
           |Goal:
           |$userPrompt
           |
           |Latest accepted run: `$currentAccepted`
           |Primary-metric threshold: ${cfg.thresholdPct}%
           |Baseline noise reference:
           |$baselineNoiseNote
           |
           |Previously rejected proposals (do not repeat unchanged):
           |$rejectedContext
           |
           |Latest CPU & allocation profile summaries (from `$currentAccepted`):
           |$profiles
           |
           |Pick ONE bounded, maintainable optimization justified by frame shares
           |in the latest profiles above. If no worthwhile hotspot remains, set
           |`stop = true` and explain why in `stopReason`.
           |
           |Keep `slug` short kebab-case (e.g. `unbox-activity-heap`).""".stripMargin
      )

    if proposal.stop then
      display(s"Stopping after step ${currentStep - 1}: ${proposal.stopReason.getOrElse("no remaining hotspots")}")
      keepGoing = false
    else
      val baseRunName = s"${sanitizeSlug(proposal.slug)}-step-$currentStep"

      val outcome = stage(s"Step $currentStep: ${proposal.title}"):
        val seed =
          s"""Optimization step $currentStep: ${proposal.title}
             |Hotspot evidence: ${proposal.hotspotEvidence}
             |Plan: ${proposal.implementationPlan}
             |Expected impact: ${proposal.expectedImpact}
             |Rules:
             |- Implement the smallest maintainable change; add characterization tests when behavior is unclear.
             |- Never weaken assertions or modify JMH benchmark annotations (@Fork/@Warmup/@Measurement).
             |- Run focused tests before finishing.""".stripMargin

        val session = codingAgent.session("implementer", seed = seed)
        session.run(
          s"""Implement `${proposal.title}`:
             |${proposal.implementationPlan}
             |
             |${cfg.testCmd.map(c => s"Run focused tests with: `$c`").getOrElse("Run the project's focused unit tests.")}""".stripMargin
        )

        // Deterministic verification check wired into Orca's review loop:
        // runs focused tests + full perfo-boost benchmark + compare_runs.py.
        // Allocates a fresh run directory per review round so fixes can be remeasured.
        var measureRound = 0
        var latestRunName = ""
        var lastMeasuredDiff = ""

        def workingTreeFingerprint(dir: os.Path): String =
          val diff = os.proc("git", "diff", "HEAD", "--", ".", ":(exclude).orca").call(cwd = dir).out.text()
          val status = os.proc("git", "status", "--porcelain", "--", ".", ":(exclude).orca").call(cwd = dir).out.text()
          s"${diff.hashCode}:${status.hashCode}:${diff.length}:${status.length}"

        def runTestsAndMeasure(dir: os.Path): ReviewResult =
          val testFailure = cfg.testCmd.flatMap { testCmd =>
            val testRes = os.proc("bash", "-c", testCmd).call(
              cwd = dir,
              check = false,
              mergeErrIntoOut = true
            )
            if testRes.exitCode != 0 then
              Some(ReviewFinding(
                Title("Focused tests failed"),
                s"Command `$testCmd` exited with ${testRes.exitCode}:\n${testRes.out.text().takeRight(3000)}",
                location = None,
                suggestion = Some("Fix the failing tests before benchmarking."),
                reopens = None
              ))
            else None
          }

          testFailure match
            case Some(finding) => ReviewResult(List(finding))
            case None =>
              val fp = workingTreeFingerprint(dir)
              if latestRunName.nonEmpty && fp == lastMeasuredDiff then
                ReviewResult.empty
              else
                val resultsRoot = os.Path(cfg.resultsDir, dir)
                measureRound += 1
                while os.exists(resultsRoot / s"$baseRunName-r$measureRound") do
                  measureRound += 1
                val roundRunName = s"$baseRunName-r$measureRound"
                runBenchmarksChecked(cfg, roundRunName, dir) match
                  case Left(err) =>
                    ReviewResult(List(ReviewFinding(
                      Title("Benchmark run failed"),
                      err,
                      location = None,
                      suggestion = Some("Fix the benchmark/verification failure or revert the broken change."),
                      reopens = None
                    )))
                  case Right(()) =>
                    compareRunsChecked(cfg, currentAccepted, roundRunName, s"$currentAccepted-vs-$roundRunName", dir) match
                      case Left(err) =>
                        ReviewResult(List(ReviewFinding(
                          Title("Benchmark comparison failed"),
                          err,
                          location = None,
                          suggestion = Some("Fix benchmark output/profile mismatch before continuing."),
                          reopens = None
                        )))
                      case Right(_) =>
                        latestRunName = roundRunName
                        lastMeasuredDiff = fp
                        ReviewResult.empty

        // Measure once before entering the review loop so reviewers receive actual benchmark evidence.
        val initialCheck = runTestsAndMeasure(workDir)
        val initialEvidence =
          if latestRunName.nonEmpty then
            val initialCmpDir = os.Path(cfg.resultsDir, workDir) / "comparisons" / s"$currentAccepted-vs-$latestRunName"
            s"""Initial benchmark evidence (`$currentAccepted` vs `$latestRunName`, results in `${cfg.resultsDir}`):
               |${readIfExists(initialCmpDir / "measurements.md")}""".stripMargin
          else
            s"Initial verification/benchmark check did not complete yet (${initialCheck.findings.map(_.title.value).mkString(", ")})."

        val rejectedHistory =
          if rejectedNotes.isEmpty then "(none)"
          else rejectedNotes.map(n => s"- $n").mkString("\n")

        val reviewTaskDescription =
          s"""$seed
             |
             |Previously rejected approaches:
             |$rejectedHistory
             |
             |$initialEvidence""".stripMargin

        val perfoCheck = new ReviewCheck:
          def name = "perfo-boost-measure"
          def evaluate()(using ctx: FlowContext, ev: InStage, h: Host): ReviewResult =
            runTestsAndMeasure(ctx.workDir)

        val reviewOutcome = reviewAndFixLoop(
          coderSession = session,
          reviewers = allReviewers(reviewAgent),
          task = Task(Title(proposal.title), reviewTaskDescription),
          checks = List(perfoCheck),
          maxFixTurns = 2
        )

        val (followUps, blockingFindings) = reviewOutcome.openFindings.partition { f =>
          f.reason match
            case OpenReason.OutOfScope(_) => true
            case _                        => false
        }
        val reviewClean = reviewOutcome.skipped.isEmpty && blockingFindings.isEmpty
        val measured = latestRunName.nonEmpty
        val cmpDir =
          if measured then os.Path(cfg.resultsDir, workDir) / "comparisons" / s"$currentAccepted-vs-$latestRunName"
          else os.Path(cfg.resultsDir, workDir)
        val measurementsMd =
          if measured then readIfExists(cmpDir / "measurements.md")
          else "(no benchmark measurement completed)"

        val mtCheckOutput: Option[(Boolean, String)] =
          if measured && reviewClean then
            cfg.mtCheckCmd.map { cmd =>
              val res = os.proc("bash", "-c", cmd).call(cwd = workDir, check = false, mergeErrIntoOut = true)
              (res.exitCode == 0, res.out.text().takeRight(3000))
            }
          else None

        val followUpsSection =
          if followUps.isEmpty then ""
          else "\nDeferred follow-ups (non-blocking):\n" + followUps.map(f => s"- ${f.titleLine}: ${f.reasonLine}").mkString("\n") + "\n"

        val mtCheckSection = mtCheckOutput match
          case Some((passed, out)) =>
            s"\nMulti-threaded check (`PERFO_MT_CHECK_CMD`): ${if passed then "PASSED" else "FAILED"}\n$out\n"
          case None => ""

        val summary =
          s"""=== Step $currentStep: ${proposal.title} ($latestRunName vs $currentAccepted) ===
             |Review clean: $reviewClean (blocking findings: ${blockingFindings.size}, follow-ups: ${followUps.size}, skipped: ${reviewOutcome.skipped.isDefined})
             |$followUpsSection$mtCheckSection
             |$measurementsMd""".stripMargin

        val (accepted, rejectReason) =
          if !measured then
            (false, "no benchmark measurement completed (focused tests or check failed)")
          else if !reviewClean then
            (false, s"review did not pass cleanly (blocking=${blockingFindings.size}, skipped=${reviewOutcome.skipped.isDefined})")
          else if cfg.mode == "semi-automated" then
            val ok = askApproval(summary)
            (ok, if ok then "" else "rejected by user at approval gate")
          else
            display(summary)
            val mtClause = mtCheckOutput match
              case Some((true, out)) =>
                s"""- Allocation-only exception IS eligible because the supplementary multi-threaded check passed:
                   |  $out
                   |  You may accept either >= ${cfg.thresholdPct}% primary-metric improvement OR >= 20% gc.alloc.rate.norm reduction supported by this multi-threaded check.""".stripMargin
              case Some((false, out)) =>
                s"""- Supplementary multi-threaded check FAILED:
                   |  $out
                   |  Allocation-only acceptance is NOT allowed; reject unless primary-metric improvement >= ${cfg.thresholdPct}% AND multi-threaded regression is ruled out.""".stripMargin
              case None =>
                s"- No supplementary multi-threaded check was run (`PERFO_MT_CHECK_CMD` not set): allocation-only acceptance is NOT allowed. Require primary-metric improvement >= ${cfg.thresholdPct}%."

            val verdict = reviewAgent.cheap.resultAs[AutoVerdict].autonomous.run(
              s"""Decide whether to accept this optimization step under `perfo-boost` automatic mode:
                 |- Primary-metric improvement threshold: ${cfg.thresholdPct}%.
                 |$mtClause
                 |- No other benchmark group may regress beyond noise, and gc.alloc.rate.norm must not regress.
                 |
                 |Baseline noise reference:
                 |$baselineNoiseNote
                 |
                 |Comparison (`$currentAccepted` vs `$latestRunName`):
                 |$measurementsMd""".stripMargin
            )
            display(s"Automatic verdict: accept=${verdict.accept} (${verdict.reason})")
            (verdict.accept, verdict.reason)

        if !accepted then
          // Restore BOTH index and working tree to HEAD while preserving `.orca/` and benchmark results,
          // then verify restoration before recording the rejection so Orca never commits rejected edits.
          val resetRes = os.proc("git", "reset", "--hard", "HEAD").call(cwd = workDir, check = false, mergeErrIntoOut = true)
          if resetRes.exitCode != 0 then
            fail(s"Failed to reset rejected step $currentStep to HEAD:\n${resetRes.out.text().trim}")
          val resultsPath = os.Path(cfg.resultsDir, workDir)
          val cleanExcludes = List("-e", ".orca") ++ (
            if resultsPath.startsWith(workDir) then List("-e", resultsPath.relativeTo(workDir).toString)
            else Nil
          )
          val cleanRes = os.proc(List("git", "clean", "-fd") ++ cleanExcludes).call(cwd = workDir, check = false, mergeErrIntoOut = true)
          if cleanRes.exitCode != 0 then
            fail(s"Failed to clean untracked files after rejecting step $currentStep:\n${cleanRes.out.text().trim}")
          val remaining = os.proc("git", "status", "--porcelain", "--", ".", ":(exclude).orca")
            .call(cwd = workDir).out.text().trim
          if remaining.nonEmpty then
            fail(s"Working tree was not clean after rejecting step $currentStep; refusing to continue:\n$remaining")
          display(s"Rejected step $currentStep (`$latestRunName`): $rejectReason. Working tree restored to `$currentAccepted`.")
          StepOutcome(currentStep, latestRunName, accepted = false, summary = rejectReason)
        else
          StepOutcome(currentStep, latestRunName, accepted = true, summary = summary)

      if outcome.accepted then
        lastAcceptedRun = outcome.runName
      else
        rejectedNotes = rejectedNotes :+ s"${proposal.title} (${outcome.runName}): ${outcome.summary}"

    step += 1

  // Final cumulative comparison against baseline.
  if lastAcceptedRun != "baseline" then
    val finalCmp = compareRuns(cfg, "baseline", lastAcceptedRun, s"baseline-vs-$lastAcceptedRun", workDir)
    display(s"Final cumulative comparison (baseline vs $lastAcceptedRun):\n" + readIfExists(finalCmp / "measurements.md"))
