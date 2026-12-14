import java.nio.file._
import scala.concurrent.Future

trait CacheDriver[K, T]:
  def write(v: T): String
  def load(data: String, key: K): T
  def dest(k: K): Path

def cachedSingle[V](dest: String)(op: => V)(using CacheDriver[String, V]): V =
  cached((_: String) => op)(dest)

def cached[V, K](op: K => V)(using cacheDriver: CacheDriver[K, V]): K => V =
  (k: K) =>
    val dest = cacheDriver.dest(k)
    if Files.exists(dest) then cacheDriver.load(String(Files.readAllBytes(dest)), k)
    else
      val res = op(k)
      Files.createDirectories(dest.getParent)
      Files.write(dest, cacheDriver.write(res).getBytes)
      res

def cachedAsync[V, K](op: K => AsyncResponse[V])(using
    cacheDriver: CacheDriver[K, V]
): K => AsyncResponse[V] =
  (k: K) =>
    val dest = cacheDriver.dest(k)
    if Files.exists(dest) then Future { cacheDriver.load(String(Files.readAllBytes(dest)), k) }
    else
      op(k).map { res =>
        Files.createDirectories(dest.getParent)
        Files.write(dest, cacheDriver.write(res).getBytes)
        res
      }

val dataPath = Paths.get("data")

given CacheDriver[Project, ProjectModules] with
  def write(v: ProjectModules): String =
    // Entries without `groupId:` come from older caches.
    v.mvs
      .map { mv =>
        val modules = mv.modules.map(m => mv.groupIds.get(m).fold(m)(g => s"$g:$m"))
        (mv.version +: modules).mkString(",")
      }
      .mkString("\n")

  def load(data: String, key: Project): ProjectModules =
    val mvs = data.linesIterator.toSeq.map { l =>
      val v +: entries = l.split(",").toSeq: @unchecked
      val parsed = entries.map {
        case s"$groupId:$module" => (module, Some(groupId))
        case module              => (module, None)
      }
      ModuleInVersion(v, parsed.map(_._1), parsed.collect { case (m, Some(g)) => m -> g }.toMap)
    }
    ProjectModules(key, mvs)

  def dest(v: Project): Path =
    dataPath.resolve("projectModules").resolve(v.organization + "_" + v.repository + ".csv")

given CacheDriver[String, Seq[StarredProject]] with
  def write(v: Seq[StarredProject]): String =
    v.map(_.serialize).mkString("\n")

  def load(data: String, k: String): Seq[StarredProject] =
    data.linesIterator
      .map(Project.load)
      .collect { case sp: StarredProject => sp }
      .toSeq

  def dest(v: String): Path = dataPath.resolve(v)

/** Maven Central versions of one artifact (`groupId:artifactId`) of a project. */
case class MavenSnapshot(artifact: String, versions: Set[String])

given CacheDriver[Project, MavenSnapshot] with
  def write(v: MavenSnapshot): String = (v.artifact +: v.versions.toSeq.sorted).mkString("\n")

  def load(data: String, key: Project): MavenSnapshot =
    val artifact +: versions = data.linesIterator.toSeq: @unchecked
    MavenSnapshot(artifact, versions.toSet)

  def dest(v: Project): Path =
    dataPath.resolve("projectMavenVersions").resolve(v.organization + "_" + v.repository + ".txt")

object DepOps:
  def write(d: Dep) = Seq(d.id.org, d.id.name, d.version).mkString("%")
  def load(l: String): Dep =
    val d = l.split('%')
    Dep(TargetId(d(0), d(1)), d(2))

given CacheDriver[ModuleVersion, Target] with
  def write(v: Target): String =
    (Dep(v.id, "_") +: v.deps).map(DepOps.write).mkString("\n"): @unchecked

  def load(data: String, key: ModuleVersion): Target =
    val Dep(id, _) +: deps =
      data.linesIterator.toSeq.map(DepOps.load): @unchecked
    Target(id, deps)

  def dest(v: ModuleVersion): Path =
    val fn = Seq(v.p.organization, v.p.repository, v.name, v.version).mkString("", "_", ".csv")
    dataPath.resolve("targets").resolve(fn)
