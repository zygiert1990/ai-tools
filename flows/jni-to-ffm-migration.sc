// End-to-end JNI -> Foreign Function & Memory (FFM, JDK 22+) migration flow.
//> using scala 3.10.1
//> using dep "org.virtuslab::orca:0.2.3"

/** Deterministic Orca workflow implementing the `jni-to-ffm-migration` skill:
  *
  *   1. Discover native surface, OS/arch/JDK matrix, Maven Central baseline, CI
  *   2. Plan + Gate 1 (explicit human approval before any code change)
  *   3. Tests first on JNI (reviewed + committed)
  *   4. CI first: build artifacts once, test across matrix, push & check CI
  *   5. Port incrementally: one stage/commit per task, independent review each,
  *      push & verify CI per step
  *   6. Benchmarks + upstream check + Gate 2 (human approval before full run)
  *   7. Final whole-run review + upstream check + local PR draft + Gate 3
  *      (never opens upstream PRs automatically)
  *
  * Optional environment variables:
  *   - `FFM_SKILL_DIR`: directory containing `SKILL.md` and `references/benchmarks.md`
  *     (defaults to `<workDir>/skills/jni-to-ffm-migration` or `~/.{copilot,claude,codex}/skills/jni-to-ffm-migration`)
  *   - `FFM_UPSTREAM_REMOTE`: upstream git remote name (default: `upstream`)
  *   - `FFM_UPSTREAM_BRANCH`: upstream default branch (default: `main`)
  *   - `FFM_PLAN_FILE`: local untracked plan file (default: `FFM_MIGRATION_PLAN.md`)
  *   - `FFM_PR_DRAFT_FILE`: local untracked PR draft file (default: `FFM_PR_DRAFT.md`)
  *   - `FFM_SKIP_CI_CHECK`: set to `1` only when testing offline without GitHub Actions CI
  *
  * Example (pass `--skip-branch` when running on a feature branch / fork PR prepared by `SETUP.md`):
  * ```bash
  * scala-cli run --workspace "$(mktemp -d)" flows/jni-to-ffm-migration.sc -- --skip-branch \
  *   "Port native bindings to JDK 22+ FFM while retaining JNI for older JDKs"
  * ```
  */

import orca.{*, given}
import orca.review.OpenReason

case class GateDecision(
    approved: Boolean,
    notes: String
) derives JsonData

case class DiscoveryReport(
    libraryName: String,
    latestMavenCentralRelease: String,
    nativeMethodCount: Int,
    supportedPlatformsAndJdks: String,
    ciSummary: String,
    recommendedJavaLayout: String,
    risksAndOpenQuestions: String
) derives JsonData

case class UpstreamCheckReport(
    behindCount: Int,
    commitsSummary: String,
    wouldConflict: String
) derives JsonData

case class BenchmarkVerdict(
    passed: Boolean,
    casesSummary: String,
    regressions: List[String],
    roundsUsed: Int,
    codeModified: Boolean
) derives JsonData

case class FinalReviewResult(
    outcome: ReviewOutcome,
    codeChanged: Boolean
) derives JsonData

def loadSkillContext(workDir: os.Path): String =
  val skillDir = sys.env.get("FFM_SKILL_DIR").map(_.trim).filter(_.nonEmpty)
    .map(p => os.Path(p, workDir))
    .getOrElse {
      val candidates = List(
        workDir / "skills" / "jni-to-ffm-migration",
        os.home / ".copilot" / "skills" / "jni-to-ffm-migration",
        os.home / ".claude" / "skills" / "jni-to-ffm-migration",
        os.home / ".codex" / "skills" / "jni-to-ffm-migration"
      )
      candidates.find(p => os.exists(p / "SKILL.md")).getOrElse(
        throw new IllegalArgumentException(
          "Cannot locate jni-to-ffm-migration/SKILL.md; set FFM_SKILL_DIR"
        )
      )
    }
  val skillMd = os.read(skillDir / "SKILL.md")
  val benchMd =
    if os.exists(skillDir / "references" / "benchmarks.md") then
      "\n\n---\n\n" + os.read(skillDir / "references" / "benchmarks.md")
    else ""
  skillMd + benchMd

def runUpstreamCheck(workDir: os.Path, remote: String, defaultBranch: String): UpstreamCheckReport =
  val fetchRes = os.proc("git", "fetch", remote).call(cwd = workDir, check = false, mergeErrIntoOut = true)
  if fetchRes.exitCode != 0 then
    UpstreamCheckReport(
      behindCount = -1,
      commitsSummary = s"Could not fetch `$remote` (exit ${fetchRes.exitCode}): ${fetchRes.out.text().trim}",
      wouldConflict = "unknown"
    )
  else
    val ref = s"$remote/$defaultBranch"
    val logRes = os.proc("git", "log", "--oneline", s"HEAD..$ref").call(cwd = workDir, check = false, mergeErrIntoOut = true)
    val lines = logRes.out.lines().map(_.trim).filter(_.nonEmpty).toList
    val conflict =
      if lines.isEmpty then "no (up to date)"
      else
        val mt = os.proc("git", "merge-tree", "--write-tree", "HEAD", ref).call(cwd = workDir, check = false, mergeErrIntoOut = true)
        mt.exitCode match
          case 0 => "no (clean merge-tree)"
          case 1 => "yes (merge-tree reported conflicts)"
          case n => s"unknown (git merge-tree exited $n: ${mt.out.text().trim.take(200)})"
    UpstreamCheckReport(
      behindCount = lines.size,
      commitsSummary = if lines.isEmpty then "Up to date." else lines.mkString("\n"),
      wouldConflict = conflict
    )

def gitHeadSha(workDir: os.Path): String =
  os.proc("git", "rev-parse", "HEAD").call(cwd = workDir).out.text().trim

def ensureExcludedLocalFile(workDir: os.Path, relPath: String)(using FlowContext): os.Path =
  val target = os.Path(relPath, workDir)
  val tracked = os.proc("git", "ls-files", "--error-unmatch", relPath).call(cwd = workDir, check = false)
  if tracked.exitCode == 0 then
    fail(s"Configured local file `$relPath` is already tracked by git; refusing to overwrite or commit it.")
  val excludeFile = os.Path(
    os.proc("git", "rev-parse", "--git-path", "info/exclude").call(cwd = workDir).out.text().trim,
    workDir
  )
  val existing = if os.exists(excludeFile) then os.read.lines(excludeFile) else Seq.empty
  if !existing.exists(_.trim == relPath) then
    os.makeDir.all(excludeFile / os.up)
    os.write.append(excludeFile, s"\n$relPath\n")
  target

def resolveOriginRepo(workDir: os.Path)(using FlowContext): String =
  val urlRes = os.proc("git", "remote", "get-url", "origin").call(cwd = workDir, check = false, mergeErrIntoOut = true)
  if urlRes.exitCode != 0 then
    fail(s"Could not resolve `origin` remote URL:\n${urlRes.out.text().trim}")
  val url = urlRes.out.text().trim
  val ghPattern = """(?:github\.com[:/])([^/\s]+/[^/\s]+?)(?:\.git)?$""".r
  ghPattern.findFirstMatchIn(url) match
    case Some(m) => m.group(1)
    case None =>
      val viewRes = os.proc("gh", "repo", "view", url, "--json", "nameWithOwner", "--jq", ".nameWithOwner")
        .call(cwd = workDir, check = false, mergeErrIntoOut = true)
      if viewRes.exitCode == 0 && viewRes.out.text().trim.nonEmpty then viewRes.out.text().trim
      else fail(s"Could not determine GitHub `owner/repo` for `origin` ($url):\n${viewRes.out.text().trim}")

def requireCleanReview(label: String, outcome: ReviewOutcome)(using FlowContext, Host): ReviewOutcome =
  outcome.skipped.foreach { reason =>
    fail(s"$label was skipped (${reason.describe}); refusing to commit or push unreviewed changes.")
  }
  val (followUps, blocking) = outcome.openFindings.partition { f =>
    f.reason match
      case OpenReason.OutOfScope(_) => true
      case _                        => false
  }
  if followUps.nonEmpty then
    val items = followUps.map(f => s"- ${f.titleLine}: ${f.reasonLine}").mkString("\n")
    display(s"[$label] Deferred out-of-scope follow-up(s) (non-blocking):\n$items")
  if blocking.nonEmpty then
    val titles = blocking.map(f => s"- ${f.titleLine}: ${f.reasonLine}").mkString("\n")
    fail(s"$label left ${blocking.size} blocking finding(s); refusing to commit or push:\n$titles")
  outcome

def pushAndVerifyCi(workDir: os.Path, label: String)(using FlowContext, Host, WorkspaceWrite): Unit =
  git.push().orThrow
  if sys.env.get("FFM_SKIP_CI_CHECK").contains("1") then
    display(s"[$label] FFM_SKIP_CI_CHECK=1 — skipping GitHub Actions CI verification.")
  else
    val originRepo = resolveOriginRepo(workDir)
    val sha = gitHeadSha(workDir)
    display(s"[$label] Waiting for GitHub Actions CI runs on $originRepo @ $sha...")
    // Poll briefly for workflows triggered by the push to register on the fork.
    var runIds: List[String] = Nil
    var attempt = 0
    while runIds.isEmpty && attempt < 12 do
      val listRes = os.proc(
        "gh", "run", "list",
        "--repo", originRepo,
        "--commit", sha,
        "--json", "databaseId",
        "--jq", ".[].databaseId"
      ).call(cwd = workDir, check = false, mergeErrIntoOut = true)
      if listRes.exitCode != 0 then
        fail(s"[$label] Failed to query GitHub Actions CI via `gh run list --repo $originRepo --commit $sha`:\n${listRes.out.text().trim}")
      runIds = listRes.out.lines().map(_.trim).filter(_.nonEmpty).toList
      if runIds.isEmpty then
        attempt += 1
        Thread.sleep(5000L)

    if runIds.isEmpty then
      fail(s"[$label] No GitHub Actions CI runs registered on $originRepo for commit $sha within 60s. Verify workflows are enabled on the fork (or set FFM_SKIP_CI_CHECK=1 for offline testing).")

    for id <- runIds do
      display(s"[$label] Watching CI run $id on $originRepo ($sha)...")
      val watchRes = os.proc("gh", "run", "watch", "--repo", originRepo, id, "--exit-status").call(
        cwd = workDir,
        check = false,
        stdout = os.Inherit,
        stderr = os.Inherit
      )
      if watchRes.exitCode != 0 then
        fail(s"[$label] GitHub Actions CI run $id failed on $originRepo ($sha). Inspect with `gh run view --repo $originRepo $id --log-failed`.")

def humanGate(gateName: String, summary: String)(using FlowContext, Host): GateDecision =
  display(s"\n==================== $gateName ====================\n$summary\n===================================================")
  print(s"$gateName — approve to continue? [y/N]: ")
  val ans = Option(scala.io.StdIn.readLine()).map(_.trim.toLowerCase).getOrElse("")
  if ans != "y" && ans != "yes" then
    fail(s"$gateName not approved. Review the summary/plan, adjust if needed, and re-run to resume at $gateName.")
  print(s"$gateName — optional decisions/notes (press Enter for none): ")
  val notes = Option(scala.io.StdIn.readLine()).map(_.trim).getOrElse("")
  GateDecision(approved = true, notes = notes)

flow(OrcaArgs(args)):
  val workDir = summon[FlowContext].workDir
  val skillRules = loadSkillContext(workDir)
  val upstreamRemote = sys.env.getOrElse("FFM_UPSTREAM_REMOTE", "upstream")
  val upstreamBranch = sys.env.getOrElse("FFM_UPSTREAM_BRANCH", "main")
  val planFile = sys.env.getOrElse("FFM_PLAN_FILE", "FFM_MIGRATION_PLAN.md")
  val prDraftFile = sys.env.getOrElse("FFM_PR_DRAFT_FILE", "FFM_PR_DRAFT.md")

  // 1. Discover (read-only)
  val discovery = stage("1. Discover native surface & baseline"):
    planningAgent.resultAs[DiscoveryReport].autonomous.run(
      s"""Follow step 1 (Discover) of the JNI-to-FFM migration skill below.
         |Inventory native methods (C calls, ownership, lifetimes, buffer conventions),
         |supported OS/architectures/JDKs, published artifacts, latest Maven Central release,
         |and CI workflows. Do NOT edit any files.
         |
         |User request:
         |$userPrompt
         |
         |Skill reference:
         |$skillRules""".stripMargin
    )

  // 2. Plan + Gate 1
  val plan = stage("2. Plan migration"):
    Plan.interactive.from(
      s"""Create a step-by-step JNI-to-FFM migration plan for `${discovery.libraryName}`.
         |
         |Discovery summary:
         |- Latest release baseline: ${discovery.latestMavenCentralRelease}
         |- Native methods: ${discovery.nativeMethodCount}
         |- Platforms/JDKs: ${discovery.supportedPlatformsAndJdks}
         |- CI: ${discovery.ciSummary}
         |- Recommended Java layout: ${discovery.recommendedJavaLayout}
         |- Risks/open questions: ${discovery.risksAndOpenQuestions}
         |
         |Each task in `plan.tasks` must be ONE coherent incremental porting commit
         |(after tests-first and CI-first, which run in dedicated stages before `plan.tasks`).
         |
         |User request:
         |$userPrompt
         |
         |Skill rules:
         |$skillRules""".stripMargin,
      planningAgent
    ).reviewed().value

  val gate1 = stage("Gate 1: Approve migration plan"):
    val taskList = plan.tasks.zipWithIndex.map((t, i) => s"  ${i + 1}. ${t.title.value}").mkString("\n")
    humanGate(
      "Gate 1 — Plan approval",
      s"""Library: ${discovery.libraryName} (baseline: ${discovery.latestMavenCentralRelease})
         |Layout recommendation: ${discovery.recommendedJavaLayout}
         |Configured reviewer role: `${reviewAgent.name}` (to change it, reject Gate 1, update `reviewAgent` in `.orca/settings.properties` or `~/.config/orca/settings.properties`, and re-run)
         |Risks/questions: ${discovery.risksAndOpenQuestions}
         |
         |Planned porting tasks:
         |$taskList
         |
         |Brief:
         |${plan.brief}""".stripMargin
    )

  val sharedSeed =
    s"""Library: ${discovery.libraryName} (Maven Central baseline: ${discovery.latestMavenCentralRelease})
       |Gate 1 user notes: ${gate1.notes}
       |Local plan file (untracked via .git/info/exclude): $planFile
       |
       |Plan brief:
       |${plan.brief}
       |
       |Mandatory JNI-to-FFM engineering rules:
       |$skillRules""".stripMargin

  // 3. Tests first (must pass on JNI before any FFM code)
  val testsReview = stage("3. Tests first on JNI"):
    ensureExcludedLocalFile(workDir, planFile)
    val session = codingAgent.session("tests-first", seed = sharedSeed)
    session.run(
      s"""Follow step 3 (Tests first):
         |- Add happy-path and error-path tests for every native method, including glue logic
         |  (check order, odd return values, dictionaries, streams, lifecycle).
         |- Verify every test passes on JNI before any FFM porting begins.
         |- Ensure `$planFile` remains excluded via `.git/info/exclude` (never committed).""".stripMargin
    )
    requireCleanReview(
      "3. Tests first on JNI",
      reviewThenFix(
        coderSession = session,
        reviewers = allReviewers(reviewAgent),
        task = Task(Title("Tests first on JNI"), "Comprehensive JNI baseline tests before FFM port")
      )
    )

  // 4. CI first + push + verify CI
  val ciReview = stage("4. CI first (multi-release + native exports)"):
    val session = codingAgent.session("ci-setup", seed = sharedSeed)
    session.run(
      """Follow step 4 (CI first):
        |- Build Java artifacts once (multi-release JAR) and each native library once.
        |- Test the exact packaged JAR across the platform/JDK matrix (JDK 22+ FFM, JDK 22+ JNI forced, older JDK JNI, module path if modular).
        |- Validate JAR structure (`jar --validate`, `javap --multi-release 8` vs `22`) and native exports on every platform.""".stripMargin
    )
    requireCleanReview(
      "4. CI first",
      reviewThenFix(
        coderSession = session,
        reviewers = allReviewers(reviewAgent),
        task = Task(Title("CI first"), "Packaged JAR + native export CI matrix")
      )
    )

  stage("4b. Push CI setup & verify CI"):
    pushAndVerifyCi(workDir, "4b. CI setup")

  // 5. Port incrementally: one stage/commit per task, independent review each, push & verify CI per step
  val taskReviews =
    for task <- plan.tasks yield
      val review = stage(s"5. Port: ${task.title.value}"):
        val session = codingAgent.session("porter", seed = sharedSeed)
        session.run(
          s"""Implement porting task `${task.title.value}`:
             |${task.description}
             |
             |Follow all rules in the skill (lazy linking, canonicalLayouts, critical vs plain downcalls,
             |malloc/free over Arena.ofShared, native symbol isolation, exact JNI behaviour parity).
             |Run all tests on both JNI and FFM before finishing.""".stripMargin
        )
        requireCleanReview(
          s"5. Port: ${task.title.value}",
          reviewAndFixLoop(
            coderSession = session,
            reviewers = allReviewers(reviewAgent),
            task = task,
            maxFixTurns = 3
          )
        )

      stage(s"5b. Push & verify CI: ${task.title.value}"):
        pushAndVerifyCi(workDir, s"5b. ${task.title.value}")

      review

  // 6. Benchmarks setup + smoke run + upstream check + Gate 2
  val benchPrepSummary = stage("6. Build benchmark repo & smoke test"):
    val session = codingAgent.session("benchmarks-prep", seed = sharedSeed)
    session.run(
      """Follow step 6 & `references/benchmarks.md`:
        |- Build the separate local benchmark repository next to this repo (never push it).
        |- Cover lifecycle, one-shot, streaming, and library-specific paths for `main`, `jni`, `ffm`.
        |- Run a smoke test verifying outputs and active backend, plus a host noise check.
        |- Compute the estimated full-run duration per benchmark and in total.""".stripMargin
    )
    val upstream = runUpstreamCheck(workDir, upstreamRemote, upstreamBranch)
    s"Upstream check ($upstreamRemote/$upstreamBranch): ${upstream.behindCount} commit(s) behind, conflict=${upstream.wouldConflict}\n${upstream.commitsSummary}"

  val gate2 = stage("Gate 2: Approve full benchmark run"):
    humanGate(
      "Gate 2 — Benchmarks & upstream check",
      s"""Smoke run completed.
         |$benchPrepSummary
         |
         |Confirm benchmark matrix, host, and whether to proceed with the full run (or rebase first).""".stripMargin
    )

  // Alternate benchmark-measurement stages and reviewed optimization-commit stages (up to 2 fix rounds)
  // so every benchmark round measures a real committed HEAD in the worktree-based benchmark runner.
  var benchRound = 1
  val maxFixRounds = 2
  var benchVerdictOpt: Option[BenchmarkVerdict] = None
  var benchFixReviews: List[ReviewOutcome] = Nil

  while benchVerdictOpt.isEmpty do
    val r = benchRound
    val headSha = gitHeadSha(workDir)
    val shortSha = headSha.take(8)
    val verdict = stage(s"6b. Run full benchmarks (round $r @ $shortSha)"):
      codingAgent.resultAs[BenchmarkVerdict].autonomous.run(
        s"""$sharedSeed
           |
           |Gate 2 approved (notes: ${gate2.notes}).
           |Measure the currently committed HEAD ($headSha) with the full benchmark matrix (`main`, `jni`, `ffm`)
           |and generate comparison reports. Do NOT edit repository source code in this stage.
           |
           |Return a structured `BenchmarkVerdict`:
           |- `passed = true` ONLY if every planned case completed cleanly and FFM >= JNI within tolerance.
           |- Otherwise set `passed = false`, list each regression in `regressions`, and set `roundsUsed = $r`.""".stripMargin
      )

    if verdict.passed && verdict.regressions.isEmpty then
      benchVerdictOpt = Some(verdict)
    else if r > maxFixRounds then
      // Put the cap decision inside a stage so the user can either stop (make a manual fix commit,
      // which changes HEAD and forces a fresh measurement on resume) or explicitly approve an override.
      val overrideDecision = stage(s"6b-override. Benchmark regression decision (@ $shortSha)"):
        humanGate(
          "Benchmark gate cap reached — override or stop",
          s"""Benchmark gate still failing after $maxFixRounds optimization round(s) (round $r @ $headSha).
             |Regressions: ${verdict.regressions.mkString("; ")}
             |Summary:
             |${verdict.casesSummary}
             |
             |Approve ONLY to proceed despite these regressions (e.g. accepted trade-off);
             |otherwise decline, commit a manual fix, and re-run to re-measure the new HEAD.""".stripMargin
        )
      benchVerdictOpt = Some(verdict.copy(casesSummary = s"${verdict.casesSummary}\n\n[User override at $shortSha: ${overrideDecision.notes}]"))
    else
      val fixReview = stage(s"6b-fix. Optimize FFM regression (round $r)"):
        val session = codingAgent.session(s"bench-opt-$r", seed = sharedSeed)
        session.run(
          s"""Full benchmark round $r (@ $headSha) found FFM regression(s):
             |${verdict.regressions.mkString("\n- ", "\n- ", "")}
             |
             |Summary:
             |${verdict.casesSummary}
             |
             |Profile the regressing case(s), implement a clean fix, and run all JNI and FFM tests.
             |Do NOT re-run the full benchmark matrix here — the next stage will measure the committed fix.""".stripMargin
        )
        requireCleanReview(
          s"6b-fix. Optimize FFM regression (round $r)",
          reviewAndFixLoop(
            coderSession = session,
            reviewers = allReviewers(reviewAgent),
            task = Task(Title(s"Optimize FFM benchmark regression (round $r)"), verdict.regressions.mkString("; ")),
            maxFixTurns = 3
          )
        )
      benchFixReviews = benchFixReviews :+ fixReview
      benchRound += 1

  val benchVerdict = benchVerdictOpt.get

  // 7. Final whole-run review + re-verify benchmarks if review modified code + push & CI + local PR draft + Gate 3
  val finalReview = stage("7. Final whole-run review"):
    val shaBefore = gitHeadSha(workDir)
    val finalFixer = codingAgent.session("final-fixer", seed = sharedSeed)
    val outcome = requireCleanReview(
      "7. Final whole-run review",
      reviewAndFixLoop(
        coderSession = finalFixer,
        reviewers = allReviewers(reviewAgent),
        task = Task(Title(s"Whole JNI-to-FFM port for ${discovery.libraryName}"), plan.brief),
        diff = ReviewDiff.WholeRun,
        maxFixTurns = 5,
        priorReviews = testsReview :: ciReview :: (taskReviews ++ benchFixReviews)
      )
    )
    // Check non-.orca code changes inside the stage so the boolean is cached and replay-safe on resume.
    val dirtyNonOrca = os.proc("git", "status", "--porcelain", "--", ".", ":(exclude).orca")
      .call(cwd = workDir).out.text().trim.nonEmpty
    val committedNonOrca = os.proc("git", "diff", "--quiet", shaBefore, "HEAD", "--", ".", ":(exclude).orca")
      .call(cwd = workDir, check = false).exitCode != 0
    FinalReviewResult(outcome, codeChanged = dirtyNonOrca || committedNonOrca)

  if finalReview.codeChanged then
    stage("7a. Re-verify benchmarks after final-review fixes"):
      val recheck = codingAgent.resultAs[BenchmarkVerdict].autonomous.run(
        s"""$sharedSeed
           |
           |Stage 7 (final whole-run review) modified code after the benchmark gate passed.
           |Re-run tests and affected benchmarks (`main`, `jni`, `ffm`) to confirm no regression was introduced.
           |Set `passed = true` ONLY if every case passes with FFM >= JNI within tolerance.""".stripMargin
      )
      if !recheck.passed || recheck.regressions.nonEmpty then
        fail(
          s"Post-review benchmark re-verification failed:\n" +
            s"Regressions: ${recheck.regressions.mkString("; ")}\n" +
            s"Summary:\n${recheck.casesSummary}"
        )

  stage("7b. Push final branch & verify CI"):
    pushAndVerifyCi(workDir, "7b. Final branch")

  // Ensure the local PR draft is excluded before writing so Orca's stage commit never tracks or pushes it.
  val prDraft = stage("7c. Generate local PR description draft"):
    val draftPath = ensureExcludedLocalFile(workDir, prDraftFile)
    val upstream = runUpstreamCheck(workDir, upstreamRemote, upstreamBranch)
    val draft = codingAgent.run(
      s"""Write a concise PR description draft following the `PR description` section of the skill.
         |Include: what changed and why, how JNI stays available, platform/JDK coverage and gaps,
         |native export changes against ${discovery.latestMavenCentralRelease}, benchmark summary
         |from the current run only, follow-ups and gotchas.
         |
         |Benchmark verdict: passed=${benchVerdict.passed} (${benchVerdict.casesSummary})
         |Upstream check: ${upstream.behindCount} commit(s) behind, conflict=${upstream.wouldConflict}
         |${upstream.commitsSummary}
         |
         |Do NOT open any PR on GitHub — only return the Markdown PR description text.""".stripMargin
    )
    os.write.over(draftPath, draft)
    s"Wrote local-only (excluded) PR draft to `$prDraftFile`.\nUpstream check: ${upstream.behindCount} commit(s) behind (conflict=${upstream.wouldConflict})."

  stage("Gate 3: Final approval (user opens PR manually)"):
    humanGate(
      "Gate 3 — Final PR review",
      s"""$prDraft
         |Note: Orca 0.2.3 records `.orca/runs/*.progress.json` bookkeeping commits on the active branch
         |(and removes the progress log in a final commit on exit). Before opening the upstream PR,
         |squash or interactive-rebase out the `.orca/` bookkeeping commits if upstream expects clean history.
         |Review `$prDraftFile` and open the upstream PR manually when ready.""".stripMargin
    )
