package triage

import scala.concurrent.duration.*
import scala.util.control.NonFatal

/** Result of an external command. Output is captured to `logFile` when given. */
final case class ProcResult(exitCode: Int, output: String, timedOut: Boolean):
  def ok: Boolean = exitCode == 0 && !timedOut

/** Thin wrapper over os-lib processes with timeouts, log files and controlled environments */
object Proc:

  /** Variables that would give a process GitHub write access */
  val CredentialVariables: Set[String] =
    Set("GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN", "GITHUB_ENTERPRISE_TOKEN", "TRIAGE_TOKEN")

  /** Environment for agents and builds: no GitHub credentials, gh pointed at an empty config directory */
  def sanitizedEnv(emptyGhConfig: os.Path, extra: Map[String, String] = Map.empty): Map[String, String] =
    os.makeDir.all(emptyGhConfig)
    sys.env.filterNot((k, _) => CredentialVariables.contains(k)) ++
      Map("GH_CONFIG_DIR" -> emptyGhConfig.toString, "GIT_TERMINAL_PROMPT" -> "0") ++ extra

  def run(
      cmd: Seq[String],
      cwd: os.Path,
      timeout: FiniteDuration = 30.minutes,
      env: Map[String, String] = sys.env,
      logFile: Option[os.Path] = None,
      stdin: String = ""
  ): ProcResult =
    logFile.foreach(f => os.makeDir.all(f / os.up))
    scribe.debug(s"$$ ${cmd.mkString(" ")}  (in $cwd)")
    try
      val result = os
        .proc(cmd)
        .call(
          cwd = cwd,
          env = env,
          propagateEnv = false,
          stdin = stdin,
          stdout = logFile.fold[os.ProcessOutput](os.Pipe)(os.PathRedirect(_)),
          mergeErrIntoOut = true,
          timeout = timeout.toMillis,
          check = false
        )
      val output = logFile.fold(result.out.text())(f => if os.exists(f) then os.read(f) else "")
      ProcResult(result.exitCode, output, timedOut = false)
    catch
      case e: os.SubprocessException =>
        ProcResult(e.result.exitCode, logFile.filter(os.exists).fold("")(os.read(_)), timedOut = false)
      case NonFatal(e) if e.getMessage != null && e.getMessage.toLowerCase.contains("timed out") =>
        ProcResult(124, logFile.filter(os.exists).fold("")(os.read(_)), timedOut = true)
      case e: java.io.IOException =>
        ProcResult(127, s"Failed to start ${cmd.headOption.getOrElse("")}: ${e.getMessage}", timedOut = false)

  /** Run and fail loudly - for short commands whose failure means the worker cannot continue */
  def runOrThrow(cmd: Seq[String], cwd: os.Path, timeout: FiniteDuration = 10.minutes, env: Map[String, String] = sys.env): String =
    val result = run(cmd, cwd, timeout, env)
    if !result.ok then throw RuntimeException(s"Command failed (${result.exitCode}): ${cmd.mkString(" ")}\n${result.output.takeRight(4000)}")
    result.output

  /** Last `n` lines - used to keep prompts and artifacts within limits */
  def tail(text: String, n: Int): String = text.linesIterator.toVector.takeRight(n).mkString("\n")
