import scala.collection.JavaConverters._
import java.nio.file.Files
import java.io.File
import java.util.regex.Pattern

import scala.util.matching.Regex
import scala.language.higherKinds

// Wrap into object instead of package becouse mill does not handle packages in ammonite files
object Scala3CommunityBuild {
  import TaskEvaluator.EvalResult

  // Community projects configs
  case class ProjectBuildConfig(
      projects: ProjectsConfig = ProjectsConfig(),
      tests: TestingMode = TestingMode.Full,
      sourcePatches: Seq[SourcePatch] = Nil,
      dependencyOverrides: Seq[DependencyOverride] = Nil
  )

  case class ProjectOverrides(tests: Option[TestingMode] = None)
  case class ProjectsConfig(
      exclude: List[String] = Nil,
      overrides: Map[String, ProjectOverrides] = Map.empty
  )

  sealed trait TestingMode
  object TestingMode {
    case object Disabled extends TestingMode
    case object CompileOnly extends TestingMode
    case object Full extends TestingMode
  }

  /** scala-cli / Mill style coordinate, e.g. `dev.zio::zio:2.1.26`, `dev.zio:zio-test_2.13:2.1.26`.
    *
    * Format (same as Mill / scala-cli):
    *   org + scalaSuffix + name + platformSuffix + version
    *   scalaSuffix:    ":" | "::" | ":::"   (none | binary | full)
    *   platformSuffix: ":" | "::"           (none | platform)
    */
  // Mill wraps imported .sc sources in a generated class, and nested value classes are illegal.
  case class DependencyOverride(coord: String) {
    private def parts: DependencyOverride.Parts =
      DependencyOverride
        .parse(coord)
        .getOrElse(DependencyOverride.Parts("", "", "", 1))

    def organization: String = parts.organization
    def artifact: String = parts.artifact
    def version: String = parts.version

    /** `true` for `::` (binary) or `:::` (full) scala version suffixes. */
    def crossScalaVersion: Boolean = parts.scalaColons >= 2

    /** `true` only for `:::` (full Scala version suffix). */
    def crossFullScalaVersion: Boolean = parts.scalaColons == 3

    /** Stable key for merge: org + logical artifact (binary suffix stripped). */
    def moduleKey: String = {
      val logicalArtifact =
        DependencyOverride.stripScalaBinarySuffix(parts.artifact)
      parts.organization + "::" + logicalArtifact
    }

    /** True if this override applies to the published module `org:name`, eg. `zio_3` for `dev.zio::zio`. */
    def matches(org: String, name: String): Boolean =
      organization == org && {
        if (crossScalaVersion) name != artifact && DependencyOverride.stripScalaBinarySuffix(name) == artifact
        else name == artifact
      }
  }

  object DependencyOverride {
    private val ScalaBinarySuffix = raw"_(?:3|(?:2\.\d+))$$".r

    final case class Parts(
        organization: String,
        artifact: String,
        version: String,
        scalaColons: Int // 1 = none, 2 = binary, 3 = full
    )

    def stripScalaBinarySuffix(artifact: String): String =
      ScalaBinarySuffix.replaceFirstIn(artifact, "")

    def parse(coord: String): Option[Parts] = {
      val s = coord.trim
      if (s.isEmpty) None
      else {
        val orgEnd = s.indexOf(':')
        if (orgEnd <= 0) None
        else {
          val organization = s.substring(0, orgEnd)
          var i = orgEnd
          var scalaColons = 0
          while (i < s.length && s.charAt(i) == ':') {
            scalaColons += 1
            i += 1
          }
          if (scalaColons < 1 || scalaColons > 3 || i >= s.length) None
          else {
            val nameStart = i
            val platformStart = s.indexOf(':', nameStart)
            if (platformStart < 0) None
            else {
              val artifact = s.substring(nameStart, platformStart)
              i = platformStart
              var platformColons = 0
              while (i < s.length && s.charAt(i) == ':') {
                platformColons += 1
                i += 1
              }
              val version = s.substring(i)
              if (
                artifact.isEmpty || version.isEmpty || platformColons < 1 || platformColons > 2
              ) None
              else Some(Parts(organization, artifact, version, scalaColons))
            }
          }
        }
      }
    }
  }

  case class SourcePatch(
      path: String,
      pattern: String,
      replaceWith: String,
      selectVersion: Option[ScalaVersionRange] = None
  )
  case class ScalaVersionRange(
      min: Option[String] = None,
      max: Option[String] = None
  )

// Output
  case class BuildSummary(results: Seq[ModuleBuildResults]) {
    lazy val toJson: String = results
      .map(_.toJson)
      .mkString("[", ",", "]")
  }

  case class ModuleMetadata(
      crossScalaVersions: Seq[String]
  ) {
    lazy val toJson = {
      s"""{
      |  "crossScalaVersions": [${crossScalaVersions.map(SummaryJson.string).mkString(", ")}]
      |}""".mkString
    }
  }
  case class ModuleBuildResults(
      artifactName: String,
      compile: CompileResult,
      doc: DocsResult,
      testsCompile: CompileResult,
      testsExecute: TestsResult,
      publish: PublishResult,
      metadata: ModuleMetadata
  ) {
    def hasFailedStep: Boolean = {
      // Migration builds publish locally only so that intra-build dependencies expressed as
      // maven coordinates can resolve; neither publishing nor docs are part of their outcome.
      val requiredSteps: Seq[StepResult] =
        if (Utils.isMigratingBuild) Seq(compile, testsCompile, testsExecute)
        else Seq(compile, doc, testsCompile, testsExecute, publish)
      requiredSteps.exists(_.status == Status.Failed)
    }
    lazy val toJson = {
      s"""{
       | "module": ${SummaryJson.string(artifactName)},
       | "compile": ${compile.toJson},
       | "doc": ${doc.toJson},
       | "test-compile": ${testsCompile.toJson},
       | "test": ${testsExecute.toJson},
       | "publish": ${publish.toJson},
       | "metadata": ${metadata.toJson}
       |}""".stripMargin
    }
  }

  object ModuleBuildResults {
    /** Module was not run because an upstream dependency in this build failed first. */
    def skippedDueToFailedDependencies(
        artifactName: String,
        compileSkipContext: Option[FailureContext],
        crossScalaVersions: Seq[String]
    ): ModuleBuildResults = {
      val compileSkipped =
        CompileResult.skipped(failureContext = compileSkipContext)
      ModuleBuildResults(
        artifactName = artifactName,
        compile = compileSkipped,
        doc = DocsResult(
          status = Status.Skipped,
          failureContext = None,
          files = 0,
          totalSizeKb = 0,
          tookMs = 0
        ),
        testsCompile = compileSkipped,
        testsExecute = TestsResult(
          status = Status.Skipped,
          tookMs = 0,
          failureContext = None,
          overall = TestStats.empty,
          byFramework = Map.empty
        ),
        publish = PublishResult(
          status = Status.Skipped,
          failureContext = None,
          tookMs = 0
        ),
        metadata = ModuleMetadata(crossScalaVersions = crossScalaVersions)
      )
    }
  }

  sealed trait StepResult {
    def status: Status
    def tookMs: Int
    def failureContext: Option[FailureContext]
    def toJson: String

    protected def commonJsonFields: String = {
      val optFailureCtxJson =
        failureContext.fold("")(ctx => s""""failureContext": ${ctx.toJson}, """)
      s""""status": ${status.toJson}, ${optFailureCtxJson}"tookMs": ${tookMs}"""
    }
  }
  case class CompileResult(
      status: Status,
      failureContext: Option[FailureContext] = None,
      warnings: Int,
      errors: Int,
      tookMs: Int,
      sourceVersion: Option[String] = None
  ) extends StepResult {
    def toJson = {
      val optionals = Seq(
        sourceVersion.map(v => s""""sourceVersion": ${SummaryJson.string(v)}""")
      ).flatten
      val optionalsString =
        if (optionals.isEmpty) ""
        else optionals.mkString(", ", ", ", "")
      s"""{$commonJsonFields, "warnings": ${warnings}, "errors": ${errors}$optionalsString}"""
    }
  }

  object CompileResult {
    def skipped(failureContext: Option[FailureContext] = None): CompileResult =
      CompileResult(
        Status.Skipped,
        failureContext = failureContext,
        warnings = 0,
        errors = 0,
        tookMs = 0
      )
  }

  case class DocsResult(
      status: Status,
      failureContext: Option[FailureContext] = None,
      files: Int,
      totalSizeKb: Int,
      tookMs: Int
  ) extends StepResult {
    def toJson =
      s"""{$commonJsonFields, "files": ${files}, "totalSizeKb": ${totalSizeKb}}"""
  }
  object DocsResult {
    def apply(evalResult: EvalResult[File]): DocsResult = {
      evalResult match {
        case EvalResult.Value(targetDir, tookTime) if targetDir.exists() =>
          case class Stats(files: Int, totalSize: Long)
          val stats = Files
            .walk(targetDir.toPath())
            .filter(Files.isRegularFile(_))
            .iterator()
            .asScala
            .foldLeft(Stats(0, 0L)) { case (stats, path) =>
              stats.copy(
                files = stats.files + 1,
                totalSize = stats.totalSize + Files.size(path)
              )
            }
          DocsResult(
            Status.Ok,
            files = stats.files,
            totalSizeKb = (stats.totalSize / 1024L).toInt,
            tookMs = tookTime
          )
        case _ =>
          DocsResult(
            evalResult.toStatus,
            failureContext = evalResult.toBuildError,
            files = 0,
            totalSizeKb = 0,
            tookMs = evalResult.evalTime
          )
      }
    }
  }
  case class TestStats(passed: Int, failed: Int, ignored: Int, skipped: Int) {
    val total: Int = passed + failed + ignored + skipped
    def toJson(inlined: Boolean = false) = {
      val raw =
        s""""passed": ${passed}, "failed": ${failed}, "ignored": ${ignored}, "skipped": ${skipped}, "total": ${total}"""
      if (inlined) raw
      else s"{$raw}"
    }
  }
  object TestStats {
    val empty = TestStats(0, 0, 0, 0)
  }
  case class TestsResult(
      status: Status,
      tookMs: Int,
      failureContext: Option[FailureContext] = None,
      overall: TestStats = TestStats.empty,
      byFramework: Map[String, TestStats] = Map.empty
  ) extends StepResult {
    def toJson = {
      val byFrameworkJson = byFramework.toSeq
        .sortBy(_._1)
        .map { case (name, stats) =>
          s"""{"framework": ${SummaryJson.string(name)}, "stats": ${stats.toJson()}}"""
        }
        .mkString("[", ",", "]")
      s"""{$commonJsonFields, ${overall.toJson(inlined =
        true
      )}, "byFramework": ${byFrameworkJson}}"""
    }
  }
  case class PublishResult(
      status: Status,
      failureContext: Option[FailureContext] = None,
      tookMs: Int
  ) extends StepResult {
    def toJson = s"""{$commonJsonFields}"""
  }
  object PublishResult {
    def apply(evalResult: TaskEvaluator.EvalResult[Unit]): PublishResult = {
      val failureContext = evalResult.toBuildError
      val status = failureContext match {
        case Some(FailureContext.BuildError(reasons))
            if reasons.exists(_.contains("java.util.NoSuchElementException")) =>
          Status.Skipped
        case _ => evalResult.toStatus
      }
      PublishResult(
        status,
        failureContext = failureContext,
        tookMs = evalResult.evalTime
      )
    }

    def skipped: PublishResult =
      PublishResult(Status.Skipped, failureContext = None, tookMs = 0)
  }

  sealed abstract class Status(stringValue: String) {
    def toJson: String = s""""$stringValue""""
  }
  object Status {
    case object Ok extends Status("ok")
    case object Skipped extends Status("skipped")
    case object Failed extends Status("failed")
  }

  object SummaryJson {
    // Matches any ANSI escape sequence: CSI (colors, cursor moves, erase commands),
    // OSC (terminated by BEL or ST) and two-character escapes
    private val AnsiEscapePattern =
      "\\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)?|[@-Z\\\\-_])"

    def string(value: String): String = {
      val escaped = value
        .replaceAll(AnsiEscapePattern, "")
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
      s""""$escaped""""
    }
  }

  sealed trait FailureContext {
    def toJson: String
  }
  object FailureContext {

    case class WrongVersion(expected: String, actual: String) extends FailureContext {
      override def toJson: String =
        s"""{"type": "wrongVersion", "expected": ${SummaryJson.string(expected)}, "actual": ${SummaryJson.string(actual)}}"""
    }
    case class BuildError(reasons: List[String]) extends FailureContext {
      override def toJson: String = {
        val reasonsArray = reasons.distinct.map(SummaryJson.string).mkString("[", ", ", "]")
        s"""{"type": "buildError", "reasons": $reasonsArray}"""
      }
    }
  }

  object TaskEvaluator {
    type Milliseconds = Int
    sealed trait EvalResult[+T] {
      def evalTime: Milliseconds

      def isOk: Boolean = this.isInstanceOf[EvalResult.Value[_]]
      def getOrElse[U >: T](default: => U): U = this match {
        case EvalResult.Value(value, _) => value
        case _                          => default
      }

      def map[U](fn: T => U): EvalResult[U] = this match {
        case EvalResult.Value(value, tookMs) => EvalResult.Value(fn(value), tookMs)
        case other                           => other.asInstanceOf[EvalResult[U]]
      }

      def toStatus: Status = this match {
        case _: EvalResult.Value[_] => Status.Ok
        case _: EvalResult.Failure  => Status.Failed
        case EvalResult.Skipped     => Status.Skipped
      }

      def toBuildError: Option[FailureContext.BuildError] = this match {
        case EvalResult.Failure(reasons, _) =>
          Some(FailureContext.BuildError(reasons.map(_.toString).distinct))
        case _ => None
      }
    }
    object EvalResult {
      case class Value[+T](value: T, evalTime: Milliseconds) extends EvalResult[T]
      case class Failure(reasons: List[Throwable], evalTime: Milliseconds)
          extends EvalResult[Nothing]
      case object Skipped extends EvalResult[Nothing] {
        override final val evalTime: Milliseconds = 0
      }
      def skipped: EvalResult[Nothing] = Skipped
    }

    sealed trait EvaluationException extends Exception
    case class UnkownTaskException(taskName: String) extends EvaluationException
    case class EvaluationFailure(msg: String) extends EvaluationException
  }

  abstract class TaskEvaluator[Task[_]] {
    import TaskEvaluator._
    def eval[T](task: Task[T]): EvalResult[T]

    def evalWhen[T](predicate: => Boolean, dependencies: EvalResult[_]*)(
        task: Task[T]
    ): EvalResult[T] = {
      if (predicate) evalAsDependencyOf(dependencies: _*)(task)
      else EvalResult.Skipped
    }

    def evalAsDependencyOf[T](
        dependencies: EvalResult[_]*
    )(task: Task[T]): EvalResult[T] = {
      val shouldSkip = dependencies.exists(!_.isOk)
      if (shouldSkip) EvalResult.Skipped
      else eval(task)
    }
  }

  class ProjectBuildFailureException(failedModules: Seq[String])
      extends Exception(
        s"${failedModules.size} module(s) finished with failures: ${failedModules.mkString(", ")}"
      ) {
    // Don't collect stack trace
    override def fillInStackTrace(): Throwable = this
  }

  object Utils {
    /** Mill plugins publish JVM artifacts with a `_mill<binVersion>` platform suffix, eg. `_mill1`, `_mill0.11`. */
    def isMillPluginSuffix(suffix: String): Boolean = MillPluginSuffix.pattern.matcher(suffix).matches()
    private val MillPluginSuffix = raw"_mill\d+(\.\d+)?".r
    /** Target `org%name` of a Mill plugin artifact, eg. `com.goyeau%mill-git_mill1` */
    def isMillPluginTarget(target: String): Boolean =
      MillPluginSuffix.findAllMatchIn(target).exists(_.end == target.length)

    /** Set by build-revision.sh via OPENCB_MIGRATING / -Dcommunitybuild.migrating. */
    def isMigratingBuild: Boolean =
      sys.props
        .get("communitybuild.migrating")
        .orElse(sys.env.get("OPENCB_MIGRATING"))
        .exists(v => v.equalsIgnoreCase("true") || v == "1")

    /** Migration builds only need compile (+ rewrite); never run tests. */
    def testingModeForBuild(configured: TestingMode): TestingMode =
      if (isMigratingBuild && configured == TestingMode.Full) TestingMode.CompileOnly
      else configured

    case class SemVersion(major: Int, minor: Int, patch: Int, preRelease: Option[String]) {
      def render = s"$major.$minor.$patch${preRelease.fold("")("-" + _)}"
    }
    object SemVersionExt {
      val SemVerPattern = raw"(\d+)\.(\d+)\.(\d+)(?:-(\w\d+))?.*".r
      def unapply(v: String) = v match {
        case SemVerPattern(major, minor, patch, preRelease) =>
          Some(SemVersion(major.toInt, minor.toInt, patch.toInt, Option(preRelease)))
        case _ => None
      }
    }

    // Some projects might define dual versionings for some of their projects,
    // eg. disneystreaming/weaver-test defines major.minor+1.patch for CE3 builds
    sealed trait DualVersioningType {
      import DualVersioningType._
      def matches(globalVersion: Version, currentVersion: Version): Boolean
      def apply(version: Version): Option[SemVersion]
    }
    object DualVersioningType {
      type Version = String
      def resolve = {
        val MinorPrefix = "minor:"
        sys.props.get("communitybuild.dualVersion") match {
          case Some(tpe) if tpe.startsWith(MinorPrefix) =>
            scala.util.Try(tpe.stripPrefix(MinorPrefix).toInt).map(DualMinor(_)).toOption
          case _ => None
        }
      }
      case class DualMinor(diff: Int) extends DualVersioningType {
        override def matches(globalVersion: String, currentVersion: String): Boolean = {
          (globalVersion, currentVersion) match {
            case (SemVersionExt(_), SemVersionExt(target)) =>
              apply(globalVersion).get == target
            case _ => false
          }
        }
        override def apply(version: Version): Option[SemVersion] = {
          version match {
            case SemVersionExt(ver) => Some(ver.copy(minor = ver.minor + diff))
            case _                  => None
          }
        }
      }
    }

    def filterTargets(targets: Seq[String], excludedPatterns: Seq[Regex]) = {
      targets.filter { target =>
        target.split("%") match {
          case Array(_, name) =>
            val excludingPattern = excludedPatterns.find { pattern =>
              // No Regex.matches in Scala 2.12 (!sic)
              pattern
                .findFirstIn(name)
                .orElse(pattern.findFirstIn(target))
                .filter(matched => matched == name || matched == target)
                .isDefined
            }
            excludingPattern.foreach { pattern =>
              println(s"Excluding target '$target' - matches exclusion rule: '${pattern}'")
            }
            excludingPattern.isEmpty
          case _ =>
            println(s"Excluding target '$target' - incompatible format")
            false
        }
      }
    }

    private val multiStringSettings = Seq(
      "-scalajs-mapSourceURI",
      "-language",
      "-Wconf",
      "-Xmacro-settings",
      "-Yimports",
      "-Yfrom-tasty-ignore-list"
    )

    object logOnce extends Function[String, Unit] {
      // Called from parallel sbt settings evaluation; mutable.Set races can livelock.
      private val logged = scala.collection.concurrent.TrieMap.empty[String, Unit]
      override def apply(v: String): Unit =
        if (logged.putIfAbsent(v, ()).isEmpty) println(s"OpenCB::$v")
    }
    // Invalid scalac options but not checked before 3.5.0-RC
    val invalidLanguageOptions = 0.until(5).map(v => s"3.$v") ++ Seq(
      "_",
      "experimental",
      "future",
      "scala3",
      "Scala3",
      "scala2",
      "Scala2",
      "scala2Compat",
      "Scala2Compat"
    )
    val ignoredScalacOptions = invalidLanguageOptions.map(v => s"-language:$v")

    /** Split by comma only when the remainder starts a new option (-, !, REQUIRE:, MATCH:), so e.g. "-opt-inline:**,!java.**" stays one token. */
    def splitScalacOptionArgs(s: String): List[String] = {
      val trimmed = s.trim
      if (trimmed.isEmpty) return Nil
      val result = List.newBuilder[String]
      var start = 0
      var i = 0
      while (i < trimmed.length) {
        if (trimmed(i) == ',') {
          val afterComma = trimmed.substring(i + 1).trim
          if (
            afterComma.startsWith("-") || afterComma.startsWith("!") ||
            afterComma.startsWith("REQUIRE:") || afterComma.startsWith("MATCH:")
          ) {
            result += trimmed.substring(start, i).trim
            start = i + 1
          }
        }
        i += 1
      }
      result += trimmed.substring(start).trim
      result.result().filter(_.nonEmpty)
    }

    def mapScalacOptions(
        scalaVersion: Option[String],
        current: Seq[String],
        append: Seq[String],
        remove: Seq[String]
    ): Seq[String] = {
      val (removeMatchSettings, removeSettings) =
        (remove.map(_.stripPrefix("REQUIRE:")) ++ ignoredScalacOptions).partition {
          _.startsWith("MATCH:")
        }
      val matchPatterns = removeMatchSettings.map(_.stripPrefix("MATCH:"))

      val (required, standardAppendSettings) = append.partition(_.startsWith("REQUIRE:"))
      val requiredAppendSettings = required.map(_.stripPrefix("REQUIRE:"))

      def isSourceVersion(v: String) = v.matches(raw"^-?-source(:(future|(\d\.\d+))(-migration)?)?")
      def resolveSourceVersion(v: String): Option[String] = v.split(":").drop(1).headOption
      val SourceVersionPattern = raw"^((3\.\d+|future)(-migration)?)$$".r
      val definedSourceSetting = current.find(isSourceVersion)
      lazy val definedSourceVersion: Option[String] =
        definedSourceSetting
          .flatMap(resolveSourceVersion) // -source:version
          .orElse(current.find(SourceVersionPattern.findFirstIn(_).isDefined)) // -source version
          .flatMap(SourceVersionPattern.findFirstMatchIn(_))
          .flatMap(m => Option(m.group(1)))
      lazy val requiredSourceVersion =
        requiredAppendSettings.find(isSourceVersion).flatMap(resolveSourceVersion)
      lazy val usesFutureSourceVersion =
        Seq("future", "future-migration").exists(definedSourceVersion.contains)

      val appendSettings = {
        def excludeIf(setting: String, expr: Boolean, reason: => String) = {
          if (expr) logOnce(s"Would not apply setting `$setting`: $reason")
          expr
        }

        val forcedSourceSettings: Seq[String] =
          requiredSourceVersion
            .map("-source:" + _)
            .orElse {
              if (usesFutureSourceVersion) Some("-source:future-migration")
              else None
            }
            .toSeq
        standardAppendSettings.filterNot { setting =>
          isSourceVersion(setting) && {
            excludeIf(
              setting,
              definedSourceVersion.nonEmpty,
              s"Project has predefined source version: ${definedSourceVersion.get}}"
            ) || excludeIf(
              setting,
              forcedSourceSettings.nonEmpty,
              s"Needs to use forced source version: $forcedSourceSettings instead of ${definedSourceVersion}"
            )
          }
        } ++ forcedSourceSettings
      }

      type ScalacOptionsTransformer = Seq[String] => Seq[String]

      val filterLanguage: ScalacOptionsTransformer = _.flatMap {
        case opt if opt.startsWith("-language:") =>
          opt.stripPrefix("-language:").split(',').map(v => s"-language:$v")
        case opt => List(opt)
      }

      val filterByRegex: ScalacOptionsTransformer = {
        val normalizedExcludePatterns = (appendSettings ++ removeSettings).distinct.map { setting =>
          Seq[String => String](
            setting => if (setting.startsWith("--")) setting.tail else setting,
            setting => {
              setting.indexOf(':') match {
                case -1 => setting
                case n =>
                  val name = setting.substring(0, n)
                  def pattern = s"$name(:.*)?"
                  if (multiStringSettings.contains(name)) setting // use original full setting
                  else pattern
              }
            },
            setting =>
              // Quote literal settings so chars like * and . in e.g. -opt-inline:** or !java.** are not regex
              if (setting.endsWith("(:.*)?")) raw"^-?$setting" 
              else "^-?" + Pattern.quote(setting)
          ).reduce(_.andThen(_))
            .apply(setting)
        }
        // filter out by regex
        _.filterNot { s =>
          def isMatching(reason: String, found: Option[String]): Boolean = found match {
            case Some(matched) =>
              if (!appendSettings.contains(s))
                logOnce(s"Filter out '$s', $reason '$matched'")
              true
            case _ => false
          }
          isMatching("matches setting pattern", normalizedExcludePatterns.find(s.matches(_))) ||
          isMatching("matches regex", matchPatterns.find(s.matches(_))) ||
          definedSourceVersion.isEmpty && isMatching(
            "is dangling source version",
            SourceVersionPattern.findFirstIn(s.trim())
          )
        }
      }

      val adjustJavaTargetVersion: ScalacOptionsTransformer = { settings =>
        object IntValue {
          def unapply(value: String): Option[Int] =
            Option(value)
              .filter(_.forall(_.isDigit))
              .map(_.toInt)
        }
        abstract class IntSettingExtractor(names: String*) {
          private val Self = this
          private val IntSetting = s"""^-{1,2}(${names.mkString("|")}):?(\\d+)?""".r
          def unapply(option: String): Option[Option[Int]] = option match {
            case IntSetting(_, IntValue(version)) => Some(Some(version))
            case IntSetting(_, _)                 => Some(None)
            case _                                => None
          }
          def unapply(options: Seq[String]): Option[Option[Int]] = options match {
            case Seq(Self(version))                 => Some(version)
            case Seq(Self(None), IntValue(version)) => Some(Some(version))
            case opts =>
              val _ = opts.ensuring(
                _.size <= 2,
                s"Invalid usage: expecting collection of at most 2 elements, got ${opts.size}: $opts"
              )
              None
          }
        }
        object JavaOutputVersion extends IntSettingExtractor("java-output-version", "release")
        object UncheckedJavaOutputVersion
            extends IntSettingExtractor("Xunchecked-java-output-version", "Xtarget")

        val MinJdkVersion = scalaVersion match {
          case None => 17
          case Some(version) =>
            version
              .split('.')
              .take(2)
              .map(_.toInt) match {
              case Array(3, minor) if minor >= 8 => 17
              case _                             => 8
            }
        }
        val MinJavaOutputVersion = s"--java-output-version:$MinJdkVersion"
        val MinUncheckedJavaOutputVersion = s"-Xunchecked-java-output-version:$MinJdkVersion"

        settings
          .map {
            // --setting:value syntax
            case JavaOutputVersion(Some(version)) if version < MinJdkVersion =>
              MinJavaOutputVersion
            case UncheckedJavaOutputVersion(Some(version)) if version < MinJdkVersion =>
              MinUncheckedJavaOutputVersion
            case opt => opt
          }
          .sliding(2, 1)
          .zipWithIndex
          .flatMap {
            // --setting value syntax
            case (JavaOutputVersion(Some(version)), _) if version < MinJdkVersion =>
              Seq(MinJavaOutputVersion)
            case (UncheckedJavaOutputVersion(Some(version)), _) if version < MinJdkVersion =>
              Seq(MinUncheckedJavaOutputVersion)
            case (opts, idx) =>
              // Include only head to avoid duplicates. Add both elements only from last group, otherwise last option would be lost
              if (idx + 2 < settings.size) Seq(opts.head)
              else opts
          }
          .toSeq
      }

      val transformers = Seq[ScalacOptionsTransformer](
        filterLanguage,
        adjustJavaTargetVersion,
        filterByRegex,
        _ ++ appendSettings.distinct
      )

      transformers.foldLeft(current) { case (options, transform) =>
        transform(options)
      }
    }

    case class LibraryDependency(
        organization: String,
        artifact: String,
        version: String,
        scalaColons: Int // 1 = none, 2 = binary, 3 = full
    ) {
      def crossScalaVersion: Boolean = scalaColons >= 2
      def crossFullScalaVersion: Boolean = scalaColons == 3

      override def toString(): String = {
        val crossVersion =
          if (crossFullScalaVersion) "%%%"
          else if (crossScalaVersion) "%%"
          else "%"
        s"$organization $crossVersion $artifact % $version"
      }
    }

    private def escapeScalaVersion(scalaVersion: String)(str: String): String =
      str.replace("<SCALA_VERSION>", scalaVersion)

    def parseLibraryDependency(coord: String): Option[LibraryDependency] =
      DependencyOverride.parse(coord).map { p =>
        LibraryDependency(
          p.organization,
          p.artifact,
          p.version,
          scalaColons = p.scalaColons
        )
      }

    def parseLibraryDependencies(
        coords: Seq[String],
        scalaVersion: String
    ): Seq[LibraryDependency] =
      coords
        .map(escapeScalaVersion(scalaVersion)(_))
        .filter(_.nonEmpty)
        .flatMap(parseLibraryDependency)

    final val ExtraLibraryDependenciesProp = "communitybuild.project.dependencies.add"
    def extraLibraryDependencies(scalaVersion: String): Seq[LibraryDependency] =
      parseLibraryDependencies(
        sys.props
          .getOrElse(ExtraLibraryDependenciesProp, "")
          .split(';')
          .filter(_.nonEmpty)
          .toSeq,
        scalaVersion
      ).map { dep =>
        logOnce(s"Would include extra dependency: $dep")
        dep
      }
  }

}
