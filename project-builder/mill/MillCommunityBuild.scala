// Injects for Mill 1.x
package millbuild

import mill.Module
import mill.api.{Evaluator, ModuleRef, PathRef, Result, Task, Val}
import mill.api.daemon.Segment
import mill.javalib.JvmWorkerModule
import mill.javalib.testrunner.TestResult
import mill.javalib.api.CompilationResult
import mill.scalalib.{CoursierModule, JavaModule, PublishModule, ScalaModule, TestModule}

import Scala3CommunityBuild.*
import Scala3CommunityBuild.Utils.*
import Scala3CommunityBuild.TaskEvaluator.EvalResult
import MillCommunityBuild.serialization.OptionPickler.read
import MillCommunityBuild.serialization.{*, given}

import coursier.maven.MavenRepository
import coursier.Repository

object MillCommunityBuild {
  extension (value: Seq[String]) {
    def mapScalacOptions(scalaVersion: mill.api.Task[String])(using ctx: mill.api.TaskCtx): Seq[String] = 
      _root_.scala.util.Try{ scalaVersion.evaluate(ctx).toOption }
      .toOption.flatten
      .map(MillCommunityBuild.mapScalacOptions(_, value))
      .getOrElse {
          println("Failed to resolve scalaVersion, assume it's Scala 3 project")
          MillCommunityBuild.mapScalacOptions(sys.props.getOrElse("communitybuild.scala", "3.3.1"), value)
      }
    def mapScalacOptions(scalaVersion: String): Seq[String] = MillCommunityBuild.mapScalacOptions(scalaVersion, value)
  }

  private lazy val communityBuildDependencyOverrides: Seq[DependencyOverride] =
    sys.props
      .get("communitybuild.dependencyOverrides")
      .toSeq
      .flatMap(_.split(','))
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(DependencyOverride(_))
      .filter(_.version.nonEmpty)

  trait CommunityBuildCoursierModule extends CoursierModule with JavaModule {
    private val mavenRepoUrl: Option[String] = sys.props
      .get("communitybuild.maven.url")
      .map(_.stripSuffix("/"))
    private val mavenRepo = mavenRepoUrl.map(MavenRepository(_))

    override def repositoriesTask: Task[Seq[Repository]] = Task.Anon {
      mavenRepo.foldLeft(super.repositoriesTask())(_ :+ _)
    }
    // Forced dependency versions from the project config
    override def mapDependencies: Task[coursier.core.Dependency => coursier.core.Dependency] = Task.Anon {
      val underlying = super.mapDependencies()
      val overrides = communityBuildDependencyOverrides
      if overrides.isEmpty then underlying
      else
        (dep: coursier.core.Dependency) =>
          val mapped = underlying(dep)
          overrides
            .find(_.matches(mapped.module.organization.value, mapped.module.name.value))
            .fold(mapped)(o => mapped.withVersion(o.version))
    }
    // Override zinc worker, we need to set custom repostitories there are well,
    // to allow to use our custom repo
    override def jvmWorker = ModuleRef(CommunityBuildJvmWorker)
    private object CommunityBuildJvmWorker extends JvmWorkerModule with CoursierModule:
      override def repositoriesTask = Task.Anon:
        mavenRepo.foldLeft(super.repositoriesTask())(_ :+ _)
  }

  /** Forked Mill JVM workers re-check [[PathRef]] content signatures on RPC. Compiler plugins in
    * ivy-local can trigger `PathRefValidationException` when deserializing `scalacPluginClasspath`.
    *
    * Do not try to fix this by overriding [[JvmWorkerModule.internalWorker]]: nesting
    * `super.internalWorker()` under a new `Task.Worker` changes `Task.dest` and breaks Zinc
    * subprocess file locking (writes must stay under the compiling module's dest).
    */
  trait CommunityBuildScalaWorkerPathRefFix extends ScalaModule:
    override def scalacPluginClasspath =
      super.scalacPluginClasspath().map(_.withRevalidate(PathRef.Revalidate.Never))

  // Extension to publish module allowing to upload artifacts to custom maven repo
  // Left for compliance with legacy versions
  trait CommunityBuildPublishModule extends PublishModule with CommunityBuildCoursierModule

  /**
   * Replace all Scala in crossVersion with `buildScalaVersion` if its matching `buildScalaVersion`
   * binary version
   * @param `crossVersions`
   *   sequence of cross versions, in the form of either `String` or `Product` of Strings (based on
   *   the mill api)
   */
  def mapCrossVersions[T](
      buildScalaVersion: String,
      crossVersions: T*
  )(using DummyImplicit): Seq[T] = mapCrossVersions(buildScalaVersion, crossVersions.toSeq)

  // Variant of map cross versions used by legacy Mill versions <= 0.10.x
  def mapCrossVersionsAny(
      buildScalaVersion: String,
      crossVersions: Seq[Any]
  ): Seq[Any] = mapCrossVersions(buildScalaVersion, crossVersions)

  private lazy val originalCrossScalaVersions =
    scala.collection.mutable.Set.empty[String] ++
      sys.env.get("OVERRIDEN_SCALA_VERSION").filterNot(_.isEmpty())

  def mapCrossVersions[T](
      buildScalaVersion: String,
      crossVersions: Seq[T]
  ): Seq[T] = {
    implicit val ctx = ExtractorsCtx(buildScalaVersion)
    // Map products to lists (List[_] <: Product ) for stable pattern matching
    val resultCrossVersions = for {
      crossEntry <- crossVersions
      cross = crossEntry match {
        case product: Product => product.productIterator.toList
        case other => other
      }
      // Register original Scala versions
      replacedVersion = cross match {
        case v @ IsScalaVersion() => Some(v)
        case List(v @ IsScalaVersion(), crossVersion) => Some(v)
        case List(crossVersion, v @ IsScalaVersion()) => Some(v)
        case _ => None
      }
      _ = replacedVersion.filter(_ != buildScalaVersion).foreach(originalCrossScalaVersions += _)
      // Map scala versions matching specified Scal aversion
      mappedCross = cross match {
        case MatchesScalaBinaryVersion() => buildScalaVersion
        case List(MatchesScalaBinaryVersion(), crossVersion) => (buildScalaVersion, crossVersion)
        case List(crossVersion, MatchesScalaBinaryVersion()) => (crossVersion, buildScalaVersion)
        case _ => crossEntry
      }
    } yield {
      if mappedCross != crossEntry then
        logOnce(s"Use cross-version $mappedCross instead of $crossEntry")
      mappedCross.asInstanceOf[T]
    }
    resultCrossVersions.distinct
  }

  private object ScalacOptionsSettings {
    private def parse(propName: String): List[String] =
      sys.props
        .get(propName)
        .map(Scala3CommunityBuild.Utils.splitScalacOptionArgs)
        .getOrElse(Nil)
    private def isSourceVersion(setting: String): Boolean =
      setting.stripPrefix("REQUIRE:")
        .matches(raw"^-?-source(:(future|(\\d\\.\\d+))(-migration)?)?")
    private def normalizeRequire(settings: List[String]): List[String] =
      settings.map { setting =>
        if setting.startsWith("REQUIRE:") && !isSourceVersion(setting) then
          setting.stripPrefix("REQUIRE:")
        else setting
      }
    val append = normalizeRequire(parse("communitybuild.appendScalacOptions"))
    val remove = normalizeRequire(parse("communitybuild.removeScalacOptions"))
  }

  def mapScalacOptions(scalaVersion: String, current: Seq[String]): Seq[String] =
    if (scalaVersion.startsWith("3.")) Scala3CommunityBuild.Utils.mapScalacOptions(
      scalaVersion = Some(scalaVersion),
      current = current,
      append = ScalacOptionsSettings.append,
      remove = ScalacOptionsSettings.remove
    )
    else current

  case class ModuleInfo(org: String, name: String, module: Module):
    val targetName = s"$org%$name"

  case class Ctx(
      root: mill.api.Module,
      scalaVersion: String,
      evaluator: Evaluator,
      log: mill.api.Logger
  ):
    lazy val cross = Segment.Cross(scalaVersion :: Nil)

  class MillTaskEvaluator()(using ctx: Ctx) extends TaskEvaluator[Task.Named] {
    import TaskEvaluator._
    def mayRetry[T](task: Task.Named[T])(evaluate: Task.Named[T] => EvalResult[T]): EvalResult[T] =
      evaluate(task) match {
        case EvalResult.Failure(reasons, _) if reasons.exists {
              case ex: AssertionError => ex.getMessage.contains("overlapping patches")
              case _ => false
            } => evaluate(task)
        case result => result
      }
    def eval[T](task: Task.Named[T]): EvalResult[T] = {
      val evalStart = System.currentTimeMillis()
      val result = tryEval(task)
      val tookMillis = (System.currentTimeMillis() - evalStart).toInt
      result match {
        case Result.Success(v) =>
          ctx.log.info(s"Successfully evaluated $task")
          EvalResult.Value(v, evalTime = tookMillis)
        case failure: Result.Failure =>
          ctx.log.error(s"Failed to evaluate $task: ${failure}")
          EvalResult.Failure(EvaluationFailure(failure.toString()) :: Nil, evalTime = tookMillis)
      }
    }

    def evalAsDependencyOf[T](optTask: Option[Task.Named[T]])(
        dependencies: EvalResult[?]*
    ): EvalResult[T] = {
      optTask.fold[EvalResult[T]](EvalResult.Skipped)(evalAsDependencyOf(dependencies*)(_))
    }
  }

  // Main entry point for Mill community build
  // Evaluate tasks until first failure and publish report
  //
  // Unlike sbt CommunityBuildPlugin, Mill does not track per-module compile success across a
  // topological order, so `ModuleBuildResults.skippedDueToFailedDependencies` is not used here.
  def runBuild(configJson: String, projectDir: String, targets: Seq[String])(using ctx: Ctx) = {
    val defaultOutputDir: os.Path = os.Path.expandUser(projectDir) / os.up
    println(s"Build config: ${configJson}")
    val config = read[ProjectBuildConfig](configJson)
    println(s"Parsed config: ${config}")
    val filteredTargets = filterTargets(targets, config.projects.exclude.map(_.r))
    val mappings = checkedModuleMappings(filteredTargets.toSet)
    val topLevelModules =
      if (targets.contains("*%*"))
        mappings.map(_._2).toSet.filter(_.org.nonEmpty) // exclude non-published modules
      else
        mappings.collect {
          case (target, info) if filteredTargets.contains(target) => info
        }.toSet
    val moduleDeps: Map[Module, Seq[ModuleInfo]] =
      ctx.root.moduleInternal.modules.collect { case module: PublishModule =>
        val mapped = for {
          module <- module.moduleDeps
          case (_, mapped) <- toMappingInfo(module).toOption
        } yield mapped
        (module, mapped)
      }.toMap

    @annotation.tailrec
    def flatten(soFar: Set[ModuleInfo], toCheck: Set[ModuleInfo]): Set[ModuleInfo] =
      toCheck match {
        case e if e.isEmpty => soFar
        case mDeps =>
          val deps = moduleDeps(mDeps.head.module).filterNot(soFar.contains)
          flatten(soFar ++ deps, mDeps.tail ++ deps)
      }

    val projectsToTest = flatten(topLevelModules, topLevelModules)

    def testingModeFor(name: String): TestingMode = {
      val overrides = config.projects.overrides
      val projectOverrides = overrides
        .get(name)
        .orElse {
          overrides.collectFirst {
            // No Regex.matches in Scala 2.12
            // Exclude cases when excluded name is a prefix of other project
            case (key, value)
                if key.r.findFirstIn(name).isDefined &&
                  !name.startsWith(key) =>
              value
          }
        }
      testingModeForBuild(projectOverrides.flatMap(_.tests).getOrElse(config.tests))
    }
    val testModules = collection.mutable.Map.empty[Module, Option[TestModule & JavaModule]]
    def testModuleOf(module: Module): Option[TestModule & JavaModule] =
      testModules.getOrElseUpdate(module, findTestModule(module))
    def findTestModule(module: Module): Option[TestModule & JavaModule] =
      module.moduleInternal.modules.toList
        .collect { case module: (TestModule & JavaModule) => module } match {
        case Nil =>
          ctx.log.info(s"No test module defined in $module")
          None
        case single :: Nil => Some(single)
        case multiple @ (first :: _) =>
          ctx.log.info(s"Multiple test modules defined in $module, using $first")
          Some(first)
      }

    val isMigrating = isMigratingBuild
    if isMigrating then
      ctx.log.info(
        "Migration rewrite build detected: skipping test execution, tolerating doc and publish failures"
      )
    // Compile all modules (and their docs and tests) in a single evaluation so that Mill can
    // schedule independent modules concurrently. Results are cached by Mill, so the per-module
    // steps below reuse them; tasks that failed here are evaluated again by those steps, which
    // keeps the reported results and failures the same as in a sequential build.
    val buildInParallel = !isMigrating && !sys.props.get("communitybuild.parallel").contains("false")
    if buildInParallel then {
      // Task is invariant in some Mill 1.x versions, while `execute` needs a single result type
      val tasks: Seq[Task[Any]] = projectsToTest.toSeq.flatMap {
        case ModuleInfo(_, name, module: ScalaModule) =>
          val testsCompile =
            if testingModeFor(name) == TestingMode.Disabled then None
            else testModuleOf(module).map(_.compile)
          Seq(module.compile, module.docJar) ++ testsCompile
        case _ => Nil
      }.map(_.asInstanceOf[Task[Any]])
      val start = System.currentTimeMillis()
      ctx.log.info(s"Building ${projectsToTest.size} modules in parallel (${tasks.size} tasks)")
      val outcome =
        try
          ctx.evaluator.execute(tasks).values match {
            case Result.Success(_) => "all tasks succeeded"
            case _: Result.Failure => "some tasks failed, they are evaluated again per module"
          }
        catch {
          case scala.util.control.NonFatal(ex) =>
            s"evaluation failed unexpectedly ($ex), modules are built sequentially"
        }
      ctx.log.info(s"Parallel build finished in ${System.currentTimeMillis() - start}ms: $outcome")
    }

    val projectsBuildResults = for {
      case (ModuleInfo(org, name, module: ScalaModule), idx) <- projectsToTest.toList.zipWithIndex
    } yield {
      System.gc()
      ctx.log.info(s"\nStarting build for $name - [$idx/${projectsToTest.size}]")
      val evaluator = new MillTaskEvaluator()
      import evaluator._
      val testingMode = testingModeFor(name)
      val testModule = testModuleOf(module)
      def test[T](selector: (TestModule & JavaModule) => Task.Named[T]): Option[Task.Named[T]] =
        testModule.map(selector)

      val compileResult = mayRetry(module.compile)(eval)
      val docResult = mayRetry(module.docJar):
        evalAsDependencyOf(compileResult)

      val testsCompileResult =
        test(_.compile).fold[EvalResult[CompilationResult]](EvalResult.skipped):
          mayRetry(_):
            evalWhen(testingMode != TestingMode.Disabled, compileResult)

      // Prefer testForked (Task.Command) over testCached: evaluating multiple testCached
      // tasks via Evaluator in one CB run can leave Mill's TaskCtx.dest stuck on an earlier
      // module ("Writing to …/claim not allowed during execution of `<other>.testCached`").
      val testsExecuteResults =
        test(_.testForked()).fold[EvalResult[Seq[TestResult]]](EvalResult.skipped):
          evalWhen(testingMode == TestingMode.Full, testsCompileResult)(_).map(_.results)

      val publishResult = module match {
        // Also custom publish traits that the scalafix rule does not replace with CommunityBuildPublishModule
        case module: PublishModule =>
          PublishResult(
            evalAsDependencyOf(compileResult, docResult)(
              module.publishLocal( /*localIvyRepo=*/ null /* use default */ )
            )
          )

        case _ =>
          ctx.log.error(s"Module $module is not a publish module, skipping publishing")
          PublishResult.skipped
      }

      ModuleBuildResults(
        artifactName = name,
        compile = collectCompileResults(compileResult),
        doc = DocsResult(docResult.map(_.path.toIO)),
        testsCompile = collectCompileResults(testsCompileResult),
        testsExecute = collectTestResults(testsExecuteResults),
        publish = publishResult,
        metadata = ModuleMetadata(
          crossScalaVersions = originalCrossScalaVersions.toSeq // Not project-specific
        )
      )
    }

    val buildSummary = BuildSummary(projectsBuildResults)
    ctx.log.info(s"""
                    |************************
                    |Build summary:
                    |${buildSummary.toJson}
                    |************************"
                    |""".stripMargin)

    val summaryPath = sys.env
      .get("CB_SUMMARY_FILE")
      .map(os.Path(_, os.pwd))
      .getOrElse(defaultOutputDir / "build-summary.txt")
    os.write.over(summaryPath, buildSummary.toJson)

    val failedModules = projectsBuildResults
      .filter(_.hasFailedStep)
      .map(_.artifactName)
    val hasFailedSteps = failedModules.nonEmpty
    val buildStatus =
      if (hasFailedSteps) "failure"
      else "success"
    val statusPath = sys.env
      .get("CB_STATUS_FILE")
      .map(os.Path(_, os.pwd))
      .getOrElse(defaultOutputDir / "build-status.txt")
    os.write.over(statusPath, buildStatus)
    if (hasFailedSteps) {
      throw new ProjectBuildFailureException(failedModules)
    }
  }

  private def collectCompileResults(evalResult: EvalResult[CompilationResult]): CompileResult = {
    // TODO: No direct access to CompileAnalysis, CompileResult contains path to serialized analysis
    // However using it would require external dependencies
    evalResult match {
      case EvalResult.Skipped => CompileResult.skipped()
      case _ =>
        CompileResult(
          evalResult.toStatus,
          failureContext = evalResult.toBuildError,
          warnings = 0,
          errors = 0,
          tookMs = evalResult.evalTime
        )
    }
  }

  private def collectTestResults(evalResult: EvalResult[Seq[TestResult]]): TestsResult = {
    import sbt.testing.Status
    val default = TestsResult(
      status = evalResult.toStatus,
      overall = TestStats.empty,
      tookMs = evalResult.evalTime
    )
    evalResult match {
      case EvalResult.Value(results, tookMs) =>
        // status is a string defined as sbt.testing.Status.toString
        val resultsStatus = results
          .groupBy(_.status)
          .map { case (key, values) => sbt.testing.Status.valueOf(key) -> values.size }

        def countOf(selected: Status*) = selected.foldLeft(0)(_ + resultsStatus.getOrElse(_, 0))

        default.copy(
          overall = TestStats(
            passed = countOf(Status.Success),
            failed = countOf(Status.Error, Status.Failure, Status.Canceled),
            ignored = countOf(Status.Ignored),
            skipped = countOf(Status.Skipped)
          )
        )
      case _ => default.copy(failureContext = evalResult.toBuildError)
    }
  }

  private def toMappingInfo(
      module: JavaModule
  )(using ctx: Ctx): Result[(String, ModuleInfo)] = {
    for {
      org <- module match {
        case m: PublishModule => tryEval(m.pomSettings).map(_.organization)
        // it's not a published module, we don't need to care about it as it's not going to be enlisted in targets
        case _ => Result.Success("")
      }
      name <- tryEval(module.artifactName)
      // The Mill plugin suffix is a part of the target name
      platformSuffix = tryEval(module.platformSuffix).toOption.getOrElse("")
      nameSuffix = if (isMillPluginSuffix(platformSuffix)) platformSuffix else ""
      info = ModuleInfo(org, name + nameSuffix, module)
    } yield info.targetName -> info
  }

  type ModuleMappings = Map[String, ModuleInfo]
  def getModuleMappings(using ctx: Ctx): ModuleMappings = {
    ctx.root.moduleInternal.modules.flatMap {
      case module: ScalaModule =>
        // Result does not have withFilter method, wrap it into the Option to allow for-comprehension
        for {
          scalaVersion <- tryEval(module.scalaVersion).toOption
          if scalaVersion == ctx.scalaVersion

          case platformSuffix: String <- tryEval(module.platformSuffix).toOption
          // JVM modules only, Scala.js/Native modules use `_sjs*`/`_native*` suffixes
          if platformSuffix.isEmpty || isMillPluginSuffix(platformSuffix)

          case (mapping @ (targetName, ModuleInfo(_, _, module))) <- toMappingInfo(module).toOption
        } yield mapping
      case other =>
        // We're only intrested in Scala modules
        None
    }.toMap
  }

  private def checkedModuleMappings(targetStrings: Set[String])(using ctx: Ctx): ModuleMappings = {
    val mappings = getModuleMappings
    val unmatched = targetStrings.diff(mappings.keySet).diff(Set("*%*"))
    if (unmatched.nonEmpty) {
      val msg =
        s"Failed to resolve mappings for ${unmatched.size}/${targetStrings.size} targets: ${unmatched.mkString(", ")}\n" + s"Found targets [${mappings.keySet.size}]: ${mappings.keySet.toSeq.sorted.mkString(", ")}"
      if (unmatched.size == targetStrings.size) sys.error(msg)
      else System.err.println(msg)
    }
    mappings
  }

  // Evaluation of mill targets/commands
  private def tryEval[T](task: Task.Named[T])(using ctx: Ctx): Result[T] =
    val evalState = ctx.evaluator.execute(Seq(task))
    evalState.values.map(_.head)

  // Extractors
  private case class ExtractorsCtx(scalaVersion: String) {
    val SymVer(scalaMajor, scalaMinor, _, _) = scalaVersion: @unchecked
    val currentBinaryVersion =
      if (scalaMajor == "2") s"$scalaMajor.$scalaMinor" else scalaMajor
  }
  private val SymVer = raw"(\d+)\.(\d+)\.(\d+)(\-.*)?".r
  private object IsScalaVersion {
    def unapply(v: String): Boolean = v match {
      case SymVer("3", _, _, _) => true
      case SymVer("2", "11" | "12" | "13", _, _) => true
      case _ => false
    }
  }
  private object MatchesScalaBinaryVersion:
    def unapply(v: String)(using ctx: ExtractorsCtx): Boolean = v match
      case IsScalaVersion() => v.toString.startsWith(ctx.currentBinaryVersion)
      case _ => false

  object serialization {
    // Used to asssume coding of Option as nulls, instead of arrays (default)
    import OptionPickler.{*, given}
    object OptionPickler extends upickle.AttributeTagged:
      override given OptionWriter[T: Writer]: Writer[Option[T]] =
        summon[Writer[T]].comap[Option[T]] {
          case None => null.asInstanceOf[T]
          case Some(x) => x
        }

      override given OptionReader[T: Reader]: Reader[Option[T]] = {
        new Reader.Delegate[Any, Option[T]](summon[Reader[T]].map(Some(_))) {
          override def visitNull(index: Int) = None
        }
      }

    given ReadWriter[TestingMode] = {
      import TestingMode._
      val DisabledString = "disabled"
      val CompileOnlyString = "compile-only"
      val FullString = "full"
      def toJson(x: TestingMode): String = x match {
        case Disabled => DisabledString
        case CompileOnly => CompileOnlyString
        case Full => FullString
      }
      def fromJson(str: String): TestingMode = str match {
        case DisabledString => Disabled
        case CompileOnlyString => CompileOnly
        case FullString => Full
      }
      readwriter[String].bimap[TestingMode](toJson, fromJson)
    }
    given Reader[DependencyOverride] =
      implicitly[Reader[String]].map(DependencyOverride(_))
    given Reader[ProjectOverrides] = macroR
    given Reader[ProjectsConfig] = macroR
    given Reader[ProjectBuildConfig] = macroR
    given Reader[ScalaVersionRange] = macroR
    given Reader[SourcePatch] = macroR
  }
}
