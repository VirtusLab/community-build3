import pureconfig._
import pureconfig.generic.derivation.EnumConfigReader
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

type AsyncResponse[T] = ExecutionContext ?=> Future[T]

def traverseBounded[A, B](items: Iterator[A], parallelism: Int)(f: (A, Int) => Future[B])(using
    ExecutionContext
): Future[Seq[B]] =
  val source = items.zipWithIndex
  val results = scala.collection.concurrent.TrieMap.empty[Int, B]
  def next(): Option[(A, Int)] = source.synchronized(Option.when(source.hasNext)(source.next()))
  def worker(): Future[Unit] = next() match
    case None => Future.unit
    case Some((item, idx)) =>
      Future.unit.flatMap(_ => f(item, idx)).flatMap { res =>
        results.update(idx, res)
        worker()
      }
  Future
    .sequence(List.fill(parallelism.max(1))(worker()))
    .map(_ => results.toSeq.sortBy(_._1).map(_._2))

sealed case class Project(organization: String, repository: String):
  lazy val show = s"${organization}_$repository"
  def coordinates = s"$organization/$repository"
  def serialize: String = s"$organization;$repository"

  def raw = this match
    case _: StarredProject => Project(organization, repository)
    case _                 => this
/** A Scaladex search hit. `dependents` counts Scaladex projects that depend on it. */
class StarredProject(organization: String, repository: String)(val stars: Int, val dependents: Int = 0)
    extends Project(organization, repository) {
  override def serialize = s"$organization;$repository;$stars;$dependents"
}

object Project:
  given Ordering[Project] = Ordering.by(_.show)

  def load(line: String) =
    line match {
      case s"$org;$repo;$stars;$dependents" => StarredProject(org, repo)(stars.toInt, dependents.toInt)
      case s"$org;$repo;$stars"             => StarredProject(org, repo)(stars.toInt)
      case s"$org;$repo"        => Project(org, repo)
      case s"$org/$repo"        => Project(org, repo)
      case s"$org,$repo"        => Project(org, repo)
    }

case class ProjectVersion(p: Project, v: String) {
  def showName = p.show
}

case class MvnMapping(
    name: String,
    version: String,
    mvn: String,
    deps: Seq[String]
):
  def show = (Seq(name, version, mvn) ++ deps).mkString(",")

object MvnMapping:
  def load(s: String) =
    val Array(name, version, mvn, deps*) = s.split(","): @unchecked
    MvnMapping(name, version, mvn, deps)

case class TargetId(org: String, name: String):
  def asMvnStr = org + "%" + name

case class Dep(id: TargetId, version: String):
  def asMvnStr = id.asMvnStr + "%" + version

case class Target(id: TargetId, deps: Seq[Dep])
object Target:
  object BuildAll extends Target(TargetId("*", "*"), Nil)

case class LoadedProject(p: Project, v: String, targets: Seq[Target])

case class DependencyGraph(scalaRelease: String, projects: Seq[LoadedProject])

case class BuildStep(
    p: Project,
    originalVersion: String,
    publishVersion: Option[String],
    targets: Seq[TargetId],
    depOverrides: Seq[Dep]
)

case class BuildPlan(scalaVersion: String, steps: Seq[Seq[BuildStep]])

case class ProjectBuildDef(
    project: Project,
    dependencies: Array[Project],
    repoUrl: String,
    revision: String,
    version: String,
    targets: String,
    publishedScalaVersion: Option[String],
    config: Option[ProjectBuildConfig]
)

enum TestingMode derives EnumConfigReader:
  case Disabled, CompileOnly, Full
object TestingMode:
  def default = TestingMode.Full

// Community projects configs
case class JavaConfig(version: Option[String] = None) derives ConfigReader
case class SbtConfig(commands: List[String] = Nil, options: List[String] = Nil) derives ConfigReader
case class MillConfig(options: List[String] = Nil) derives ConfigReader
/** Git checkout tweaks for projects that need more than a depth=1 shallow clone. */
case class GitConfig(
    /** Fetch tags and unshallow history (dynver, JGit tag scans, git describe, etc.). */
    unshallow: Boolean = false
) derives ConfigReader
case class ProjectOverrides(tests: Option[TestingMode] = None) derives ConfigReader
case class ProjectsConfig(
    exclude: List[String] = Nil,
    overrides: Map[String, ProjectOverrides] = Map.empty
) derives ConfigReader
// Describes a simple textual replecement performed on path (relative Unix-style path to the file
case class SourcePatch(path: String, pattern: String, replaceWith: String, selectVersion: Option[ScalaVersionRange] = None) derives ConfigReader
case class ScalaVersionRange(min: Option[String] = None, max: Option[String] = None) derives ConfigReader
/** Checks out `revision` (tag, branch or commit) instead of the planned one when the tested Scala version is in `selectVersion`. */
case class RevisionOverride(revision: String, selectVersion: ScalaVersionRange) derives ConfigReader

/** scala-cli / Mill style coordinate, e.g. `dev.zio::zio:2.1.26`, `dev.zio:zio-test_2.13:2.1.26`.
  *
  * Format (same as Mill / scala-cli):
  * {{{
  *   org + scalaSuffix + name + platformSuffix + version
  *   scalaSuffix:    ":" | "::" | ":::"   (none | binary | full)
  *   platformSuffix: ":" | "::"           (none | platform)
  * }}}
  */
case class DependencyOverride(coord: String) extends AnyVal:
  private def parts: DependencyOverride.Parts =
    DependencyOverride.parse(coord).getOrElse(DependencyOverride.Parts("", "", "", scalaColons = 1))

  def organization: String = parts.organization
  def artifact: String = parts.artifact
  def version: String = parts.version

  /** `true` for `::` (binary) or `:::` (full) scala version suffixes. */
  def crossScalaVersion: Boolean = parts.scalaColons >= 2

  /** `true` only for `:::` (full Scala version suffix). */
  def crossFullScalaVersion: Boolean = parts.scalaColons == 3

  /** Stable key for merge: org + logical artifact (binary suffix stripped). */
  def moduleKey: String =
    val logicalArtifact =
      DependencyOverride.stripScalaBinarySuffix(parts.artifact)
    s"${parts.organization}::$logicalArtifact"

object DependencyOverride:
  private val ScalaBinarySuffix = raw"_(?:3|(?:2\.\d+))$$".r

  final case class Parts(
      organization: String,
      artifact: String,
      version: String,
      scalaColons: Int // 1 = none, 2 = binary, 3 = full
  )

  given ConfigReader[DependencyOverride] =
    ConfigReader[String].map(DependencyOverride(_))

  def scala(organization: String, artifact: String, version: String): DependencyOverride =
    DependencyOverride(s"$organization::$artifact:$version")

  def java(organization: String, artifact: String, version: String): DependencyOverride =
    DependencyOverride(s"$organization:$artifact:$version")

  def stripScalaBinarySuffix(artifact: String): String =
    ScalaBinarySuffix.replaceFirstIn(artifact, "")

  /** Parse a scala-cli / Mill dependency coordinate. */
  def parse(coord: String): Option[Parts] =
    val s = coord.trim
    if s.isEmpty then None
    else
      val orgEnd = s.indexOf(':')
      if orgEnd <= 0 then None
      else
        val organization = s.substring(0, orgEnd)
        var i = orgEnd
        var scalaColons = 0
        while i < s.length && s.charAt(i) == ':' do
          scalaColons += 1
          i += 1
        if scalaColons < 1 || scalaColons > 3 || i >= s.length then None
        else
          val nameStart = i
          val platformStart = s.indexOf(':', nameStart)
          if platformStart < 0 then None
          else
            val artifact = s.substring(nameStart, platformStart)
            i = platformStart
            var platformColons = 0
            while i < s.length && s.charAt(i) == ':' do
              platformColons += 1
              i += 1
            val version = s.substring(i)
            if artifact.isEmpty || version.isEmpty || platformColons < 1 || platformColons > 2 then None
            else Some(Parts(organization, artifact, version, scalaColons))

case class ProjectBuildConfig(
    projects: ProjectsConfig = ProjectsConfig(),
    java: JavaConfig = JavaConfig(),
    sbt: SbtConfig = SbtConfig(),
    mill: MillConfig = MillConfig(),
    git: GitConfig = GitConfig(),
    tests: TestingMode = TestingMode.default,
    sourceVersion: Option[String] = None,
    /** Repo-relative directory of the build to use, overriding build-tool discovery (e.g. "sdks/scala"). */
    buildDir: Option[String] = None,
    migrationVersions: List[String] = Nil,
    scalacOptions: List[String] = Nil,
    sourcePatches: List[SourcePatch] = Nil,
    revisionOverrides: List[RevisionOverride] = Nil,
    dependencyOverrides: List[DependencyOverride] = Nil
) derives ConfigReader

object ProjectBuildConfig {
  val empty = ProjectBuildConfig()
}

case class SemVersion(
    major: Int,
    minor: Int,
    patch: Int,
    milestone: Option[String] = None
) extends Ordered[SemVersion] {
  def show = milestone.foldLeft(s"$major.$minor.$patch")(_ + "-" + _)
  override def compare(that: SemVersion): Int = {
    that match
      case SemVersion(`major`, `minor`, `patch`, milestone) =>
        def parseMilestone(v: Option[String]): Int = v.fold(0){
          _.filter(_.isDigit).toIntOption.getOrElse(Int.MaxValue)
        }
        parseMilestone(this.milestone).compareTo(parseMilestone(milestone))
      case SemVersion(`major`, `minor`, patch, _) =>  this.patch.compareTo(patch)
      case SemVersion(`major`, minor, _, _) =>  this.minor.compareTo(minor)
      case SemVersion(major, _, _, _) =>  this.major.compareTo(major)
  }
}
object SemVersion {
  def unsafe(version: String): SemVersion = SemVersion.unapply(version).get
  def unapply(version: String): Option[SemVersion] = util.Try {
    // There are multiple projects that don't follow standarnd naming convention, especially in snpashots
    // becouse of that it needs to be more flexible, e.g to handle: x.y-z-<hash>, x.y, x.y-milestone
    val parts = version.split('.').flatMap(_.split('-')).filter(_.nonEmpty)
    val versionNums = parts.take(3).takeWhile(_.forall(_.isDigit))
    def versionPart(idx: Int) =
      versionNums.lift(idx).flatMap(_.toIntOption).getOrElse(0)
    val milestone = Some(parts.drop(versionNums.size))
      .filter(_.nonEmpty)
      .map(_.mkString("-"))
    SemVersion(
      major = versionPart(0),
      minor = versionPart(1),
      patch = versionPart(2),
      milestone = milestone
    )
  }.toOption
}
