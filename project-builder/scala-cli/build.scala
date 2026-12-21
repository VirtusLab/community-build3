//> using toolkit 0.7.0
//> using scala 3.3
//> using file ../shared/CommunityBuildCore.scala
//> using file ../shared/searchAndReplace.scala
//> using main-class buildScalaCliProject

import Scala3CommunityBuild.*
import scala.util.CommandLineParser.FromString

import uPickleSerializers.OptionPickler.read
import java.nio.file.Path
import TaskEvaluator.EvalResult
import os.CommandResult
@main def buildScalaCliProject(
    repositoryDir: os.Path,
    scalaVersion: String,
    configJson: String,
    mavenRepoURL: String,
    extraLibraryDependenciesString: String,
    extraScalacOptions: String
): Unit = {
  // For compatibility with other build tools s use logic from CBCore
  // Set system property if missing
  sys.props.getOrElseUpdate(Utils.ExtraLibraryDependenciesProp, extraLibraryDependenciesString)
  println(System.getProperty(Utils.ExtraLibraryDependenciesProp))
  println(s"Build config: ${configJson}")
  val config =
    if (configJson.isEmpty()) ProjectBuildConfig()
    else read[ProjectBuildConfig](configJson)
  println(s"Parsed config: ${config}")

  config.sourcePatches.foreach { case SourcePatch(path, pattern, replaceWith, _) =>
    // TODO: version select unsupported
    searchAndReplace((repositoryDir / os.RelPath(path)).toNIO, pattern, replaceWith)
  }

  val evaluator = CliTaskEvaluator(
    scalaVersion = scalaVersion,
    repositoryDir = repositoryDir,
    mavenRepoURL = Option(mavenRepoURL).filterNot(_.isEmpty),
    dependencyOverrides = config.dependencyOverrides,
    extraScalacOptions = Scala3CommunityBuild.Utils.splitScalacOptionArgs(extraScalacOptions).map {
      case s"REQUIRE:$opt" => opt
      case opt             => opt
    }
  )
  import evaluator.{eval, evalAsDependencyOf, evalWhen}

  val isMigrating = Utils.isMigratingBuild
  if (isMigrating)
    println(
      "Migration rewrite build detected: skipping test execution, tolerating doc failures"
    )
  val testingMode = Utils.testingModeForBuild(config.tests)

  val compileResult = eval[Unit](cmd("compile"))
  val docResult = evalAsDependencyOf(compileResult)("doc", "--force")
  val testsCompileResult =
    evalWhen[Unit](testingMode != TestingMode.Disabled, compileResult)(
      cmd("compile", "--test")
    )
  val testsExecuteResults =
    evalWhen[Unit](testingMode == TestingMode.Full, compileResult)(
      cmd("test").copy(errHandler =
        (stderr, failure) =>
          if (stderr.contains("No test framework found"))
            EvalResult.Skipped
          else failure
      )
    )
  val publishResult = PublishResult.skipped

  def collectCompileResults(evalResult: EvalResult[Unit]): CompileResult =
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

  val projectResults = ModuleBuildResults(
    artifactName = "",
    compile = collectCompileResults(compileResult),
    doc = DocsResult(
      docResult.map(_ => (repositoryDir / "scala-doc").toNIO.toFile)
    ),
    testsCompile = collectCompileResults(testsCompileResult),
    testsExecute = TestsResult(
      status = testsExecuteResults.toStatus,
      failureContext = testsExecuteResults.toBuildError,
      overall = TestStats.empty,
      tookMs = testsExecuteResults.evalTime
    ),
    publish = publishResult,
    metadata = ModuleMetadata(
      crossScalaVersions = Nil // todo
    )
  )

  val projectsBuildResults = projectResults :: Nil
  val buildSummary = BuildSummary(projectsBuildResults)

  println(s"""
     |************************
     |Build summary:
     |${buildSummary.toJson}
     |************************"
     |""".stripMargin)

  val summaryPath = sys.env
    .get("CB_SUMMARY_FILE")
    .map(os.Path(_, os.pwd))
    .getOrElse(os.pwd / "build-summary.txt")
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
    .getOrElse(os.pwd / "build-status.txt")
  os.write.over(statusPath, buildStatus)
  if (hasFailedSteps) {
    throw new ProjectBuildFailureException(failedModules)
  }
}

case class CliCommand[T](
    command: Seq[String],
    errHandler: (String, EvalResult.Failure) => EvalResult[T]
) {
  override def toString(): String = s"${command.mkString(" ")}"
}
def cmd(args: String*) = CliCommand[Unit](args, (_, failure) => failure)
class CliTaskEvaluator(
    scalaVersion: String,
    repositoryDir: os.Path,
    mavenRepoURL: Option[String],
    dependencyOverrides: Seq[DependencyOverride],
    extraScalacOptions: List[String]
) extends TaskEvaluator[CliCommand] {
  import TaskEvaluator.*

  def evalAsDependencyOf(
      dependencies: EvalResult[_]*
  )(command: String*): EvalResult[Unit] = {
    val shouldSkip = dependencies.exists {
      case _: EvalResult.Value[_] => false
      case _                      => true
    }
    if (shouldSkip) EvalResult.Skipped
    else eval(cmd(command*))
  }

  def eval[T](task: CliCommand[T]): EvalResult[T] = {
    println(s"Evaluating: ${task}")
    val extraLibraryDependencies = Utils.extraLibraryDependencies(scalaVersion).map {
      case Utils.LibraryDependency(org, artifact, version, scalaColons) =>
        val cross =
          if (scalaColons == 3) ":::"
          else if (scalaColons == 2) "::"
          else ":"
        s"--dependency=$org$cross$artifact:$version"
    }
    val dependencyOverrideArgs = dependencyOverrides.distinct.flatMap { dep =>
      Utils.logOnce(s"Would apply dependencyOverride via scala-cli --dep: ${dep.coord}")
      Seq("--dep", dep.coord)
    }
    val evalStart = System.currentTimeMillis()
    val stderrLines = collection.mutable.ArrayBuffer.empty[String]
    val proc = os
      .proc(
        "scala-cli",
        "--cli-version=1.15.0",
        "--power",
        task.command,
        repositoryDir,
        "--jvm=21",
        s"--scala-version=${scalaVersion}",
        "--scalac-option=-J-Xss10M",
        "--scalac-option=-J-Xmx7G",
        "--scalac-option=-J-Xms4G",
        mavenRepoURL.map(s"--repository=" + _).toList,
        extraLibraryDependencies,
        dependencyOverrideArgs,
        extraScalacOptions.map("--scala-option=" + _),
        "--platform=jvm"
      )
      .call(
        cwd = repositoryDir,
        check = false,
        stdout = os.Inherit,
        stderr = os.ProcessOutput.Readlines { line =>
          stderrLines.synchronized(stderrLines += line)
          System.err.println(line)
        }
      )
    val result = proc.exitCode
    val stderrContent = stderrLines.synchronized(stderrLines.mkString("\n"))
    val tookMillis = (System.currentTimeMillis() - evalStart).toInt
    def nullT = null.asInstanceOf[T]
    result match {
      case 0 =>
        println(s"Successfully evaluated: $task")
        EvalResult.Value(nullT, evalTime = tookMillis)
      case exitCode =>
        println(s"Failed to evaluated: $task, exitCode ${exitCode}")
        val failure = EvalResult.Failure(
          EvaluationFailure(stderrContent) :: Nil,
          evalTime = tookMillis
        )
        task.errHandler(stderrContent, failure)
    }
  }
}

object uPickleSerializers {
  import OptionPickler.{*, given}
  object OptionPickler extends upickle.AttributeTagged:
    override given OptionWriter[T: Writer]: Writer[Option[T]] =
      summon[Writer[T]].comap[Option[T]] {
        case None    => null.asInstanceOf[T]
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
      case Disabled    => DisabledString
      case CompileOnly => CompileOnlyString
      case Full        => FullString
    }
    def fromJson(str: String): TestingMode = str match {
      case DisabledString    => Disabled
      case CompileOnlyString => CompileOnly
      case FullString        => Full
    }
    readwriter[String].bimap[TestingMode](toJson, fromJson)
  }

  given Reader[ProjectOverrides] = macroR
  given Reader[ProjectsConfig] = macroR
  given Reader[DependencyOverride] =
    implicitly[Reader[String]].map(DependencyOverride(_))
  given Reader[ProjectBuildConfig] = macroR
  given Reader[ScalaVersionRange] = macroR
  given Reader[SourcePatch] = macroR
}

private given FromString[os.Path] = { str =>
  val nio = java.nio.file.Paths.get(str)
  os.Path(nio.toAbsolutePath())
}
