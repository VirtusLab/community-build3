package triage

import io.circe.syntax.*
import io.circe.Encoder
import java.time.Instant
import java.util.Base64
import scala.concurrent.duration.*

import dashboard.core.*
import triage.Tasks.*

/** Final state of a processed case, sent to the dashboard when the lease is released */
final case class Outcome(
    status: CaseStatus,
    category: TriageCategory,
    summary: String,
    reproRung: Int = 0,
    issueUrl: Option[String] = None,
    trackedIssueUrl: Option[String] = None,
    prUrl: Option[String] = None
)

/** Verified reproducer: fails with the target compiler in an equivalent way and passes with the base compiler */
final case class Reproducer(dir: os.Path, command: String, files: List[String], rung: Int, targetLog: String, baseLog: String)

final case class BisectResult(lastGood: Option[String], firstBad: Option[String], firstBadCommit: Option[String], runUrl: String)

/** Triage of a single leased case. Every agent claim is re-verified here before the case advances. */
final class Pipeline(
    config: TriageConfig,
    dashboard: DashboardClient,
    agents: AgentRunner,
    github: GitHub,
    builds: LocalBuilds,
    index: IssueIndex
):

  private final class Ctx(val leased: LeasedCase):
    val session: TriageSession = leased.session
    val c: TriageCase = leased.triageCase
    val project: String = c.projectName
    val dir: os.Path = config.workspace / s"s${session.id}" / s"c${c.id}-${project.replace('/', '_')}"
    var category: TriageCategory = c.category
    var failureKind: FailureKind = c.failureKind
    var novelty: Novelty = c.novelty
    var summary: String = c.summary.getOrElse("")
    var classification: Option[ClassifyResult] = None
    /** Build plan of the commit the CI build ran on, resolved once per case */
    var buildConfig: Option[Option[os.Path]] = None
    val worktrees = collection.mutable.ListBuffer.empty[os.Path]
    /** Reuse verified results of previous runs unless an admin asked for a fresh start */
    val resume: Boolean = !leased.freshStart
    /** Inputs every stage result depends on */
    val cacheKey: String = s"${session.targetScalaVersion}|${session.baseScalaVersion}|${c.buildUrl}"

  // ==================== Entry point ====================

  def process(leased: LeasedCase): Unit =
    val ctx = Ctx(leased)
    if leased.freshStart then
      scribe.info(s"Case ${ctx.c.id}: starting from scratch, discarding ${ctx.dir}")
      os.remove.all(ctx.dir)
    os.makeDir.all(ctx.dir)
    scribe.info(s"Case ${ctx.c.id}: ${ctx.project} (${ctx.novelty.id}, ${ctx.failureKind.id})")
    try
      val outcome =
        try triage(ctx)
        catch
          case e: DashboardError if Pipeline.isLeaseLost(e) => throw e
          case e: SetupError =>
            record(ctx, "setup-error", Instant.now(), "error", None, Some(e.getMessage.asJson))
            Outcome(CaseStatus.NeedsHuman, ctx.category, s"Could not set up the local build: ${e.getMessage}")
          case e: Exception =>
            scribe.error(s"Case ${ctx.c.id} failed: ${e.getMessage}", e)
            record(ctx, "worker-error", Instant.now(), "error", None, Some(e.toString.asJson))
            Outcome(CaseStatus.NeedsHuman, ctx.category, s"Triage stopped with an error: ${e.getMessage.take(500)}")
        finally ctx.worktrees.foreach(builds.removeWorktree)
      dashboard.update(
        ctx.c.id,
        CaseUpdate(
          workerId = config.workerId,
          status = Some(outcome.status),
          category = Some(outcome.category),
          novelty = Some(ctx.novelty),
          failureKind = Some(ctx.failureKind),
          summary = Some(outcome.summary),
          reproRung = Some(outcome.reproRung),
          issueUrl = outcome.issueUrl,
          trackedIssueUrl = outcome.trackedIssueUrl,
          prUrl = outcome.prUrl,
          releaseLease = true
        )
      )
      scribe.info(s"Case ${ctx.c.id}: ${ctx.project} -> ${outcome.status.id} (${outcome.category.id})")
    catch
      // An admin triaged the case manually (or re-triaged it) - their decision wins, stop without overwriting it
      case e: DashboardError if Pipeline.isLeaseLost(e) =>
        scribe.info(s"Case ${ctx.c.id}: ${ctx.project} was taken over in the dashboard, stopping")

  private def triage(ctx: Ctx): Outcome =
    val targetLog = ciLog(ctx, ctx.session.targetBuildId, "ci-target")
      .getOrElse(throw RuntimeException(s"No logs for ${ctx.project} in ${ctx.session.targetBuildId}"))

    // 1. Continuous failures: is it still the same failure as in the base build?
    if ctx.novelty == Novelty.Continuous || ctx.novelty == Novelty.ContinuousSame then
      val baseLog = ciLog(ctx, ctx.session.baseBuildId, "ci-base").getOrElse("")
      val same = baseLog.nonEmpty && sameFailure(ctx, "novelty", baseLog, targetLog)
      ctx.novelty = if same then Novelty.ContinuousSame else Novelty.ContinuousChanged
      record(ctx, "novelty", Instant.now(), ctx.novelty.id, None, None)
      ctx.leased.priorCase.filter(p => same && !CaseStatus.leasable.contains(p.status)) match
        case Some(prior) => return inherit(prior)
        case None        => ()

    // 2. Classification hypothesis
    val cls = classify(ctx)
    progress(ctx, CaseStatus.InProgress)

    // 3. Quick check: only failures that look like infrastructure problems are worth building again
    val signals = Pipeline.infraSignals(targetLog)
    val retry = ctx.category match
      case TriageCategory.MigrationFixable                                                  => false
      case TriageCategory.BuildInfra | TriageCategory.TestInfra | TriageCategory.Unknown => true
      case _                                                                              => signals.nonEmpty
    record(
      ctx,
      "quick-check",
      Instant.now(),
      if retry then s"retry: ${if signals.nonEmpty then "infrastructure errors in the log" else s"classified as ${ctx.category.id}"}"
      else "deterministic failure - no rebuild",
      None,
      Some(signals.asJson)
    )
    if !retry then return route(ctx, cls, targetLog, localTarget = None)

    // Transient remote errors (5xx, rate limits, timeouts) are confirmed only by a CI rerun - a local build in a
    // different network and machine proves nothing about them
    val transient = Pipeline.transientSignals(signals)
    if transient.nonEmpty && !config.ciEnabled then
      // Flaky is reserved for failures that passed when rerun - this one is only suspected
      return Outcome(
        CaseStatus.NeedsHuman,
        if ctx.category == TriageCategory.Unknown then TriageCategory.BuildInfra else ctx.category,
        s"Suspected transient infrastructure error in CI (${transient.head.take(200)}), unconfirmed: CI reruns are disabled (local mode) - rerun the project in CI to confirm. ${ctx.summary}"
      )

    // 4. Flakiness: CI reruns with the same parameters, then a local rerun in the builder container (R1)
    if config.ciEnabled then
      ciReruns(ctx) match
        case Some(passingRun) => return flaky(ctx, s"Passed when rerun in CI ($passingRun). ${ctx.summary}")
        case None             => ()
    val target = localBuild(ctx, ctx.session.targetScalaVersion, "cb-target", ctx.failureKind == FailureKind.Test)
    if target.succeeded then return flaky(ctx, s"Failed in CI but passed locally. ${ctx.summary}")
    if !sameFailure(ctx, "repro-r1", targetLog, target.logs, projectLevel = true) then
      return Outcome(CaseStatus.NotReproduced, ctx.category, s"Local build fails differently than CI - not reproduced. ${Pipeline.localErrors(target.logs)} ${ctx.summary}")
    progress(ctx, CaseStatus.Reproduced, reproRung = Some(1))
    route(ctx, cls, targetLog, Some(target))

  /** Configuration fixes for environment problems and migrations, reproduction for compiler regressions */
  private def route(ctx: Ctx, cls: ClassifyResult, targetLog: String, localTarget: Option[LocalBuild]): Outcome =
    def sources = localTarget.map(_.projectSources).getOrElse(projectSources(ctx))
    ctx.category match
      case TriageCategory.MigrationFixable                                                            => configFix(ctx, sources, cls)
      case _ if ctx.failureKind == FailureKind.Test                                                   => testPath(ctx, cls, targetLog, localTarget)
      case TriageCategory.BuildInfra | TriageCategory.TestInfra                                       => configFix(ctx, sources, cls)
      // The project changed in a way the community build can often absorb (JDK version, excluded tests, options)
      case TriageCategory.ProjectIssue                                                                  => configFix(ctx, sources, cls)
      case _ =>
        if ctx.category != TriageCategory.StdlibRuntimeRegression then ctx.category = TriageCategory.CompilerRegression
        regressionPath(ctx, sources, targetLog, localTarget)

  /** Test failures: compare local runs with both compilers to tell environment problems from runtime regressions */
  private def testPath(ctx: Ctx, cls: ClassifyResult, targetLog: String, localTarget: Option[LocalBuild]): Outcome =
    val target = localTarget.getOrElse(localBuild(ctx, ctx.session.targetScalaVersion, "cb-target", executeTests = true))
    if target.succeeded then return flaky(ctx, s"Failed in CI but passed locally. ${ctx.summary}")
    if localTarget.isEmpty && !sameFailure(ctx, "repro-r1", targetLog, target.logs, projectLevel = true) then
      return Outcome(CaseStatus.NotReproduced, ctx.category, s"Local build fails differently than CI - not reproduced. ${ctx.summary}")
    val base = localBuild(ctx, ctx.session.baseScalaVersion, "cb-base", executeTests = true)
    val regression = base.succeeded
    record(ctx, "base-build", Instant.now(), if regression then "base-passes" else "base-fails", None, None)
    testTriage(ctx, target, base) match
      case "environment" | "project" => configFix(ctx, target.projectSources, cls)
      case _ if regression =>
        if ctx.category != TriageCategory.CompilerRegression then ctx.category = TriageCategory.StdlibRuntimeRegression
        regressionPath(ctx, target.projectSources, targetLog, Some(target))
      case _ => needsHuman(ctx, "Tests fail with both compilers but look like a real failure")

  /** Project sources at the revision the CI build used: a shallow clone, without building anything */
  private def projectSources(ctx: Ctx): os.Path =
    val dir = ctx.dir / "project"
    if os.exists(dir / ".git") then return dir
    val started = Instant.now()
    val coordinates = ciBuildConfig(ctx).flatMap(f => Pipeline.repoCoordinates(os.read(f), ctx.project))
    coordinates match
      case None =>
        record(ctx, "project-sources", started, "no repository in the build plan - building locally instead", None, None)
        localBuild(ctx, ctx.session.targetScalaVersion, "cb-target", executeTests = false).projectSources
      case Some((url, revision)) =>
        val env = Proc.sanitizedEnv(config.workspace / ".empty-gh-config")
        val shallow = Seq("git", "clone", "--depth", "1", "--recurse-submodules", "--shallow-submodules") ++
          revision.toList.flatMap(r => List("--branch", r)) ++ Seq(url, dir.toString)
        if !Proc.run(shallow, ctx.dir, 10.minutes, env).ok then
          // Revisions that are commits, not branches or tags, need a full clone
          os.remove.all(dir)
          Proc.runOrThrow(Seq("git", "clone", url, dir.toString), ctx.dir, 20.minutes, env)
          revision.foreach(r => Proc.runOrThrow(Seq("git", "checkout", r), dir, 2.minutes, env))
        record(ctx, "project-sources", started, s"$url @ ${revision.getOrElse("default branch")}", None, None)
        dir

  // ==================== Stages ====================

  private def classify(ctx: Ctx): ClassifyResult =
    val run = runAgent[ClassifyResult](
      ctx,
      AgentTask(
        kind = "classify",
        dir = ctx.dir / "classify",
        instructions = s"""Classify why `${ctx.project}` fails in the Open Community Build with Scala ${ctx.session.targetScalaVersion}
          |(it ${if ctx.novelty == Novelty.New then "passed" else "also failed"} with ${ctx.session.baseScalaVersion}).
          |
          |${LogViews.at(ctx.dir, "ci-target").describe("- CI build log")}
          |- Failed steps reported by the build: ${ctx.c.failureReasons.mkString(", ")}
          |- Project build configuration: entry `"${ctx.project}"` in `${config.communityBuild / ".github" / "workflows" / "buildConfig.json"}`
          |- Per-project overrides: `${config.communityBuild / "coordinator" / "configs" / "projects-config.conf"}`
          |
          |Distinguish compilation errors from test failures. Test failures caused by missing infrastructure (network,
          |Docker, services, binaries, timeouts) are `test-infra`; failures that the compiler offers to fix automatically
          |(e.g. `-rewrite -source X-migration`) are `migration-fixable`.""".stripMargin,
        resultSchema = classifySchema,
        skills = List("opencb-triage-classify")
      )
    )
    recordAgent(ctx, "classify", run)
    val result = run.result.fold(err => throw RuntimeException(s"Classification failed: $err"), identity)
    ctx.classification = Some(result)
    ctx.category = TriageCategory.fromId(result.category).getOrElse(TriageCategory.Unknown)
    ctx.failureKind = FailureKind.fromId(result.failureKind).getOrElse(ctx.failureKind)
    ctx.summary = result.summary
    dashboard.uploadArtifact(ctx.c.id, "classify", "excerpt", "ci-target.excerpt.log", os.read(LogViews.at(ctx.dir, "ci-target").excerpt))
    result

  /** Rerun the project in CI with the same parameters; returns the URL of a passing run, if any */
  private def ciReruns(ctx: Ctx): Option[String] =
    val started = Instant.now()
    val runs = (1 to config.ciReruns).toList.map: n =>
      val buildName = s"triage-rerun_s${ctx.session.id}_c${ctx.c.id}_${started.getEpochSecond}_$n"
      val run = github.dispatch(
        config.communityBuildRepo,
        config.rerunWorkflow,
        config.communityBuildBaseBranch,
        Map(
          "project-name" -> ctx.project,
          "published-scala-version" -> ctx.session.targetScalaVersion,
          "build-name" -> buildName,
          "execute-tests" -> (ctx.failureKind == FailureKind.Test).toString
        ),
        runName = buildName
      )
      buildName -> run
    val results = runs.map: (buildName, run) =>
      val finished = github.awaitRun(config.communityBuildRepo, run.id, config.ciRunTimeoutMinutes.minutes)
      val indexed = dashboard.buildResult(ctx.project, buildName)
      val passed = indexed.map(_.status == BuildStatus.Success).getOrElse(finished.succeeded)
      (finished.url, passed)
    record(ctx, "ci-rerun", started, results.map((url, ok) => s"${if ok then "pass" else "fail"} $url").mkString(", "), None, None)
    results.collectFirst { case (url, true) => url }

  private def localBuild(ctx: Ctx, scalaVersion: String, name: String, executeTests: Boolean): LocalBuild =
    val started = Instant.now()
    // Build with the build plan the CI build used (from the commit it ran on), with the current scripts
    val buildConfig = ciBuildConfig(ctx)
    val checkout = builds.worktree(ctx.dir / name)
    ctx.worktrees += checkout
    if buildConfig.isEmpty && !builds.hasProjectConfig(checkout, ctx.project) then
      val regenerated = builds.regenerateConfig(checkout, ctx.project, ctx.dir / s"$name-coordinator.log")
      record(ctx, s"build-config:$name", Instant.now(), if regenerated then "regenerated with the coordinator" else "missing", None, None)
      if !regenerated then
        throw SetupError(s"No build configuration for ${ctx.project}: not in the CI build plan, and the coordinator could not generate one")
    val build = builds.build(ctx.project, scalaVersion, checkout, executeTests, buildConfig = buildConfig)
    val views = LogViews.write(ctx.dir, name, build.logs)
    record(ctx, s"local-build:$scalaVersion", started, build.status, None, None)
    if LocalBuilds.setupFailed(build.logs) then
      throw SetupError(s"The local build of ${ctx.project} failed before building the project, see ${views.errors}")
    dashboard.uploadArtifact(ctx.c.id, "local-build", "excerpt", s"$name-$scalaVersion.excerpt.log", os.read(views.excerpt))
    build

  /** `buildConfig.json` of the commit the CI build ran on, if it configures the project; resolved once per case */
  private def ciBuildConfig(ctx: Ctx): Option[os.Path] =
    ctx.buildConfig.getOrElse:
      val started = Instant.now()
      val commit = github.runCommit(ctx.c.buildUrl)
      val file = commit
        .flatMap(sha => builds.buildConfigAt(sha, ctx.dir / s"build-config-${sha.take(12)}.json"))
        .filter(LocalBuilds.hasProjectConfig(_, ctx.project))
      val outcome = (commit, file) match
        case (None, _)            => "CI commit unknown"
        case (Some(sha), Some(_)) => s"using build plan of $sha"
        case (Some(sha), None)    => s"$sha has no configuration for the project"
      record(ctx, "build-config", started, outcome, None, None)
      ctx.buildConfig = Some(file)
      file

  /** Deterministic comparison first, the `compare-logs` agent only for unclear cases */
  private def sameFailure(ctx: Ctx, stage: String, reference: String, candidate: String, projectLevel: Boolean = false): Boolean =
    val comparison =
      if projectLevel then Equivalence.compareProjectLogs(ctx.project, reference, candidate)
      else Equivalence.compare(reference, candidate)
    val details = Map("score" -> comparison.score.toString, "verdict" -> comparison.verdict.toString).asJson
    comparison.verdict match
      case Equivalence.Verdict.Same =>
        record(ctx, s"$stage:equivalence", Instant.now(), "same", None, Some(details))
        true
      case Equivalence.Verdict.Different =>
        record(ctx, s"$stage:equivalence", Instant.now(), "different", None, Some(details))
        false
      case Equivalence.Verdict.Unclear =>
        val taskDir = ctx.dir / s"compare-$stage"
        os.makeDir.all(taskDir)
        val ref = LogViews.write(taskDir, "reference", reference)
        val cand = LogViews.write(taskDir, "candidate", candidate)
        val run = runAgent[CompareLogsResult](
          ctx,
          AgentTask(
            kind = "compare-logs",
            dir = taskDir,
            instructions = s"""Decide whether the candidate log shows the same underlying failure as the reference log.
              |${ref.describe("Reference log")}
              |${cand.describe("Candidate log")}
              |Ignore differences in paths, line numbers, timing, identifiers renamed by minimization and unrelated
              |warnings. The failure is the same when the same compiler error / crash / exception occurs for the same reason.""".stripMargin,
            resultSchema = compareLogsSchema
          )
        )
        recordAgent(ctx, s"$stage:compare-logs", run)
        run.result.exists(_.same)

  private def testTriage(ctx: Ctx, target: LocalBuild, base: LocalBuild): String =
    val taskDir = ctx.dir / "test-triage"
    os.makeDir.all(taskDir)
    val targetViews = LogViews.write(taskDir, "target", target.logs, excerptLines = 600)
    val baseViews = LogViews.write(taskDir, "base", base.logs, excerptLines = 600)
    val run = runAgent[TestTriageResult](
      ctx,
      AgentTask(
        kind = "test-triage",
        dir = taskDir,
        instructions = s"""Tests of `${ctx.project}` fail with Scala ${ctx.session.targetScalaVersion}.
          |With ${ctx.session.baseScalaVersion} the local build ${if base.succeeded then "passes" else "fails too"}.
          |${targetViews.describe(s"Local build log with ${ctx.session.targetScalaVersion}")}
          |${baseViews.describe(s"Local build log with ${ctx.session.baseScalaVersion}")}
          |Project sources: `${target.projectSources}`.
          |
          |Decide whether the failures come from the environment (missing infrastructure - should be excluded from the
          |community build), a real runtime regression of the compiler or standard library, or a problem of the project itself.""".stripMargin,
        resultSchema = testTriageSchema,
        skills = List("opencb-test-triage"),
        readOnlyDirs = List(target.projectSources)
      )
    )
    recordAgent(ctx, "test-triage", run)
    val verdict = run.result.map(_.verdict).getOrElse("unknown")
    if verdict == "environment" then ctx.category = TriageCategory.TestInfra
    if verdict == "project" then ctx.category = TriageCategory.ProjectIssue
    run.result.foreach(r => ctx.summary = s"${ctx.summary} Tests: ${r.reasoning.take(300)}")
    verdict

  // ==================== Regression: reproduction ladder, dedupe, bisect, issue draft ====================

  private def regressionPath(ctx: Ctx, sources: os.Path, ciTarget: String, localTarget: Option[LocalBuild]): Outcome =
    reproduce(ctx, "reproduce", ctx.dir / "repro", sources, ciTarget, previous = None) match
      case None =>
        // No standalone reproducer: check whether the project build itself reproduces it locally
        localTarget match
          case Some(_) =>
            needsHuman(ctx, s"Reproduced in the project build only (R1); no standalone reproducer. ${ctx.summary}", rung = 1)
          case None =>
            val target = localBuild(ctx, ctx.session.targetScalaVersion, "cb-target", executeTests = false)
            if target.succeeded then flaky(ctx, s"No standalone reproducer and the project passes when rebuilt locally. ${ctx.summary}")
            else if sameFailure(ctx, "repro-r1", ciTarget, target.logs, projectLevel = true) then
              needsHuman(ctx, s"Reproduced in the project build only (R1); no standalone reproducer. ${ctx.summary}", rung = 1)
            else Outcome(CaseStatus.NotReproduced, ctx.category, s"No standalone reproducer and the local build fails differently than CI. ${ctx.summary}")
      case Some(repro) =>
        progress(ctx, CaseStatus.Reproduced, reproRung = Some(repro.rung))
        val best = reproduce(ctx, "minimize", ctx.dir / "minimized", sources, ciTarget, previous = Some(repro))
          .filter(m => m.rung >= repro.rung)
          .getOrElse(repro)
        if best.rung == 4 then progress(ctx, CaseStatus.Minimized, reproRung = Some(4))
        best.files.foreach(f => dashboard.uploadArtifact(ctx.c.id, "repro", "source", f, os.read(best.dir / f)))

        dedupe(ctx, best) match
          case Some(duplicate) =>
            val labels = if duplicate.labels.isEmpty then "" else s" (${duplicate.labels.mkString(", ")})"
            val summary = s"Tracked by ${duplicate.url}$labels: \"${duplicate.evidence.take(400)}\" ${ctx.summary}"
            Outcome(CaseStatus.Reported, ctx.category, summary, best.rung, trackedIssueUrl = Some(duplicate.url))
          case None =>
            val bisect = runBisect(ctx, best)
            draftIssue(ctx, best, bisect)
            Outcome(CaseStatus.AwaitingApproval, ctx.category, ctx.summary, best.rung)

  /** One reproduction stage with retries; the worker verifies each attempt on both compilers */
  private def reproduce(
      ctx: Ctx,
      kind: String,
      reproDir: os.Path,
      sources: os.Path,
      ciTarget: String,
      previous: Option[Reproducer]
  ): Option[Reproducer] =
    def attempt(n: Int, feedback: Option[String]): Option[Reproducer] =
      if n > config.reproAttempts then None
      else
        val goal = previous match
          case None =>
            s"""Create a standalone scala-cli reproducer of the failure in `${ctx.project}` inside `$reproDir`.
               |Start from the project sources (`$sources`) and keep the failing shape; external dependencies are allowed at first
               |(`//> using dep`), but prefer inlining them so the reproducer has no dependencies at all.""".stripMargin
          case Some(p) =>
            s"""Minimize the verified reproducer in `${p.dir}` (command: `${p.command}`) into `$reproDir`.
               |Remove ALL external dependencies (no `//> using dep` / `//> using lib`) and everything not needed to
               |trigger the failure. Inline the library code that matters (e.g. the macro and its call site).
               |If the failure only appears when code compiled by one compiler is used by another (binary
               |incompatibility, macros of a published library), write a `script` reproducer instead.""".stripMargin
        val run = runAgent[ReproResult](
          ctx,
          AgentTask(
            kind = kind,
            dir = reproDir,
            instructions = s"""$goal
              |
              |- Bad compiler: ${ctx.session.targetScalaVersion} - must fail with the same error as the CI build
              |${LogViews.at(ctx.dir, "ci-target").describe("- CI build log")}
              |- Good compiler: ${ctx.session.baseScalaVersion} - must pass
              |- Verification command (run it yourself for both versions):
              |  `scala-cli --power <compile|run|test> --server=false -S <version> --repository ${config.mavenRepoFor("<version>")} <files>`
              |- For runtime regressions make the program throw (e.g. `assert`) when the behaviour is wrong, so the exit code shows it.
              |- Put all sources at the top level of the directory (no subdirectories).
              |- Multi-step reproducers use `"command": "script"`: a `repro.sh` taking the Scala version as its only argument
              |  and exiting non-zero when that version is bad (the contract of scala3's bisect script). For example, to
              |  reproduce a binary incompatibility: package `lib.scala` with the good compiler
              |  (`scala-cli --power package lib.scala --library -o lib.jar -f -S ${ctx.session.baseScalaVersion}`), then
              |  compile `test.scala` with `--jar lib.jar -S "$$1" --repository "$$OPENCB_MAVEN_REPO"` (the worker sets that variable).
              |${feedback.fold("")(f => s"\nThe previous attempt was rejected by verification:\n$f\n")}""".stripMargin,
            resultSchema = reproSchema,
            skills = List("scala-regression-reproducer"),
            readOnlyDirs = sources :: previous.map(_.dir).toList,
            cleanDir = true
          )
        )
        recordAgent(ctx, s"$kind:attempt-$n", run)
        run.result match
          case Left(err) => attempt(n + 1, Some(err))
          case Right(result) =>
            verifyRepro(ctx, reproDir, result, ciTarget, requireNoDependencies = previous.isDefined) match
              case Right(repro) => Some(repro)
              case Left(reason) =>
                record(ctx, s"$kind:verify-$n", Instant.now(), "rejected", None, Some(reason.asJson))
                attempt(n + 1, Some(reason))
    attempt(1, None)

  private def verifyRepro(
      ctx: Ctx,
      dir: os.Path,
      result: ReproResult,
      ciTarget: String,
      requireNoDependencies: Boolean
  ): Either[String, Reproducer] =
    val command = result.command match
      case c @ ("compile" | "run" | "test" | "script") => c
      case other                                      => return Left(s"Unsupported command: $other")
    if command == "script" && !os.exists(dir / "repro.sh") then return Left("`script` reproducers need a repro.sh at the top level")
    val files = os.list(dir).filter(p => p.ext == "scala" || p.ext == "java" || (command == "script" && p.last == "repro.sh")).map(_.last).toList.sorted
    if !files.exists(f => f.endsWith(".scala") || f.endsWith(".java")) then
      return Left("No .scala / .java sources at the top level of the repro directory")
    val hasDeps = Pipeline.hasExternalDependencies(files.map(f => os.read(dir / f)))
    if requireNoDependencies && hasDeps then
      return Left(
        "The minimized reproducer still uses external dependencies (`//> using dep` / `//> using lib` / downloaded jars). " +
          "Inline the library code that matters; for binary incompatibilities write a `script` reproducer that packages a local library with the good compiler."
      )
    def runWith(version: String, side: String) =
      val log = dir / os.up / s"${dir.last}-verify-$side.log"
      if command == "script" then builds.reproScript(dir, version, log)
      else builds.scalaCli(command, dir, version, log)
    val target = runWith(ctx.session.targetScalaVersion, "target")
    val base = runWith(ctx.session.baseScalaVersion, "base")
    if target.ok then Left(s"Passes with the bad compiler ${ctx.session.targetScalaVersion}:\n${Proc.tail(target.output, 20)}")
    else if !base.ok then Left(s"Fails with the good compiler ${ctx.session.baseScalaVersion}:\n${Proc.tail(base.output, 40)}")
    else if !sameFailure(ctx, s"verify-${dir.last}", ciTarget, target.output) then
      Left(s"Fails differently than the original build:\n${Proc.tail(target.output, 40)}")
    else
      val rung = if hasDeps then 2 else if dir.last == "minimized" then 4 else 3
      Right(Reproducer(dir, command, files, rung, target.output, base.output))

  /** An open issue already covering the failure, with the quoted evidence */
  private final case class Duplicate(url: String, evidence: String, labels: List[String])

  private def dedupe(ctx: Ctx, repro: Reproducer): Option[Duplicate] =
    val query = (Equivalence.keys(repro.targetLog).toList ++ ctx.classification.map(_.summary).toList).mkString(" ")
    val candidates = (index.search(query, 25) ++ index.search(Proc.tail(repro.targetLog, 30), 15)).distinctBy(_.number).take(30)
    val taskDir = ctx.dir / "dedupe"
    os.makeDir.all(taskDir)
    // Agents have no GitHub access: the worker fetches the full text of the best candidates (read-only)
    val runId = GitHub.parseRunUrl(ctx.c.buildUrl).map(_._2.toString)
    val fetched = candidates.take(8).flatMap: issue =>
      github.issueMarkdown(config.compilerRepo, issue.number).map: text =>
        os.write.over(taskDir / "issues" / s"${issue.number}.md", text, createFolders = true)
        issue -> Pipeline.mentions(text, ctx.project, runId)
    val mentionLines = fetched.collect { case (issue, mentions) if mentions.nonEmpty => s"- #${issue.number} mentions ${mentions.mkString(" and ")}" }
    os.write.over(
      taskDir / "candidates.md",
      candidates
        .map: i =>
          val file = Option.when(fetched.exists(_._1.number == i.number))(s" (full text: issues/${i.number}.md)").getOrElse("")
          s"- ${i.url} [${i.state}${i.stateReason.fold("")("/" + _)}] ${i.title}$file\n  ${i.snippet}"
        .mkString("\n")
    )
    val run = runAgent[DedupeResult](
      ctx,
      AgentTask(
        kind = "dedupe",
        dir = taskDir,
        instructions = s"""Check whether this regression is already reported in ${config.compilerRepo}.
          |Reproducer (`${repro.command}`): `${repro.dir}`; failure with ${ctx.session.targetScalaVersion}:
          |```
          |${Proc.tail(LogViews.stripAnsi(repro.targetLog), 40)}
          |```
          |Candidate issues from a local full-text index are in `candidates.md`; the full text (body and comments) of
          |the best ones is in `issues/<number>.md` - read those before deciding.
          |${if agents.hasGitHubReadAccess then s"You can also search further, read-only: `gh search issues --repo ${config.compilerRepo} <terms>`, `gh issue view <n> -R ${config.compilerRepo} --comments`." else ""}
          |${if mentionLines.isEmpty then "" else mentionLines.mkString("Strong signals - these issues reference this failure directly:\n", "\n", "\n")}
          |An OPEN issue counts as a duplicate when its text shows it covers this failure - also feature requests or
          |discussions that describe exactly this breakage. Quote that passage verbatim in `evidence`; without a
          |quote it is only related. A closed issue means the bug came back: list it in `related`.""".stripMargin,
        resultSchema = dedupeSchema,
        readOnlyDirs = List(repro.dir),
        cacheKey = s"index:${index.lastSync.getOrElse("")}"
      )
    )
    recordAgent(ctx, "dedupe", run)
    for
      result <- run.result.toOption
      url <- result.duplicateOf.filter(_.startsWith("https://github.com/"))
      evidence <- result.evidence.map(_.trim).filter(_.nonEmpty)
    yield
      val number = GitHub.parseIssueUrl(url).map(_._2)
      Duplicate(url, evidence, candidates.find(c => number.contains(c.number)).map(_.labels).getOrElse(Nil))

  private def runBisect(ctx: Ctx, repro: Reproducer): Option[BisectResult] =
    if !config.ciEnabled then
      record(ctx, "bisect", Instant.now(), "skipped: CI disabled (local mode)", None, None)
      return None
    val archive = Pipeline.archive(repro.dir, repro.files)
    if archive.length > 60_000 then
      record(ctx, "bisect", Instant.now(), "skipped: reproducer too large for a workflow input", None, None)
      return None
    val outDir = ctx.dir / "bisect"
    val fingerprint = s"${ctx.cacheKey}|$archive"
    if ctx.resume && os.exists(outDir / "result.json") && os.exists(outDir / ".fingerprint") && os.read(outDir / ".fingerprint") == fingerprint then
      Pipeline.parseBisect(os.read(outDir / "result.json"), os.read(outDir / ".run-url")) match
        case some @ Some(_) =>
          record(ctx, "bisect", Instant.now(), "reused", None, None)
          return some
        case None => ()
    val started = Instant.now()
    val runName = s"triage-bisect_s${ctx.session.id}_c${ctx.c.id}_${started.getEpochSecond}"
    val run = github.dispatch(
      config.communityBuildRepo,
      config.bisectWorkflow,
      config.communityBuildBaseBranch,
      Map(
        "run-name" -> runName,
        "repro-archive" -> archive,
        "validation" -> repro.command,
        "good-version" -> ctx.session.baseScalaVersion,
        "bad-version" -> ctx.session.targetScalaVersion
      ),
      runName = runName
    )
    val finished = github.awaitRun(config.communityBuildRepo, run.id, config.bisectTimeoutMinutes.minutes, poll = 2.minutes)
    val result =
      if github.downloadArtifact(config.communityBuildRepo, run.id, "bisect-result", outDir) && os.exists(outDir / "result.json") then
        os.write.over(outDir / ".run-url", finished.url)
        os.write.over(outDir / ".fingerprint", fingerprint)
        Pipeline.parseBisect(os.read(outDir / "result.json"), finished.url)
      else None
    record(ctx, "bisect", started, result.flatMap(_.firstBadCommit).orElse(result.flatMap(_.firstBad)).getOrElse(s"no result (${finished.conclusion.getOrElse(finished.status)})"), None, None)
    if os.exists(outDir / "bisect.log") then
      dashboard.uploadArtifact(ctx.c.id, "bisect", "log", "bisect.log", Proc.tail(os.read(outDir / "bisect.log"), 300))
    result

  private def draftIssue(ctx: Ctx, repro: Reproducer, bisect: Option[BisectResult]): Unit =
    val files = repro.files.map(f => f -> os.read(repro.dir / f))
    val output = IssueTemplate.cleanOutput(repro.targetLog, Some(repro.dir))
    val run = runAgent[DraftIssueResult](
      ctx,
      AgentTask(
        kind = "draft-issue",
        dir = ctx.dir / "draft-issue",
        instructions = s"""Write the prose parts of a scala/scala3 regression issue for this verified reproducer.
          |The worker fills in the version boundary, bisect result, code and output itself, using the format of
          |https://github.com/scala/scala3/issues/26887 and https://github.com/scala/scala3/issues/26816.
          |
          |- Project: ${ctx.project}
          |- Good: ${ctx.session.baseScalaVersion}, bad: ${ctx.session.targetScalaVersion}
          |- ${bisect.flatMap(_.firstBadCommit).fold("Bisect: not available")(c => s"Bisect points to commit $c")}
          |- Reproducer `${repro.dir}` (files: ${repro.files.mkString(", ")}), run with `scala-cli ${repro.command}`
          |- Output with the bad compiler:
          |```
          |$output
          |```
          |
          |Title: symptom first, concrete constructs in backticks, e.g. "`IsConst` regression in `constValue` match" or
          |"Crash caused by infinite loop in f-bounded pattern matching". Context: one to three plain sentences, only
          |what a compiler maintainer needs (what the code stands in for, why the failure is suspicious); leave it empty
          |if the code speaks for itself. Expectation: one sentence. `crash` is true when the compiler itself crashed
          |(assertion, stack overflow, unhandled exception) - not for regular errors or exceptions thrown by macros.
          |areaLabels: at most two scala/scala3 `area:*` labels (e.g. area:typer, area:inline, area:metaprogramming:quotes).""".stripMargin,
        resultSchema = draftIssueSchema,
        skills = List("scala3-regression-issue"),
        readOnlyDirs = List(repro.dir)
      )
    )
    recordAgent(ctx, "draft-issue", run)
    val prose = run.result.fold(err => throw RuntimeException(s"Issue draft failed: $err"), identity)
    val body = IssueTemplate.body(
      IssueTemplate.Inputs(
        project = ctx.project,
        logsUrl = IssueTemplate.logsUrl(config.publicDashboardUrl, ctx.project, ctx.session.targetBuildId),
        context = prose.context,
        expectation = prose.expectation,
        lastGood = bisect.flatMap(_.lastGood).getOrElse(ctx.session.baseScalaVersion),
        firstBad = bisect.flatMap(_.firstBad).getOrElse(ctx.session.targetScalaVersion),
        bisect = bisect,
        files = files,
        command = repro.command,
        output = output
      )
    )
    val content = DraftContent(
      kind = DraftKind.Issue,
      repository = config.compilerRepo,
      title = prose.title,
      body = body,
      // A gist is only needed when the code is too long to inline
      files = if IssueTemplate.inlineCode(files) then Nil else files.map((name, text) => DraftFile(name, text)),
      labels = IssueTemplate.labels(prose.crash, prose.areaLabels, github.labels(config.compilerRepo)),
      headBranch = None
    )
    dashboard.submitDraft(ctx.c.id, content)

  // ==================== Configuration fixes (migrations, test exclusions) ====================

  private def configFix(ctx: Ctx, sources: os.Path, cls: ClassifyResult): Outcome =
    val branch = s"triage/${ctx.project.replace('/', '_')}-s${ctx.session.id}-c${ctx.c.id}"
    val checkout = builds.worktree(ctx.dir / "cb-fix", branch = Some(branch))
    ctx.worktrees += checkout
    val executeTests = ctx.failureKind == FailureKind.Test
    val allowed = Pipeline.allowedFixPaths(ctx.category)
    val allowedText = allowed.map(p => s"`$p`").mkString(", ")

    def attempt(n: Int, feedback: Option[String]): Either[String, ConfigFixResult] =
      val run = agents.run[ConfigFixResult](
        AgentTask(
          kind = "config-fix",
          dir = checkout,
          instructions = s"""Fix the Open Community Build configuration of `${ctx.project}` so it builds with Scala ${ctx.session.targetScalaVersion}.
            |Category: ${ctx.category.id}. ${cls.summary}
            |${cls.compilerSuggestion.fold("")(s => s"Compiler suggestion: $s\n")}Failing tests: ${cls.failingTests.mkString(", ")}
            |${(if os.exists(LogViews.at(ctx.dir, "cb-target").full) then LogViews.at(ctx.dir, "cb-target") else LogViews.at(ctx.dir, "ci-target")).describe("Build log")}
            |
            |You may modify files under $allowedText only (never `.github/workflows`, never `buildConfig.json`, which CI regenerates).
            |Prefer the narrowest change: a source-migration requirement, a JDK version, or excluding only the failing test files.
            |Available JDKs: 17 (default), 21 and 25, set with `<org>_<repo> { java.version = 25 }` in projects-config.conf -
            |use it for missing JDK APIs (e.g. `java.lang.foreign`), `UnsupportedClassVersionError` or "class file has wrong version".
            |If nothing in the community build can make the project build, report `applied: false` and explain why.
            |${if allowed.size > 1 then "For build infrastructure problems you may also fix the build tooling (e.g. support a new version of a build tool, handle a corner case). Such changes affect every project: keep them minimal, generic and backwards compatible." else ""}
            |Do not commit; the worker verifies and commits.
            |${feedback.fold("")(f => s"\nThe previous attempt was rejected:\n$f\n")}""".stripMargin,
          resultSchema = configFixSchema,
          skills = List("opencb-config-fix"),
          readOnlyDirs = List(sources)
        )
      )
      recordAgent(ctx, s"config-fix:attempt-$n", run)
      // Tracked changes anywhere, new files only where changes are allowed: builds leave outputs in the checkout
      val tracked = Proc.runOrThrow(Seq("git", "diff", "--name-only", "HEAD"), checkout).linesIterator.map(_.trim).filter(_.nonEmpty).toList
      val untracked = Proc.runOrThrow(Seq("git", "ls-files", "--others", "--exclude-standard"), checkout).linesIterator.map(_.trim)
        .filter(f => f.nonEmpty && Pipeline.isAllowedFixPath(f, allowed) && !f.split('/').exists(LocalBuilds.BuildStateDirs.contains))
        .toList
      val changed = tracked ++ untracked
      val outside = tracked.filterNot(Pipeline.isAllowedFixPath(_, allowed))
      run.result match
        case Left(err) if n < config.reproAttempts => attempt(n + 1, Some(err))
        case Left(err)                             => Left(err)
        case Right(_) if outside.nonEmpty =>
          Proc.run(Seq("git", "checkout", "--", "."), checkout)
          Proc.run(Seq("git", "clean", "-fd"), checkout)
          if n < config.reproAttempts then attempt(n + 1, Some(s"Changed files outside $allowedText: ${outside.mkString(", ")}"))
          else Left(s"Agent kept modifying files outside $allowedText: ${outside.mkString(", ")}")
        case Right(result) if changed.isEmpty || !result.applied =>
          Left(s"No configuration change applied: ${result.reasoning}")
        case Right(result) =>
          val verify = builds.build(ctx.project, ctx.session.targetScalaVersion, checkout, executeTests, setup = true)
          Proc.run(Seq("git", "checkout", "--", ".github/workflows/buildConfig.json"), checkout)
          if verify.succeeded then Right(result)
          else if n < config.reproAttempts then
            attempt(n + 1, Some(s"Local build with the change still fails:\n${Proc.tail(Equivalence.excerpt(verify.logs, 80), 80)}"))
          else Left(s"Local build still fails after ${config.reproAttempts} attempts")

    attempt(1, None) match
      case Left(reason) => needsHuman(ctx, s"No working configuration fix: $reason. ${ctx.summary}", rung = 1)
      case Right(fix) =>
        val diff = Proc.runOrThrow(Seq("git", "diff"), checkout)
        dashboard.uploadArtifact(ctx.c.id, "config-fix", "diff", "config.diff", diff)
        Proc.runOrThrow(Seq("git", "add", "--") ++ allowed.filter(p => os.exists(checkout / os.RelPath(p.stripSuffix("/")))), checkout)
        // Never commit build state picked up inside the allowed directories
        Proc.run(Seq("git", "reset", "-q", "--") ++ LocalBuilds.BuildStateDirs.toSeq.map(d => s":(glob)**/$d/**"), checkout)
        Proc.runOrThrow(Seq("git", "commit", "-m", s"[triage] ${ctx.project}: ${fix.summary}"), checkout)
        if !config.ciEnabled then
          return needsHuman(ctx, s"Config fix passes locally, CI verification skipped (local mode): ${fix.summary}. See config.diff.", rung = 1)
        // Pushing the branch is needed for the verification workflow; the PR itself waits for approval
        Proc.runOrThrow(Seq("git", "push", "--force-with-lease", "-u", "origin", branch), checkout, 5.minutes)
        val started = Instant.now()
        val buildName = s"triage-verify_s${ctx.session.id}_c${ctx.c.id}_${started.getEpochSecond}"
        val run = github.dispatch(
          config.communityBuildRepo,
          config.verifyConfigWorkflow,
          branch,
          Map(
            "project-name" -> ctx.project,
            "published-scala-version" -> ctx.session.targetScalaVersion,
            "build-name" -> buildName,
            "execute-tests" -> executeTests.toString
          ),
          runName = buildName
        )
        val finished = github.awaitRun(config.communityBuildRepo, run.id, config.ciRunTimeoutMinutes.minutes)
        val passed = dashboard.buildResult(ctx.project, buildName).map(_.status == BuildStatus.Success).getOrElse(finished.succeeded)
        record(ctx, "verify-config", started, if passed then s"pass ${finished.url}" else s"fail ${finished.url}", None, None)
        if !passed then needsHuman(ctx, s"Configuration fix passes locally but fails in CI (${finished.url}). ${fix.summary}", rung = 1)
        else
          val body =
            s"""Automated Open Community Build triage of `${ctx.project}` failing with Scala ${ctx.session.targetScalaVersion}.
               |
               |**Change:** ${fix.summary}
               |
               |**Why:** ${fix.reasoning}
               |
               |**Verification:** the [triage verification build](${finished.url}) regenerated the project configuration from this branch and built `${ctx.project}` with ${ctx.session.targetScalaVersion} successfully.
               |
               |Failing build: ${ctx.c.buildUrl}
               |Triage case: ${config.dashboardUrl}/triage/cases/${ctx.c.id}
               |""".stripMargin
          dashboard.submitDraft(
            ctx.c.id,
            DraftContent(DraftKind.PullRequest, config.communityBuildRepo, s"[triage] ${ctx.project}: ${fix.summary}", body, Nil, Nil, Some(branch))
          )
          Outcome(CaseStatus.AwaitingApproval, ctx.category, s"${fix.summary} (verified in CI). ${ctx.summary}", 1)

  // ==================== Helpers ====================

  private def ciLog(ctx: Ctx, buildId: String, name: String): Option[String] =
    dashboard.buildResult(ctx.project, buildId).flatMap(_.logs).map: logs =>
      LogViews.write(ctx.dir, name, logs)
      logs

  private def inherit(prior: TriageCase): Outcome =
    Outcome(
      status = prior.status,
      category = prior.category,
      summary = s"Same failure as case #${prior.id}. ${prior.summary.getOrElse("")}",
      reproRung = prior.reproRung,
      issueUrl = prior.issueUrl,
      trackedIssueUrl = prior.trackedIssueUrl,
      prUrl = prior.prUrl
    )

  private def flaky(ctx: Ctx, summary: String): Outcome =
    val compilerSide = ctx.category == TriageCategory.CompilerRegression || ctx.category == TriageCategory.StdlibRuntimeRegression
    Outcome(CaseStatus.Flaky, if compilerSide then TriageCategory.FlakyCompiler else TriageCategory.FlakyInfra, summary)

  private def needsHuman(ctx: Ctx, summary: String, rung: Int = 0): Outcome =
    Outcome(CaseStatus.NeedsHuman, ctx.category, summary, rung)

  /** Intermediate update so the dashboard shows progress while the case is being processed */
  private def progress(ctx: Ctx, status: CaseStatus, reproRung: Option[Int] = None): Unit =
    dashboard.heartbeat(ctx.c.id)
    dashboard.update(
      ctx.c.id,
      CaseUpdate(
        workerId = config.workerId,
        status = Some(status),
        category = Some(ctx.category),
        failureKind = Some(ctx.failureKind),
        novelty = Some(ctx.novelty),
        summary = Some(ctx.summary).filter(_.nonEmpty),
        reproRung = reproRung
      )
    )

  private def record(ctx: Ctx, stage: String, started: Instant, outcome: String, spec: Option[AgentSpec], result: Option[io.circe.Json]): Unit =
    dashboard.reportStage(
      ctx.c.id,
      StageRunReport(
        workerId = config.workerId,
        stage = stage,
        agent = spec.map(_.agent),
        model = spec.map(_.model),
        startedAt = started,
        finishedAt = Some(Instant.now()),
        outcome = outcome,
        resultJson = result.map(_.spaces2)
      )
    )

  /** Run an agent task, reusing the result of a previous run with identical inputs when resuming */
  private def runAgent[A: io.circe.Decoder](ctx: Ctx, task: AgentTask): AgentRun[A] =
    agents.run[A](task.copy(reuse = ctx.resume, cacheKey = s"${ctx.cacheKey}|${task.cacheKey}"))

  private def recordAgent[A: Encoder](ctx: Ctx, stage: String, run: AgentRun[A]): Unit =
    val (outcome, json) = run.result match
      case Right(value) if run.reused => ("reused", Some(Encoder[A].apply(value)))
      case Right(value) => ("ok", Some(Encoder[A].apply(value)))
      case Left(err)    => ("failed", Some(err.asJson))
    record(ctx, stage, run.startedAt, outcome, Some(run.spec), json)
    if os.exists(run.transcript) then
      dashboard.uploadArtifact(ctx.c.id, stage, "transcript", run.transcript.last, Proc.tail(os.read(run.transcript), 400))

/** The local reproduction could not even be set up - never reported as "not reproduced" */
final case class SetupError(message: String) extends RuntimeException(message)

object Pipeline:
  private val InfraPatterns = List(
    """(?i)https?://\S+.*\b(401|403|404|429|5\d\d)\b""",
    """(?i)\b(401|403|404|429|5\d\d)\b.*https?://""",
    """(?i)not found: https?://""",
    """(?i)unresolved dependenc""",
    """(?i)could not (resolve|download|transfer)""",
    """(?i)download(ing)? (error|failed)|failed to download|error downloading|resolveexception""",
    """(?i)connection (refused|reset|timed out)|connect timed out|read timed out|sockettimeoutexception""",
    """(?i)unknownhostexception|temporary failure in name resolution|sslhandshakeexception""",
    """(?i)rate limit|too many requests""",
    """(?i)no space left on device|outofmemoryerror|gc overhead limit|\bkilled\b|build timeout""",
    """(?i)could not find a valid docker environment|cannot connect to the docker daemon""",
    """(?i)fatal: unable to access|error: rpc failed"""
  ).map(_.r)

  /** Log lines suggesting an infrastructure problem (network, repositories, resources) - worth a rebuild */
  def infraSignals(log: String, max: Int = 5): List[String] =
    LogViews.stripAnsi(log).linesIterator
      .filter(line => InfraPatterns.exists(_.findFirstIn(line).isDefined))
      .map(_.trim.take(300))
      .distinct
      .take(max)
      .toList

  /** Reproducer sources depending on published artifacts (scala-cli directives, coursier fetches in scripts) */
  def hasExternalDependencies(sources: List[String]): Boolean =
    sources.exists: source =>
      source.linesIterator.map(_.trim).exists: line =>
        line.startsWith("//> using dep") || line.startsWith("//> using lib") || line.startsWith("//> using jar http") ||
          line.contains("--dep ") || line.contains("--dependency ") || line.matches(".*\\bcs (fetch|launch)\\b.*")

  /** What a candidate issue references directly: the project, or the exact CI run of the failing build */
  def mentions(text: String, project: String, runId: Option[String]): List[String] =
    List(
      Option.when(text.contains(project))(s"`$project`"),
      runId.filter(id => text.contains(s"actions/runs/$id")).map(id => s"the failing CI run $id")
    ).flatten

  def parseBisect(json: String, runUrl: String): Option[BisectResult] =
    io.circe.parser.parse(json).toOption.map: j =>
      val c = j.hcursor
      BisectResult(
        c.get[String]("lastGoodRelease").toOption,
        c.get[String]("firstBadRelease").toOption,
        c.get[String]("firstBadCommit").toOption,
        runUrl
      )

  /** Repository URL and revision of a project in a build plan (`buildConfig.json`) */
  def repoCoordinates(buildConfig: String, project: String): Option[(String, Option[String])] =
    io.circe.parser.parse(buildConfig).toOption.flatMap: json =>
      val c = json.hcursor.downField(project)
      c.get[String]("repoUrl").toOption.filter(u => u.nonEmpty && u != "null").map: url =>
        url -> c.get[String]("revision").toOption.filter(r => r.nonEmpty && r != "null")

  /** The dashboard rejects updates of a case whose lease was released, e.g. by a manual edit */
  def isLeaseLost(e: DashboardError): Boolean = e.message.contains("is not leased by")

  /** Paths a fix may change: configs for every category, also the build tooling for build infrastructure problems */
  def allowedFixPaths(category: TriageCategory): List[String] =
    if category == TriageCategory.BuildInfra || category == TriageCategory.FlakyInfra then
      List("coordinator/configs/", "coordinator/", "project-builder/", "scripts/")
    else List("coordinator/configs/")

  def isAllowedFixPath(path: String, allowed: List[String]): Boolean =
    !path.contains("..") && !path.startsWith(".github/") && !path.endsWith("buildConfig.json") && allowed.exists(path.startsWith)

  /** Paths the config-fix agent may change for non-infrastructure problems */
  def isAllowedConfigPath(path: String): Boolean = isAllowedFixPath(path, allowedFixPaths(TriageCategory.MigrationFixable))

  private val Transient =
    """(?i)\b(429|5\d\d)\b|timed out|timeout|connection (reset|refused)|unknownhostexception|name resolution|rate limit|too many requests|sslhandshake|rpc failed""".r

  /** Infrastructure signals that a retry may fix, as opposed to e.g. missing artifacts (404) or OOM */
  def transientSignals(signals: List[String]): List[String] = signals.filter(s => Transient.findFirstIn(s).isDefined)

  /** First error lines of a local build, for summaries */
  def localErrors(logs: String): String =
    val errors = LogViews.errorLines(logs, 3)
    if errors.isEmpty then "" else errors.linesIterator.map(_.trim.take(160)).mkString("Local errors: ", " | ", ".")

  /** Reproducer sources as a base64 tar.gz, passed to the bisect workflow as an input */
  def archive(dir: os.Path, files: List[String]): String =
    val bytes = java.io.ByteArrayOutputStream()
    val tar = os.temp(suffix = ".tar.gz")
    try
      Proc.runOrThrow(Seq("tar", "-czf", tar.toString, "-C", dir.toString) ++ files, dir)
      bytes.write(os.read.bytes(tar))
      Base64.getEncoder.encodeToString(bytes.toByteArray)
    finally os.remove(tar, checkExists = false)
