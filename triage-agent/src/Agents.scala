package triage

import io.circe.{Decoder, Json}
import io.circe.parser.decode
import java.time.Instant
import scala.concurrent.duration.*

/** Outcome of a single agent task. `result` is the decoded `result.json` the agent was asked to write. */
final case class AgentRun[A](
    result: Either[String, A],
    spec: AgentSpec,
    startedAt: Instant,
    finishedAt: Instant,
    transcript: os.Path,
    reused: Boolean = false // result of a previous run with identical inputs, the agent was not called
)

/** A task handed to a coding agent: instructions live in TASK.md, the answer must be written to result.json.
  *
  * Agents never receive GitHub credentials; everything they produce is re-verified by the worker.
  */
final case class AgentTask(
    kind: String, // key of `triage.agents` - selects agent and model
    dir: os.Path, // working directory of the agent
    instructions: String,
    resultSchema: String, // example JSON describing the expected result
    skills: List[String] = Nil, // names of skills under .agents/skills to follow
    readOnlyDirs: List[os.Path] = Nil, // additional context the agent may read
    reuse: Boolean = false, // resume: return the result of a previous run when its inputs are identical
    cacheKey: String = "", // inputs not visible in the instructions (versions, index state, ...)
    cleanDir: Boolean = false // start from an empty working directory when the agent actually runs
)

final class AgentRunner(config: TriageConfig):

  private val skillsDir = config.communityBuild / ".agents" / "skills"

  /** Read-only GitHub token for agents, verified once; never the operator's own credentials */
  private lazy val readToken: Option[String] =
    config.agentReadToken.flatMap: token =>
      GitHub.verifyReadOnlyToken(token) match
        case Right(_) =>
          scribe.info("Agents get read-only GitHub access (triage.github.agent-read-token)")
          Some(token)
        case Left(err) =>
          scribe.error(s"Not giving the agent token to agents: $err")
          None

  def hasGitHubReadAccess: Boolean = readToken.isDefined

  private def agentEnv: Map[String, String] =
    Proc.sanitizedEnv(config.workspace / ".empty-gh-config", readToken.map("GH_TOKEN" -> _).toMap)

  def taskFile(task: AgentTask): String =
    val skills =
      if task.skills.isEmpty then ""
      else
        task.skills
          .map(s => s"- `${skillsDir / s / "SKILL.md"}`")
          .mkString("Follow these skills (read them first):\n", "\n", "\n\n")
    val context =
      if task.readOnlyDirs.isEmpty then ""
      else task.readOnlyDirs.map(d => s"- `$d`").mkString("Read-only context (do not modify):\n", "\n", "\n\n")
    s"""# Open Community Build triage task: ${task.kind}
       |
       |Working directory: `${task.dir}`
       |
       |$skills$context${task.instructions}
       |
       |## Result
       |
       |When done, write **only** a JSON document to `${task.dir / "result.json"}` matching this shape:
       |
       |```json
       |${task.resultSchema}
       |```
       |
       |Rules:
       |- ${if hasGitHubReadAccess then "You have read-only GitHub access through `gh` (search and read issues, PRs and code). Never try to create issues, PRs, gists, comments or pushes - the worker publishes after human approval." else "You have no GitHub credentials. Never create issues, PRs, gists or pushes - the worker publishes after human approval."}
       |- Your claims are re-verified by running the commands you report; report exact commands and versions.
       |- If you cannot complete the task, still write result.json and explain why in the free-text fields.
       |""".stripMargin

  /** Command line for the configured agent, with placeholders substituted */
  def commandFor(spec: AgentSpec, prompt: String, workdir: os.Path): Seq[String] =
    val template = config.agentCommands.getOrElse(spec.agent, throw IllegalArgumentException(s"Unknown agent: ${spec.agent}"))
    template.map(
      _.replace("{prompt}", prompt)
        .replace("{model}", spec.model)
        .replace("{workdir}", workdir.toString)
        .replace("{flow}", config.orcaFlow.getOrElse(""))
    )

  /** Fingerprint of what determines the result: the task's own instructions, schema, skills and context, the agent,
    * the model and hidden inputs. The generic rules of TASK.md are left out, so rewording them keeps checkpoints valid.
    */
  def fingerprint(task: AgentTask): String =
    val spec = config.agentFor(task.kind)
    sha256(
      List(task.kind, task.instructions, task.resultSchema, task.skills.mkString(","), task.readOnlyDirs.mkString(","), spec.agent, spec.model, task.cacheKey)
        .mkString("\u0000")
    )

  /** Fingerprint of the first resume implementation (whole TASK.md), still accepted for existing checkpoints */
  private def legacyFingerprint(task: AgentTask): String =
    val spec = config.agentFor(task.kind)
    sha256(s"${taskFile(task)}\u0000${spec.agent}\u0000${spec.model}\u0000${task.cacheKey}")

  private def sha256(content: String): String =
    java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .map("%02x".format(_))
      .mkString

  def run[A: Decoder](task: AgentTask): AgentRun[A] =
    val spec = config.agentFor(task.kind)
    val resultFile = task.dir / "result.json"
    val fingerprintFile = task.dir / ".triage-fingerprint"
    val transcript = task.dir / s"transcript-${spec.agent}.log"
    val expected = fingerprint(task)

    def decodeResult: Either[String, A] =
      decode[A](AgentRunner.extractJson(os.read(resultFile))).left.map(e => s"Invalid result.json: ${e.getMessage}")

    val stored = Option.when(os.exists(fingerprintFile))(os.read(fingerprintFile).trim)
    val sameInputs = stored.exists(f => f == expected || f == legacyFingerprint(task))
    if task.reuse && os.exists(resultFile) && !sameInputs then
      scribe.info(s"[${task.kind}] previous result not reused: ${if stored.isEmpty then "no checkpoint" else "inputs changed"}")
    val previous = Option.when(task.reuse && sameInputs && os.exists(resultFile))(decodeResult)
    previous match
      case Some(Right(value)) =>
        scribe.info(s"[${task.kind}] reusing the result of a previous run in ${task.dir}")
        val now = Instant.now()
        AgentRun(Right(value), spec, now, now, transcript, reused = true)
      case _ =>
        if task.cleanDir then os.remove.all(task.dir)
        os.makeDir.all(task.dir)
        os.remove(fingerprintFile, checkExists = false)
        val first = runAgent[A](task, spec, None)
        // One more chance when the answer is missing or malformed (not when the agent timed out)
        val result = first.result match
          case Left(err) if !err.startsWith("Agent timed out") =>
            scribe.warn(s"[${task.kind}] invalid result, asking ${spec.agent} again: ${err.linesIterator.nextOption().getOrElse("")}")
            runAgent[A](task, spec, Some(err)).copy(startedAt = first.startedAt)
          case _ => first
        if result.result.isRight then os.write.over(fingerprintFile, expected)
        result

  private def runAgent[A: Decoder](task: AgentTask, spec: AgentSpec, previousError: Option[String]): AgentRun[A] =
    val resultFile = task.dir / "result.json"
    os.remove(resultFile, checkExists = false)
    os.write.over(task.dir / "TASK.md", taskFile(task))
    val retry = previousError.fold("")(err =>
      s" Your previous answer was rejected (${err.linesIterator.nextOption().getOrElse("").take(300)}); write result.json again as a single valid JSON document matching the schema."
    )
    val prompt = s"Read ${task.dir / "TASK.md"} and complete the task it describes. Write the result to $resultFile.$retry"
    val transcript = task.dir / s"transcript-${spec.agent}.log"
    val started = Instant.now()
    scribe.info(s"[${task.kind}] running ${spec.agent} (${spec.model}) in ${task.dir}${if previousError.isDefined then " (retry)" else ""}")
    val proc = Proc.run(
      commandFor(spec, prompt, task.dir),
      cwd = task.dir,
      timeout = spec.timeoutMinutes.minutes,
      env = agentEnv,
      logFile = Some(transcript)
    )
    val result =
      if os.exists(resultFile) then
        decode[A](AgentRunner.extractJson(os.read(resultFile))).left.map(e => s"Invalid result.json: ${e.getMessage}")
      else if proc.timedOut then Left(s"Agent timed out after ${spec.timeoutMinutes} minutes")
      else Left(s"Agent exited with ${proc.exitCode} without writing result.json:\n${Proc.tail(proc.output, 30)}")
    AgentRun(result, spec, started, Instant.now(), transcript)

object AgentRunner:
  /** Agents sometimes wrap the whole JSON document in a markdown fence - accept that, but never look inside the
    * document: values such as issue bodies contain fenced code blocks themselves.
    */
  def extractJson(text: String): String =
    val trimmed = text.trim
    val wholeFence = """(?s)\A```(?:json)?\s*(.*?)\s*```\z""".r
    if io.circe.parser.parse(trimmed).isRight then trimmed
    else wholeFence.findFirstMatchIn(trimmed).map(_.group(1).trim).getOrElse(trimmed)

  def toJson[A: io.circe.Encoder](a: A): Json = io.circe.Encoder[A].apply(a)
