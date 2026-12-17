package triage

import java.time.Instant
import scala.concurrent.duration.*
import scala.util.control.NonFatal

import dashboard.core.CreateSessionRequest

/** Local triage worker of the Scala 3 Open Community Build.
  *
  * All coding work runs through local agent CLIs (claude / codex / cursor / orca); GitHub writes go through the
  * operator's `gh` and only for drafts approved in the dashboard.
  */
object Main:

  private val usage =
    """Usage: scala-cli run triage-agent -- <command>
      |
      |  worker [--max-cases N] [--case ID]... [--project ORG/REPO]...
      |                                Process leased cases until none are left; --case / --project process only
      |                                those cases (--project: in the newest session that contains the project)
      |  daemon [--interval-minutes M] Loop: create sessions, sync the issue index, process cases, publish, track fixes
      |  sessions auto                 Create sessions for finished scheduled builds
      |  sessions create <target> [base]
      |                                Create a session for a build id (base resolved automatically when omitted)
      |  publish [--dry-run]           Publish drafts approved in the dashboard (issues with gists, pull requests)
      |  track                         Update fixed / resolved / won't-fix / duplicate status of tracked cases
      |  index sync                    Synchronize the local scala/scala3 issue index
      |  index search <text>           Query the local issue index
      |  config                        Print the effective configuration
      |
      |Configuration: ~/.config/opencb-triage/triage.conf (or TRIAGE_CONFIG), token in TRIAGE_TOKEN.
      |""".stripMargin

  def main(args: Array[String]): Unit =
    val config = TriageConfig.load()
    lazy val dashboard = DashboardClient(config)
    lazy val github = GitHub(config)
    lazy val index = IssueIndex(config.cache / "scala3-issues.db")
    lazy val builds = LocalBuilds(config)
    lazy val pipeline = Pipeline(config, dashboard, AgentRunner(config), github, builds, index)
    lazy val worker = Worker(config, dashboard, pipeline)
    lazy val publisher = Publisher(config, dashboard, github)
    lazy val tracker = FixTracker(dashboard, github)
    lazy val sessions = Sessions(config, dashboard, github)

    def option(name: String): Option[String] =
      args.sliding(2).collectFirst { case Array(`name`, value) => value }

    def options(name: String): List[String] =
      args.sliding(2).collect { case Array(`name`, value) => value }.toList

    /** Case ids from --case, and from --project resolved in the newest session containing the project */
    def targetCases(): List[Long] =
      val byProject = options("--project").flatMap: project =>
        dashboard
          .listSessions()
          .iterator
          .map(s => dashboard.getSession(s.session.id))
          .flatMap(_.cases.find(_.projectName == project))
          .nextOption()
          .map(_.id)
          .orElse:
            scribe.warn(s"No triage case for $project")
            None
      options("--case").map(_.toLong) ++ byProject

    def syncIndex(): Unit =
      val now = Instant.now().toString
      val count = index.upsert(github.issuesSince(config.compilerRepo, index.lastSync), now)
      scribe.info(s"Issue index: $count issues updated, ${index.size} total")

    def safely(step: String)(body: => Unit): Unit =
      try body
      catch case NonFatal(e) => scribe.error(s"$step failed: ${e.getMessage}")

    args.toList match
      case "worker" :: _ =>
        val processed = worker.drain(option("--max-cases").map(_.toInt), targetCases())
        scribe.info(s"Processed $processed case(s)")

      case "daemon" :: _ =>
        val interval = option("--interval-minutes").map(_.toInt).getOrElse(30).minutes
        while true do
          safely("Session creation")(sessions.createForScheduledBuilds())
          safely("Issue index sync")(syncIndex())
          safely("Worker")(worker.drain(None))
          if config.publishInDaemon then safely("Publishing")(publisher.publishApproved(dryRun = false))
          safely("Fix tracking")(tracker.sync())
          scribe.info(s"Sleeping for $interval")
          Thread.sleep(interval.toMillis)

      case "sessions" :: "auto" :: _ =>
        sessions.createForScheduledBuilds().foreach(s => println(s"#${s.session.id} ${s.session.targetBuildId} (${s.totalCases} cases)"))

      case "sessions" :: "create" :: target :: rest =>
        val summary = dashboard.createSession(CreateSessionRequest(target, rest.headOption))
        println(s"#${summary.session.id} ${summary.session.targetBuildId} vs ${summary.session.baseBuildId} (${summary.totalCases} cases)")

      case "publish" :: rest =>
        val count = publisher.publishApproved(dryRun = rest.contains("--dry-run"))
        scribe.info(s"Published $count draft(s)")

      case "track" :: _ =>
        scribe.info(s"Updated ${tracker.sync()} case(s)")

      case "index" :: "sync" :: _ => syncIndex()

      case "index" :: "search" :: words if words.nonEmpty =>
        index.search(words.mkString(" ")).foreach(i => println(s"${i.url} [${i.state}] ${i.title}"))

      case "config" :: _ =>
        println(config.copy(token = if config.token.isEmpty then "<missing>" else "<set>"))

      case _ =>
        println(usage)
        sys.exit(1)
