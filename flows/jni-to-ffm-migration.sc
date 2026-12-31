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
  *   - `FFM_PR_DRAFT_FILE`: local PR description draft file (default: `FFM_PR_DRAFT.md`)
  *
  * Example:
  * ```bash
  * scala-cli run --workspace "$(mktemp -d)" flows/jni-to-ffm-migration.sc -- \
  *   "Port native bindings to JDK 22+ FFM while retaining JNI for older JDKs"
  * ```
  */

import orca.{*, given}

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
        if mt.exitCode == 0 then "no (clean merge-tree)" else "yes (merge-tree reported conflicts)"
    UpstreamCheckReport(
      behindCount = lines.size,
      commitsSummary = if lines.isEmpty then "Up to date." else lines.mkString("\n"),
      wouldConflict = conflict
    )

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
    val session = codingAgent.session("tests-first", seed = sharedSeed)
    session.run(
      s"""Follow step 3 (Tests first):
         |- Add happy-path and error-path tests for every native method, including glue logic
         |  (check order, odd return values, dictionaries, streams, lifecycle).
         |- Verify every test passes on JNI before any FFM porting begins.
         |- Ensure `$planFile` is listed in `.git/info/exclude` (never committed).""".stripMargin
    )
    reviewThenFix(
      coderSession = session,
      reviewers = allReviewers(reviewAgent),
      task = Task(Title("Tests first on JNI"), "Comprehensive JNI baseline tests before FFM port")
    )

  // 4. CI first + push
  val ciReview = stage("4. CI first (multi-release + native exports)"):
    val session = codingAgent.session("ci-setup", seed = sharedSeed)
    session.run(
      """Follow step 4 (CI first):
        |- Build Java artifacts once (multi-release JAR) and each native library once.
        |- Test the exact packaged JAR across the platform/JDK matrix (JDK 22+ FFM, JDK 22+ JNI forced, older JDK JNI, module path if modular).
        |- Validate JAR structure (`jar --validate`, `javap --multi-release 8` vs `22`) and native exports on every platform.""".stripMargin
    )
    reviewThenFix(
      coderSession = session,
      reviewers = allReviewers(reviewAgent),
      task = Task(Title("CI first"), "Packaged JAR + native export CI matrix")
    )

  stage("4b. Push CI setup to fork"):
    git.push().orThrow

  // 5. Port incrementally: one stage/commit per task, independent review each, push per step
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
        reviewAndFixLoop(
          coderSession = session,
          reviewers = allReviewers(reviewAgent),
          task = task,
          maxFixTurns = 3
        )

      stage(s"5b. Push: ${task.title.value}"):
        git.push().orThrow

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

  stage("6b. Run full benchmarks & optimize until FFM >= JNI"):
    val session = codingAgent.session("benchmarks-run", seed = sharedSeed)
    session.run(
      s"""Gate 2 approved (notes: ${gate2.notes}).
         |Run the full benchmark matrix (`main`, `jni`, `ffm`) and generate comparison reports.
         |If FFM regresses beyond tolerance in any planned case, profile, fix, re-run tests & benchmarks
         |(up to 2 optimization rounds; if still failing, stop and report clearly).""".stripMargin
    )

  // 7. Final whole-run review + upstream check + local PR draft + Gate 3
  val finalReview = stage("7. Final whole-run review"):
    val finalFixer = codingAgent.session("final-fixer", seed = sharedSeed)
    reviewAndFixLoop(
      coderSession = finalFixer,
      reviewers = allReviewers(reviewAgent),
      task = Task(Title(s"Whole JNI-to-FFM port for ${discovery.libraryName}"), plan.brief),
      diff = ReviewDiff.WholeRun,
      maxFixTurns = 5,
      priorReviews = testsReview :: ciReview :: taskReviews
    )

  stage("7b. Push final branch to fork"):
    git.push().orThrow

  val prDraft = stage("7c. Generate local PR description draft"):
    val upstream = runUpstreamCheck(workDir, upstreamRemote, upstreamBranch)
    val draft = codingAgent.run(
      s"""Write a concise PR description draft following the `PR description` section of the skill.
         |Include: what changed and why, how JNI stays available, platform/JDK coverage and gaps,
         |native export changes against ${discovery.latestMavenCentralRelease}, benchmark summary
         |from the current run only, follow-ups and gotchas.
         |
         |Open review findings: ${finalReview.openFindings.size}
         |Upstream check: ${upstream.behindCount} commit(s) behind, conflict=${upstream.wouldConflict}
         |${upstream.commitsSummary}
         |
         |Do NOT open any PR on GitHub — only return the Markdown PR description text.""".stripMargin
    )
    os.write.over(workDir / prDraftFile, draft)
    s"Wrote local PR draft to `$prDraftFile`.\nUpstream check: ${upstream.behindCount} commit(s) behind (conflict=${upstream.wouldConflict})."

  stage("Gate 3: Final approval (user opens PR manually)"):
    humanGate(
      "Gate 3 — Final PR review",
      s"""$prDraft
         |Open review findings: ${finalReview.openFindings.size}
         |Review `$prDraftFile` and open the upstream PR manually when ready.""".stripMargin
    )
