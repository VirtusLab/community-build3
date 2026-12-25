package triage

import java.util.concurrent.Semaphore
import scala.concurrent.duration.*

/** Outcome of a local project build (`scripts/run-in-container.sh`) */
final case class LocalBuild(
    scalaVersion: String,
    status: String, // content of build-status.txt: success / failure / ...
    summary: String,
    logs: String,
    checkout: os.Path, // community-build worktree; the project sources are under `repo/`
    timedOut: Boolean
):
  def succeeded: Boolean = status.trim == "success"
  def projectSources: os.Path = checkout / "repo"

/** Local builds of community-build projects in the CI builder container.
  *
  * Each build runs in its own detached git worktree of the community-build checkout, since the scripts clone the
  * project into `repo/` and write results into the checkout root. A semaphore bounds concurrent Docker builds.
  */
final class LocalBuilds(config: TriageConfig):

  private val permits = Semaphore(config.localBuilds, true)

  /** Containers must reach the Maven repositories, otherwise every local build fails for reasons unrelated to the case */
  private lazy val containerNetwork: Either[String, Unit] =
    val repo = "ghcr.io/virtuslab/scala-community-build-project-builder"
    val arm = System.getProperty("os.arch").contains("aarch64")
    // Same choice as scripts/run-in-container.sh: native local image when built, published amd64 image otherwise
    val nativeLocal = arm && Proc.run(Seq("docker", "image", "inspect", s"$repo:jdk17-local", "--format", "{{.Architecture}}"), config.communityBuild).output.trim == "arm64"
    val image = if nativeLocal then s"$repo:jdk17-local" else s"$repo:jdk17-latest"
    val platform = if arm && !nativeLocal then Seq("--platform", "linux/amd64") else Nil
    val result = Proc.run(
      Seq("docker", "run", "--rm") ++ platform ++ Seq(image, "bash", "-c", "getent hosts repo1.maven.org"),
      cwd = config.communityBuild,
      timeout = 10.minutes
    )
    Either.cond(
      result.ok,
      (),
      s"Docker containers cannot resolve repo1.maven.org - fix the Docker network/DNS (e.g. restart Docker Desktop). ${Proc.tail(result.output, 3)}"
    )

  /** Create a worktree of the community build.
    *
    *   - `ref`: commit to check out, e.g. the one a CI build ran on, so scripts and the build plan match that build
    *   - `branch`: create a new branch from the base branch instead (configuration fixes)
    */
  def worktree(dir: os.Path, ref: String = "HEAD", branch: Option[String] = None): os.Path =
    if os.exists(dir) then removeWorktree(dir)
    os.makeDir.all(dir / os.up)
    branch match
      case None =>
        ensureCommit(ref)
        Proc.runOrThrow(Seq("git", "worktree", "add", "--detach", dir.toString, ref), config.communityBuild)
      case Some(name) =>
        Proc.run(Seq("git", "fetch", "origin", config.communityBuildBaseBranch), config.communityBuild)
        Proc.runOrThrow(
          Seq("git", "worktree", "add", "-B", name, dir.toString, s"origin/${config.communityBuildBaseBranch}"),
          config.communityBuild
        )
    if branch.isEmpty then overlayTooling(dir)
    dir

  /** Build tooling of the working copy (possibly uncommitted) replaces the committed one in a reproduction worktree.
    *
    * Build state of scala-cli / Bloop is not copied: it holds absolute host paths that are invalid inside the
    * builder container and would force re-resolving and recompiling the helper scripts on every build.
    */
  private def overlayTooling(dir: os.Path): Unit =
    for tooling <- LocalBuilds.Tooling if os.exists(config.communityBuild / tooling) do
      val source = config.communityBuild / tooling
      os.remove.all(dir / tooling)
      os.walk(source, skip = p => os.isDir(p) && LocalBuilds.BuildStateDirs.contains(p.last))
        .filter(os.isFile(_))
        .foreach(f => os.copy(f, dir / tooling / f.relativeTo(source), createFolders = true, copyAttributes = true))

  /** Make a commit available locally (CI builds may run on commits that were never fetched) */
  private def ensureCommit(ref: String): Unit =
    if ref != "HEAD" && !Proc.run(Seq("git", "cat-file", "-e", s"$ref^{commit}"), config.communityBuild).ok then
      Proc.runOrThrow(Seq("git", "fetch", "origin", ref), config.communityBuild, 10.minutes)

  /** Build plan (`buildConfig.json`) of a community-build commit, e.g. the one a CI build ran on */
  def buildConfigAt(commit: String, out: os.Path): Option[os.Path] =
    scala.util.Try(ensureCommit(commit)).toOption.flatMap: _ =>
      val result = Proc.run(Seq("git", "show", s"$commit:.github/workflows/buildConfig.json"), config.communityBuild)
      Option.when(result.ok):
        os.write.over(out, result.output, createFolders = true)
        out

  /** Regenerate the build plan entry of `project` in `checkout` with the coordinator (offline Scaladex data first) */
  def regenerateConfig(checkout: os.Path, project: String, logFile: os.Path): Boolean =
    val env = Proc.sanitizedEnv(config.workspace / ".empty-gh-config")
    val base = Seq("scala-cli", "run", "./coordinator", "--", "3", "1", "1", "1", project, "./coordinator/configs/")
    List(base :+ "--offline-scaladex", base).exists: cmd =>
      Proc.run(cmd, checkout, 30.minutes, env, Some(logFile))
      hasProjectConfig(checkout, project)

  /** Does the build plan of `checkout` contain a configuration for `project`? */
  def hasProjectConfig(checkout: os.Path, project: String): Boolean =
    LocalBuilds.hasProjectConfig(checkout / ".github" / "workflows" / "buildConfig.json", project)

  def removeWorktree(dir: os.Path): Unit =
    Proc.run(Seq("git", "worktree", "remove", "--force", dir.toString), config.communityBuild)
    // Containers run as root - files they created may need docker to delete; leave them if removal fails
    scala.util.Try(os.remove.all(dir))
    Proc.run(Seq("git", "worktree", "prune"), config.communityBuild)

  /** Build `project` with `scalaVersion` inside `checkout` (a worktree).
    *
    *   - `buildConfig`: build plan to use instead of the checkout's `.github/workflows/buildConfig.json`
    *   - `setup`: regenerate the project config with the coordinator first (ignored with `buildConfig`)
    */
  def build(
      project: String,
      scalaVersion: String,
      checkout: os.Path,
      executeTests: Boolean,
      setup: Boolean = false,
      buildConfig: Option[os.Path] = None
  ): LocalBuild =
    containerNetwork.left.foreach(err => throw SetupError(err))
    permits.acquire()
    try
      scribe.info(s"Local build of $project with $scalaVersion in $checkout")
      val env = Proc.sanitizedEnv(
        config.workspace / ".empty-gh-config",
        Map(
          "SKIP_BUILD_SETUP" -> (if setup then "0" else "1"),
          // Regenerating a single project's config must not depend on Scaladex availability
          "OFFLINE_SCALADEX" -> "1",
          "EXECUTE_TESTS" -> executeTests.toString,
          "OPENCB_CACHE_MOUNTS" -> "1"
        )
      )
      val result = Proc.run(
        Seq("scripts/run-in-container.sh") ++ buildConfig.toList.flatMap(f => List("--build-config", f.toString)) ++ Seq(project, scalaVersion),
        cwd = checkout,
        timeout = config.localBuildTimeoutMinutes.minutes,
        env = env,
        logFile = Some(checkout / os.up / s"run-in-container-$scalaVersion.log")
      )
      def read(name: String) = if os.exists(checkout / name) then os.read(checkout / name) else ""
      LocalBuild(
        scalaVersion = scalaVersion,
        status = read("build-status.txt").trim match
          case ""     => if result.ok then "success" else "failure"
          case status => status,
        summary = read("build-summary.txt"),
        logs = read("build-logs.txt") match
          case "" => result.output
          case l  => l,
        checkout = checkout,
        timedOut = result.timedOut
      )
    finally permits.release()

  /** Run a script reproducer (`repro.sh <scala-version>`): exit code 0 means the version is good */
  def reproScript(dir: os.Path, scalaVersion: String, logFile: os.Path): ProcResult =
    Proc.run(
      Seq("bash", "repro.sh", scalaVersion),
      cwd = dir,
      timeout = config.reproCommandTimeoutMinutes.minutes,
      env = Proc.sanitizedEnv(config.workspace / ".empty-gh-config", Map("OPENCB_MAVEN_REPO" -> config.mavenRepoFor(scalaVersion))),
      logFile = Some(logFile)
    )

  /** Compile / run / test a scala-cli reproducer with a given compiler version */
  def scalaCli(command: String, dir: os.Path, scalaVersion: String, logFile: os.Path): ProcResult =
    val sources = os.list(dir).filter(p => p.ext == "scala" || p.ext == "java").map(_.toString)
    Proc.run(
      Seq("scala-cli", "--power", command, "--server=false", "-S", scalaVersion, "--repository", config.mavenRepoFor(scalaVersion)) ++ sources,
      cwd = dir,
      timeout = config.reproCommandTimeoutMinutes.minutes,
      env = Proc.sanitizedEnv(config.workspace / ".empty-gh-config"),
      logFile = Some(logFile)
    )

object LocalBuilds:
  /** Paths with the scripts that run a build; the build plan and project configs are not part of it */
  val Tooling: List[os.SubPath] = List(os.sub / "scripts", os.sub / "project-builder", os.sub / ".github" / "actions")

  /** scala-cli / Bloop / Metals build state with host-specific absolute paths */
  val BuildStateDirs: Set[String] = Set(".scala-build", ".bsp", ".bloop", ".metals")

  private val SetupFailure = """Clonning null |repository 'null' does not exist|Project: --|Missing required env|ERROR: Required file not found""".r

  /** The build never got to the project (clone / configuration problems) */
  def setupFailed(logs: String): Boolean = SetupFailure.findFirstIn(logs).isDefined
  def hasProjectConfig(buildConfig: os.Path, project: String): Boolean =
    os.exists(buildConfig) &&
      io.circe.parser.parse(os.read(buildConfig)).toOption.exists: json =>
        json.hcursor.downField(project).downField("repoUrl").as[String].exists(url => url.nonEmpty && url != "null")
