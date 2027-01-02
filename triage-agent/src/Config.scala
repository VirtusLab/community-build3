package triage

import com.typesafe.config.{Config as HoconConfig, ConfigFactory}
import scala.jdk.CollectionConverters.*

/** Agent selection for one kind of task */
final case class AgentSpec(agent: String, model: String, timeoutMinutes: Int)

final case class TriageConfig(
    workerId: String,
    dashboardUrl: String,
    publicDashboardUrl: String,
    token: String,
    leaseSeconds: Int,
    communityBuild: os.Path,
    scala3: os.Path,
    workspace: os.Path,
    cache: os.Path,
    ciEnabled: Boolean,
    agentReadToken: Option[String],
    communityBuildRepo: String,
    communityBuildBaseBranch: String,
    compilerRepo: String,
    rerunWorkflow: String,
    verifyConfigWorkflow: String,
    bisectWorkflow: String,
    scheduledWorkflows: List[String],
    parallelCases: Int,
    localBuilds: Int,
    ciReruns: Int,
    localReruns: Int,
    reproAttempts: Int,
    localBuildTimeoutMinutes: Int,
    ciRunTimeoutMinutes: Int,
    bisectTimeoutMinutes: Int,
    reproCommandTimeoutMinutes: Int,
    quietPeriodMinutes: Int,
    lookbackDays: Int,
    publishInDaemon: Boolean,
    gistPublic: Boolean,
    agents: Map[String, AgentSpec],
    agentCommands: Map[String, List[String]],
    orcaFlow: Option[String]
):
  def agentFor(task: String): AgentSpec = agents.getOrElse(task, agents("default"))

  /** Maven repository hosting compiler versions built by the Open Community Build */
  def mavenRepoFor(scalaVersion: String): String =
    s"https://scala3.westeurope.cloudapp.azure.com/maven2/$scalaVersion/"

object TriageConfig:

  def userConfigFile: os.Path =
    sys.env.get("TRIAGE_CONFIG").map(os.Path(_, os.pwd)).getOrElse(os.home / ".config" / "opencb-triage" / "triage.conf")

  def load(): TriageConfig =
    val file = userConfigFile
    val user = if os.exists(file) then ConfigFactory.parseFile(file.toIO) else ConfigFactory.empty()
    fromHocon(user)

  def fromHocon(user: HoconConfig): TriageConfig =
    val root = user
      .withFallback(ConfigFactory.parseResources("reference.conf"))
      .withFallback(ConfigFactory.systemEnvironment())
      .resolve()
      .getConfig("triage")

    def path(key: String) = os.Path(root.getString(key), os.pwd)
    val agentsConfig = root.getConfig("agents")
    val agents = agentsConfig.root().keySet().asScala.toList.map: name =>
      val c = agentsConfig.getConfig(name)
      name -> AgentSpec(c.getString("agent"), c.getString("model"), c.getInt("timeout-minutes"))
    val commandsConfig = root.getConfig("agent-commands")
    val commands = commandsConfig.root().keySet().asScala.toList.map: name =>
      name -> commandsConfig.getStringList(name).asScala.toList

    TriageConfig(
      workerId = root.getString("worker-id"),
      dashboardUrl = root.getString("dashboard.url").stripSuffix("/"),
      publicDashboardUrl = root.getString("dashboard.public-url").stripSuffix("/"),
      token = root.getString("dashboard.token"),
      leaseSeconds = root.getInt("dashboard.lease-seconds"),
      communityBuild = path("paths.community-build"),
      scala3 = path("paths.scala3"),
      workspace = path("paths.workspace"),
      cache = path("paths.cache"),
      ciEnabled = root.getBoolean("ci.enabled"),
      agentReadToken = Some(root.getString("github.agent-read-token").trim).filter(_.nonEmpty),
      communityBuildRepo = root.getString("github.community-build-repo"),
      communityBuildBaseBranch = root.getString("github.community-build-base-branch"),
      compilerRepo = root.getString("github.compiler-repo"),
      rerunWorkflow = root.getString("github.rerun-workflow"),
      verifyConfigWorkflow = root.getString("github.verify-config-workflow"),
      bisectWorkflow = root.getString("github.bisect-workflow"),
      scheduledWorkflows = root.getStringList("github.scheduled-workflows").asScala.toList,
      parallelCases = root.getInt("limits.parallel-cases"),
      localBuilds = root.getInt("limits.local-builds"),
      ciReruns = root.getInt("limits.ci-reruns"),
      localReruns = root.getInt("limits.local-reruns"),
      reproAttempts = root.getInt("limits.repro-attempts"),
      localBuildTimeoutMinutes = root.getInt("limits.local-build-timeout-minutes"),
      ciRunTimeoutMinutes = root.getInt("limits.ci-run-timeout-minutes"),
      bisectTimeoutMinutes = root.getInt("limits.bisect-timeout-minutes"),
      reproCommandTimeoutMinutes = root.getInt("limits.repro-command-timeout-minutes"),
      quietPeriodMinutes = root.getInt("sessions.quiet-period-minutes"),
      lookbackDays = root.getInt("sessions.lookback-days"),
      publishInDaemon = root.getBoolean("publish.in-daemon"),
      gistPublic = root.getBoolean("publish.gist-public"),
      agents = agents.toMap,
      agentCommands = commands.toMap,
      orcaFlow = Some(root.getString("orca-flow")).filter(_.nonEmpty)
    )
