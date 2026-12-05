import scala.util.CommandLineParser.FromString
import scala.util.Try

import scala.concurrent.*
import scala.concurrent.duration.*
import scala.collection.mutable
import scala.collection.SortedMap
import os.CommandResult
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

class ConfigFiles(path: os.Path) {
  val projectsConfig: os.Path = path / "projects-config.conf"
  val filteredProjects: os.Path = path / "filtered-projects.txt"
  val replacedProjects: os.Path = path / "replaced-projects.txt"
  val customProjects: os.Path = path / "custom-projects.txt"
  val requiredConfigs: os.Path = path / "require"
}

object CoordinatorRuntime:
  private val AvailableProcessors = Runtime.getRuntime().availableProcessors()
  opaque type Permit = Semaphore

  val gitLsRemoteTimeoutSeconds: Int = 30
  val gitCloneTimeout: FiniteDuration = 10.minutes
  val gitFetchTimeout: FiniteDuration = 3.minutes
  val gitCheckoutTimeout: FiniteDuration = 5.minutes

  /** Match [[gitClone]] permit capacity — avoids hundreds of tasks blocked on the semaphore. */
  val gitCloneParallelism: Int = cpuBoundParallelism(min = 4, max = 8)

  private def permit(parallelism: Int): Permit = new Semaphore(parallelism)

  /** Network-bound work: allow ~2× vCPU in flight (e.g. GHA ubuntu-22.04 is 2–4 cores). */
  private def ioBoundParallelism(min: Int, max: Int): Int =
    (AvailableProcessors * 2).min(max).max(min)

  /** Heavier local git work: stay near core count. */
  private def cpuBoundParallelism(min: Int, max: Int): Int =
    AvailableProcessors.min(max).max(min)

  val gitClone: Permit = permit(gitCloneParallelism)
  val gitLsRemote: Permit = permit(ioBoundParallelism(min = 4, max = 16))
  val mavenInfo: Permit = permit(ioBoundParallelism(min = 4, max = 4))
  val scaladexApi: Permit = permit(ioBoundParallelism(min = 1, max = 1))

  def withPermit[T](permit: Permit)(op: => T): T =
    blocking(permit.acquire())
    try op
    finally permit.release()

  def describeFailure(ex: Throwable): String =
    ex match
      case ex: org.jsoup.HttpStatusException =>
        s"HTTP ${ex.getStatusCode} ${ex.getUrl()}"
      case ex: sttp.client4.SttpClientException =>
        s"${ex.getClass.getSimpleName}${Option(ex.getMessage).fold("")(msg => s": $msg")}${Option(ex.cause).fold("")(
            cause => s" (cause: ${describeFailure(cause)})"
          )}"
      case ex =>
        s"${ex.getClass.getSimpleName}: ${ex.getMessage}"

val ForReproducer = sys.props.contains("opencb.coordinator.reproducer-mode")

@main def storeDependenciesBasedBuildPlan(
    scalaBinaryVersion: String,
    minStarsCount: Int,
    maxProjectsInConfig: Int,
    maxProjectsInBuildPlan: Int,
    requiredProjects: Seq[Project],
    configsPath: os.Path,
    varargs: String*
) = {
  val releaseCutOffDate = varargs.collectFirst { case s"--release-cutoff=${date}" =>
    Try(LocalDate.parse(date)).fold[Option[LocalDate]](
      ex =>
        System.err.println(
          s"Failed to parse cutoff date: `$date` - ${ex.getMessage()}"
        )
        None
      ,
      parsed =>
        println(s"Would apply release cutoff date: $parsed")
        Some(parsed)
    )
  }.flatten
  given confFiles: ConfigFiles = ConfigFiles(configsPath)
  val cacheOptions = CoordinatorCacheOptions.parse(varargs)
  val executor = Executors.newVirtualThreadPerTaskExecutor()
  val customProjects =
    readNormalized(confFiles.customProjects).map(Project.load)
  given ExecutionContext = ExecutionContext.fromExecutor(executor)

  CoordinatorProgress.start(15.seconds)
  CoordinatorProgress.setPhase("dependency-graph")
  val task = for {
    dependencyGraph <- loadDepenenecyGraph(
      scalaBinaryVersion,
      minStarsCount = minStarsCount,
      maxProjectsCount = Option(maxProjectsInConfig).filter(_ >= 0),
      requiredProjects = requiredProjects,
      customProjects = customProjects,
      filterPatterns = loadFilters,
      releaseCutOffDate = releaseCutOffDate,
      offlineScaladex = cacheOptions.offlineScaladex,
      buildConfigSeedPath = cacheOptions.seedBuildConfigPath
    )
    _ = ensureScaladexCoverage(dependencyGraph)
    _ = println(
      s"Loaded dependency graph: ${dependencyGraph.projects.size} projects"
    )
    _ = CoordinatorProgress.setPhase("build-plan")
    fullBuildPlan <- makeDependenciesBasedBuildPlan(
      dependencyGraph,
      releaseCutOffDate,
      cacheOptions
    )
    _ = println("Generated build plan")
    _ = CoordinatorProgress.setPhase("writing-outputs")
  } yield {
    // Build config
    if !ForReproducer then {
      val configMap =
        SortedMap.from(fullBuildPlan.map(p => p.project.coordinates -> p))
      os.write.over(
        workflowsDir / "buildConfig.json",
        toJson(configMap, pretty = true),
        createFolders = true
      )
      println("CI build config saved")
    }
    if !ForReproducer then writeWaitlist(scalaBinaryVersion, minStarsCount, dependencyGraph)
    // Build plan
    val buildPlanProjectsLimit = Option(maxProjectsInBuildPlan).filter(_ >= 1)
    val splitPlans = buildPlanProjectsLimit
      .fold(SplittedBuildPlan(fullBuildPlan) :: Nil)(
        splitBuildPlan(fullBuildPlan, _)
      )
    if !ForReproducer then
      // Drop plans left over from a run that produced more of them.
      val produced = splitPlans.map(p => s"buildPlan-${('A' + p.index).toChar}.yaml").toSet
      os.list(workflowsDir)
        .filter(f => f.last.matches("""buildPlan-[A-Z]\.yaml""") && !produced(f.last))
        .foreach(os.remove)
    splitPlans
      .foreach { case SplittedBuildPlan(buildPlan, index) =>
        val buildPlanId: String = ('A' + index).toChar.toString

        val staged = splitIntoStages(buildPlan)
        val meta = BuildMeta(
          minStarsCount = minStarsCount,
          maxProjectsCount = buildPlanProjectsLimit.getOrElse(-1),
          totalProjects = buildPlan.size
        )

        println(s"Projects in build plan $buildPlanId: " + buildPlan.size)
        if ForReproducer
        then {
          os.write.over(
            os.pwd / "data" / "buildPlan.json",
            toJson(staged),
            createFolders = true
          )
          println("Build plan saved")
        } else {
          os.write.over(
            workflowsDir / s"buildPlan-${buildPlanId}.yaml",
            createGithubActionJob(staged, meta)
          )
          println("CI build plan updated")
        }
      }
  }
  try Await.result(task, Duration.Inf)
  catch {
    case ex: Throwable =>
      ex.printStackTrace()
      sys.error(s"Uncought exception: $ex")
  } finally {
    CoordinatorProgress.stop()
    executor.shutdownNow()
    executor.awaitTermination(10, SECONDS)
  }
}

/** Lists projects past the `maxProjectsInConfig` cut-off: known to Scaladex, but not tested and
  * not in buildConfig.json. Projects above the cut-off that are missing from the graph were
  * excluded by filters, not waitlisted.
  */
def writeWaitlist(scalaBinaryVersion: String, minStarsCount: Int, graph: DependencyGraph): Unit =
  given Scaladex = Scaladex()
  val included = graph.projects.map(_.p.coordinates).toSet
  val candidates = cachedSingle("projects.csv")(loadProjects(scalaBinaryVersion))
    .takeWhile(_.stars >= minStarsCount)
  val cutOff = candidates.lastIndexWhere(p => included(p.coordinates))
  val waitlist = candidates
    .drop(cutOff + 1)
    .filterNot(p => included(p.coordinates))
    .sortBy(p => (-p.stars, p.coordinates))
  os.write.over(
    workflowsDir / "buildWaitlist.txt",
    s"# Projects not tested: outside the top ${included.size} by stars (org/repo stars)\n" +
      waitlist.map(p => s"${p.coordinates} ${p.stars}\n").mkString
  )
  println(s"Waitlisted projects: ${waitlist.size}")

case class SplittedBuildPlan(projects: Array[ProjectBuildDef], index: Int = 0)
def splitBuildPlan(
    buildPlan: Array[ProjectBuildDef],
    limit: Int
): List[SplittedBuildPlan] = {
  // Sort ascending by ammount of starts, required projects have highest priority
  buildPlan
    .sortBy {
      _.project match {
        case p: StarredProject => -p.stars
        case _                 => Int.MinValue
      }
    }
    .grouped(limit)
    .zipWithIndex
    .map(SplittedBuildPlan.apply)
    .toList
}

val TagRef = """.+refs\/tags\/(.+)""".r

/** A tag names this release, not a longer version that merely contains it.
  *
  * `v1.3.0-M1` must not satisfy version `1.3.0`: that checkout does not contain the `1.3.0` modules.
  * `v1.3.0`, `v.1.3.0`, and `SPECS2-5.9.1` still match. A trailing prerelease (`-M1`, `-RC2`) does not.
  */
def tagDenotesVersion(tag: String, version: String): Boolean =
  val name = tag.stripSuffix("^{}")
  def atBoundary(i: Int): Boolean =
    val beforeOk = i == 0 || (name(i - 1) match
      case 'v' | 'V' => i == 1 || !name(i - 2).isLetterOrDigit
      case c         => !c.isLetterOrDigit
    )
    val after = name.drop(i + version.length)
    val afterOk = after.isEmpty || (!after.head.isLetterOrDigit && !isPrereleaseContinuation(after))
    beforeOk && afterOk

  def occurrences(from: Int): LazyList[Int] =
    name.indexOf(version, from) match
      case i if i >= 0 => i #:: occurrences(i + 1)
      case _           => LazyList.empty

  version.nonEmpty && !name.toLowerCase.contains("mistake") && occurrences(0).exists(atBoundary)

private val PrereleaseMarkers =
  Seq("m", "rc", "cr", "alpha", "beta", "snapshot", "preview", "pre", "milestone")

private def isPrereleaseContinuation(after: String): Boolean =
  val rest = after.dropWhile(c => c == '-' || c == '.' || c == '_')
  val head = rest.takeWhile(_.isLetter).toLowerCase
  PrereleaseMarkers.contains(head)

private def tagRank(tag: String, version: String): (exact: Int, length: Int, tag: String) =
  val body = tag match
    case s"v.$rest" => rest
    case s"v$rest" if rest.nonEmpty && rest.head.isDigit => rest
    case s"V$rest" if rest.nonEmpty && rest.head.isDigit => rest
    case other      => other
  val exact = if body == version || tag == version then 0 else 1
  (exact = exact, length = tag.length, tag = tag)

private val remoteTagsCache = scala.collection.concurrent.TrieMap.empty[String, Option[Seq[String]]]

def findTag(repoUrl: String, version: String): Option[String] =
  remoteTagsCache
    .getOrElseUpdate(repoUrl, listRemoteTags(repoUrl))
    .flatMap { tags =>
      tags
        .filter(tag => tag.contains(version) && tagDenotesVersion(tag, version))
        .minByOption(tagRank(_, version))
    }

private def listRemoteTags(repoUrl: String): Option[Seq[String]] = {
  val timeout = CoordinatorRuntime.gitLsRemoteTimeoutSeconds.seconds

  def retryWithBackoff(
      retries: Int,
      backoffSeconds: Int,
      message: String
  ): Option[CommandResult] =
    if retries <= 0
    then
      Console.err.println(message)
      None
    else
      Console.err.println(s"$message, retry with backoff ${backoffSeconds}s")
      Thread.sleep(backoffSeconds * 1000L)
      retryConnect(retries - 1, (backoffSeconds * 2) min 60)

  def retryConnect(
      retries: Int,
      backoffSeconds: Int = 1
  ): Option[CommandResult] =
    try
      val proc =
        CoordinatorRuntime.withPermit(CoordinatorRuntime.gitLsRemote) {
          os.proc("git", "ls-remote", "--tags", repoUrl)
            .call(
              check = false,
              mergeErrIntoOut = true,
              timeout = timeout.toMillis
            )
        }
      if proc.exitCode == 0 then Some(proc)
      else if proc.err
          .lines()
          .exists(_.contains("Could not resolve host: github.com"))
      then
        retryWithBackoff(
          retries,
          backoffSeconds,
          s"Github unavailable while listing tags of $repoUrl"
        )
      else
        Console.err.println(s"Failed to list tags of $repoUrl: ")
        proc.err.lines().foreach(Console.err.println)
        Some(proc)
    catch
      case _: java.util.concurrent.TimeoutException =>
        retryWithBackoff(
          retries,
          backoffSeconds,
          s"Timed out after $timeout while listing tags of $repoUrl"
        )

  retryConnect(10)
    .filter(_.exitCode == 0)
    .map { lsRemote =>
      lsRemote.out
        .lines()
        .collect { case TagRef(tag) => tag.stripSuffix("^{}") }
        .distinct
    }
}

object WithExtractedScala3Suffix {
  def unapply(s: String): Option[(String, String)] = {
    val parts = s.split("_")
    if (parts.length > 1 && parts.last.startsWith("3")) {
      Some(parts.init.mkString("_"), parts.last)
    } else {
      None
    }
  }
}

def hasScala3Suffix(s: String) = s match {
  case WithExtractedScala3Suffix(_, _) => true
  case _                               => false
}

// Needed as long as some projects use scala version prior to 3.0.0
def replaceScalaBinaryVersion(s: String) = s match {
  case WithExtractedScala3Suffix(prefix, _) => prefix + "_3"
}

def stripScala3Suffix(s: String) = s match {
  case WithExtractedScala3Suffix(prefix, _) => prefix
}

object DottyProject extends StarredProject("scala", "scala3")(0)
def buildPlanCommons(depGraph: DependencyGraph) =
  val data = depGraph.projects
  val topLevelData = data

  val fullInfo = data.map(l => l.p -> l).toMap

  // TODO we assume that targets does not change between version, and this may not be true...
  val depsMap: Map[TargetId, ProjectVersion] =
    data
      .flatMap(lp => lp.targets.map(t => t.id -> ProjectVersion(lp.p, lp.v)))
      .toMap

  def flattenScalaDeps(p: LoadedProject): Seq[ProjectVersion] =
    p.targets
      .flatMap(_.deps.filter(dep => hasScala3Suffix(dep.id.name)))
      .distinct
      .flatMap(d => depsMap.get(d.id).map(_.copy(v = d.version)))

  val projectsDeps: Map[ProjectVersion, Seq[ProjectVersion]] =
    topLevelData
      .map(lp => ProjectVersion(lp.p, lp.v) -> flattenScalaDeps(lp))
      .toMap

  (topLevelData, fullInfo, projectsDeps)

def makeDependenciesBasedBuildPlan(
    depGraph: DependencyGraph,
    cutOffDate: Option[LocalDate],
    cacheOptions: CoordinatorCacheOptions = CoordinatorCacheOptions()
)(using confFiles: ConfigFiles): AsyncResponse[Array[ProjectBuildDef]] =
  val (_, fullInfo, projectsDeps) = buildPlanCommons(depGraph)
  val cacheStats = ProjectBuildDefCacheStats()
  val buildConfigSeed = BuildConfigSeedIndex(cacheOptions.seedBuildConfigPath)
  val configDiscovery =
    ProjectConfigDiscovery(
      confFiles.projectsConfig.toIO,
      confFiles.requiredConfigs,
      buildConfigSeed
    )

  val replacementPattern = raw"(\S+)/(\S+) (\S+)/(\S+) ?(\S+)?".r
  val replacements =
    if !os.exists(confFiles.replacedProjects) || os.isDir(
        confFiles.replacedProjects
      )
    then Map.empty
    else
      readNormalized(confFiles.replacedProjects).map { case replacementPattern(org1, name1, org2, name2, branch) =>
        (org1, name1) -> ((org2, name2), Option(branch))
      }.toMap

  def projectRepoUrl(project: Project) =
    val originalCoords = (project.organization, project.repository)
    val (org, name) =
      replacements.get(originalCoords).map(_._1).getOrElse(originalCoords)
    s"https://github.com/${org}/${name}.git"

  def getRevision(project: Project) =
    val originalCoords = (project.organization, project.repository)
    replacements
      .get(originalCoords)
      .map(_._2)
      .flatten
      .map(Git.Revision.Tag(_))

  val projects = projectsDeps.keys.map(_.p).toList

  def findCutOffCommit(
      project: Project,
      repoUrl: String,
      cutOffDate: Option[LocalDate]
  ): Option[String] =
    for
      cutOffDate <- cutOffDate
      repoDir <- Git.checkout(
        repoUrl,
        project.repository,
        revision = None,
        depth = Some(1),
        checkoutWorktree = false
      )
      _ = Git.unshallowSinceDottyRelease(repoDir)
      lastCommit <- os
        .proc(
          "git",
          "--no-pager",
          "log",
          s"--before=${cutOffDate.format(DateTimeFormatter.ISO_DATE)}",
          "--pretty=format:%H",
          "--max-count=1"
        )
        .call(
          cwd = repoDir,
          check = false,
          mergeErrIntoOut = true,
          timeout = 5.minutes.toMillis
        )
        .out
        .lines()
        .headOption
      _ = Git.bestEffortRemoveAll(repoDir)
    yield lastCommit.trim()

  def traverseLimited[A, B](items: List[A], parallelism: Int)(
      f: A => Future[B]
  )(using ExecutionContext): Future[List[B]] =
    traverseBounded(items.iterator, parallelism)((item, _) => f(item)).map(_.toList)

  val projectBuildParallelism = CoordinatorRuntime.gitCloneParallelism

  traverseLimited(projectsDeps.toList, projectBuildParallelism) { (project, deps) =>
    Future {
      val fingerprint =
        ProjectBuildDefCache.computeFingerprint(project.p, confFiles, configDiscovery)

      def resolveRevisionForUrl(repoUrl: String): Option[Git.Revision] =
        getRevision(project.p)
          .orElse(
            findTag(repoUrl, project.v)
              .tapEach(v =>
                println(
                  s"Would use tag: $v for ${project.p.coordinates} @ ${project.v}"
                )
              )
              .headOption
              .map(Git.Revision.Tag(_))
          )
          .orElse(
            findCutOffCommit(project.p, repoUrl, cutOffDate)
              .tapEach(v =>
                println(
                  s"Would use commit: $v for ${project.p.coordinates} @ ${project.v}"
                )
              )
              .headOption
              .map(Git.Revision.Commit(_))
          )

      val (repoUrl, revisionStr, config) =
        ProjectBuildDefCache.resolveStableFields(
          project = project,
          fingerprint = fingerprint,
          repoUrlForProject = projectRepoUrl,
          configuredRevision = getRevision(project.p),
          resolveRevision = resolveRevisionForUrl,
          configDiscovery = configDiscovery.apply,
          options = cacheOptions,
          buildConfigSeed = buildConfigSeed,
          stats = cacheStats
        )

      val self = project.p
      val dependencies = deps
        .map(_.p)
        .filter {
          case DottyProject => false
          case `self`       => false
          case dep          => projects.contains(dep)
        }
        .distinct
      val publishedScalaVersion = fullInfo(project.p).targets
        .flatMap(_.deps)
        .collect { case Dep(TargetId("org.scala-lang", "scala3-library_3"), version) =>
          SemVersion.unapply(version)
        }
        .flatten
        .maxOption
      ProjectBuildDef(
        project = project.p,
        dependencies = dependencies.toArray,
        repoUrl = repoUrl,
        revision = revisionStr,
        version = project.v,
        publishedScalaVersion = publishedScalaVersion.map(_.show),
        targets = fullInfo(project.p).targets
          .map {
            case t @ Target.BuildAll => t.id.asMvnStr
            case t                   => stripScala3Suffix(t.id.asMvnStr)
          }
          .sorted
          .mkString(" "),
        // Discovery returns Some(empty) for an all-default config, so the cache can tell it from
        // a failed discovery (None). buildConfig.json leaves such configs out.
        config = config.filter(_ != ProjectBuildConfig.empty)
      )
    }
  }
    .map: results =>
      cacheStats.report()
      results.filter(_.project != DottyProject).toArray

private def loadFilters(using confFiles: ConfigFiles): Seq[String] =
  readNormalized(
    confFiles.filteredProjects
  )

def readNormalized(path: os.Path): Seq[String] =
  if !os.exists(path)
  then
    System.err.println(s"Not found file: $path")
    Nil
  else if os.isDir(path) then
    System.err.println(s"Unable to read directory: $path")
    Nil
  else
    os.read
      .lines(path)
      .map(_.trim())
      .filterNot(_.startsWith("#"))
      .filter(_.nonEmpty)
      .toSeq

type StagedBuildPlan = List[List[ProjectBuildDef]]
def splitIntoStages(projects: Array[ProjectBuildDef]): StagedBuildPlan = {
  // GitHub Actions limits to 255 elements in matrix
  val MaxStageSize = 255
  projects.toList
    .sortBy(_.project)
    .grouped(MaxStageSize)
    .toList
}

private given FromString[os.Path] = { str =>
  val nio = java.nio.file.Paths.get(str)
  os.Path(nio.toAbsolutePath())
}
private given FromString[Seq[Project]] = str =>
  str
    .split(",")
    .toSeq
    .filter(_.nonEmpty)
    .map(Project.load)

lazy val workflowsDir: os.Path = {
  val githubDir = os.rel / ".github"
  def loop(cwd: os.Path): os.Path = {
    val path = cwd / githubDir
    if os.exists(path) then path
    else loop(cwd / os.up)
  }
  loop(os.pwd) / "workflows"
}

case class BuildMeta(
    minStarsCount: Int,
    maxProjectsCount: Int,
    totalProjects: Int
)
def createGithubActionJob(
    plan: List[List[ProjectBuildDef]],
    meta: BuildMeta
): String = {
  class Printer() {
    private val buffer = mutable.StringBuilder()
    private var indentation = 0
    private def indent: String = "  " * indentation

    def println(line: String) =
      buffer.append(s"${indent}${line}${System.lineSeparator()}")
    def indented(block: => Unit) = {
      indentation += 1
      try block
      finally indentation -= 1
    }
    def mkString = buffer.mkString
  }
  type StageName = String
  def stageId(idx: Int): StageName = s"stage-$idx"
  val setupId = "setup-build"
  val setupOutputs = s"needs.$setupId.outputs"
  val printer = new Printer()
  import printer._
  println(s"""
    |# projects total:     ${meta.totalProjects}
    |# min stars count:    ${meta.minStarsCount}
    |# max projects count: ${meta.maxProjectsCount}
    |
    |name: "Execute Open Community Build plan"
    |on:
    |  workflow_call:
    |    inputs:
    |      published-scala-version:
    |        type: string
    |        description: 'Published Scala version to use, if empty new version of compiler would be build with default name based on the selected repository'
    |      repository-url:
    |        type: string
    |        description: "GitHub repository URL for compiler to build, ignored when published-scala-version is defined"
    |        default: "scala/scala3"
    |      repository-branch:
    |        type: string
    |        description: "GitHub repository branch for compiler to build, ignored when published-scala-version is defined"
    |        default: "main"
    |      extra-scalac-options:
    |        type: string
    |        description: "List of scalacOptions which should be used when building projects. Multiple entires should be seperated by a single comma character `,`"
    |        default: ""
    |      disabled-scalac-options:
    |        type: string
    |        description: "List of scalacOptions which should be filtered out when building projects."
    |        default: ""
    |      extra-library-dependencies:
    |        type: string
    |        description: "List of library dependencies which should be injected when building projects, in format org:artifact:version, or org::artifact:version for Scala cross version. Multiple entires should be seperated by a single semicolon character `;`. (Best effort)"
    |        default: ""
    |      execute-tests:
    |        type: boolean
    |        description: "Should the workflow execute tests of the build projects (compile only by default)"
    |        default: false
    |      custom-build-id:
    |        type: string
    |        description: "Custom buildId to use instead of autogenerated github job id"
    |        default: ""
    |    outputs:
    |      used-scala-version:
    |        description: "Version of Scala used to run the build"
    |        value: $${{ jobs.setup-build.outputs.scala-version }}
    |    secrets:
    |      OPENCB_ELASTIC_USER:
    |        required: true
    |      OPENCB_ELASTIC_PSWD:
    |        required: true
    |      GHCR_TOKEN:
    |        required: true
    |      OPENCB_AKKA_REPO_TOKEN:
    |        required: true
    |
    |jobs:
    |  $setupId:
    |    runs-on: ubuntu-22.04
    |    continue-on-error: false
    |    outputs:
    |      scala-version:  $${{ steps.setup.outputs.scala-version }}
    |      maven-repo-url: $${{ steps.setup.outputs.maven-repo-url }}
    |    steps:
    |      - name: "Git Checkout"
    |        uses: actions/checkout@v6
    |      - name: "Setup build"
    |        uses: ./.github/actions/setup-build
    |        id: setup
    |        with:
    |          scala-version: $${{ inputs.published-scala-version }}
    |          repository-url: $${{ inputs.repository-url }}
    |          repository-branch: $${{ inputs.repository-branch }}
    |""".stripMargin)
  plan.filter(_.nonEmpty).zipWithIndex.foreach { case (projects, idx) =>
    // stage 0 reserved for long running jobs, no other step depends on it
    indented {
      println(s"${stageId(idx)}:")
      indented {
        println("runs-on: ubuntu-22.04")
        println(s"needs: [ $setupId ]")
        println("continue-on-error: true")
        println("strategy:")
        indented {
          println("matrix:")
          indented {
            println("include:")
            for project <- projects
            do println(s"- name: \"${project.project.coordinates}\"")
          }
        }
        println("steps:")
        indented {
          println("- name: \"Git Checkout\"")
          println("  uses: actions/checkout@v6")
          println("- name: \"Build project\"")
          println("  uses: ./.github/actions/build-project")
          println("  with:")
          println("    project-name: ${{ matrix.name }}")
          println("    custom-build-id: ${{ inputs.custom-build-id }}")
          println("    extra-scalac-options: ${{ inputs.extra-scalac-options }}")
          println("    disabled-scalac-options: ${{ inputs.disabled-scalac-options }}")
          println("    extra-library-dependencies: ${{ inputs.extra-library-dependencies }}")
          println("    execute-tests: ${{ inputs.execute-tests }}")
          println(s"    scala-version: $${{ $setupOutputs.scala-version }}")
          println(s"    maven-repo-url: $${{ $setupOutputs.maven-repo-url }}")
          println("    elastic-user: ${{ secrets.OPENCB_ELASTIC_USER }}")
          println("    elastic-password: ${{ secrets.OPENCB_ELASTIC_PSWD }}")
          println("    container-registry-username: ${{ github.actor }}")
          println("    container-registry-token: ${{ secrets.GHCR_TOKEN }}")
          println("    akka-repository-token: ${{ secrets.OPENCB_AKKA_REPO_TOKEN }}")
        }
      }
    }
  }
  printer.mkString
}
