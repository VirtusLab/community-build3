package triage

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** Regression issues in the format used for OpenCB reports in scala/scala3 (e.g. scala/scala3#26887, #26816):
  * provenance, compiler version boundary with bisect result, minimized code, output and expectation.
  *
  * The agent writes only the prose (title, context, expectation); everything verifiable is filled in by the worker.
  */
object IssueTemplate:

  /** Labels every OpenCB regression report carries */
  val BaseLabels: List[String] = List("itype:bug", "regression", "stat:needs triage")

  /** Above this many lines the code goes to a gist instead of the issue body */
  val MaxInlineCodeLines = 150
  private val MaxOutputLines = 200
  private val CollapseOutputLines = 40

  final case class Inputs(
      project: String,
      logsUrl: String,
      context: String,
      expectation: String,
      lastGood: String,
      firstBad: String,
      bisect: Option[BisectResult],
      files: List[(String, String)],
      command: String,
      output: String
  )

  /** Dashboard page with the logs of a project's build */
  def logsUrl(dashboardUrl: String, project: String, buildId: String): String =
    s"$dashboardUrl/projects/$project/builds/${URLEncoder.encode(buildId, StandardCharsets.UTF_8)}/logs"

  /** Labels: the base ones, `itype:crash` for compiler crashes, and suggested `area:*` labels that exist */
  def labels(crash: Boolean, suggested: List[String], existing: Option[Set[String]]): List[String] =
    val areas = suggested.map(_.trim).filter(_.startsWith("area:")).filter(l => existing.forall(_.contains(l)))
    (BaseLabels ++ Option.when(crash)("itype:crash").toList ++ areas).distinct

  /** Compiler output without download noise, colors and machine-specific paths */
  def cleanOutput(output: String, reproDir: Option[os.Path] = None): String =
    val noise = """^\s*(\[hint\]|Downloading |Downloaded |Failed to download |Checking |Checked |Compiling project|Compiled project|Starting compilation server)""".r
    val withoutDir = reproDir.fold(LogViews.stripAnsi(output))(dir => LogViews.stripAnsi(output).replace(s"$dir/", ""))
    withoutDir.linesIterator
      .filterNot(l => noise.findFirstIn(l).isDefined)
      .map(_.replaceAll("""(?:/[^\s:/]+)+/([^\s:/]+\.(?:scala|java))""", "$1").stripTrailing())
      .toVector
      .dropWhile(_.isEmpty)
      .reverse
      .dropWhile(_.isEmpty)
      .reverse
      .take(MaxOutputLines)
      .mkString("\n")

  /** Whether the code is short enough to be inlined in the issue (otherwise it is published as a gist) */
  def inlineCode(files: List[(String, String)]): Boolean =
    files.map(_._2.linesIterator.size).sum <= MaxInlineCodeLines

  def body(in: Inputs): String =
    val bisect = in.bisect.flatMap(_.firstBadCommit) match
      case Some(commit) => s"\n\nBisect points to https://github.com/scala/scala3/commit/$commit"
      case None         => ""
    val code =
      if !inlineCode(in.files) then
        s"The reproducer is too long to inline: ${dashboard.core.DraftContent.GistUrlPlaceholder}"
      else
        val single = in.files.size == 1
        val blocks = in.files
          .map: (name, content) =>
            val lang = if name.endsWith(".sh") then "bash" else "scala"
            s"```$lang\n${if single then "" else s"// $name\n".replace("// ", if lang == "bash" then "# " else "// ")}${content.stripTrailing()}\n```"
          .mkString("\n\n")
        val steps =
          if in.command == "script" then
            s"\n\nSteps (`repro.sh` takes the Scala version, it fails for bad versions):\n```\nbash repro.sh ${in.firstBad}\n```"
          else if single && in.command == "compile" then ""
          else s"\n\nSteps:\n```\nscala-cli ${in.command} ${in.files.map(_._1).mkString(" ")} -S ${in.firstBad}\n```"
        blocks + steps
    val output = cleanOutput(in.output)
    val outputSection =
      if output.linesIterator.size > CollapseOutputLines then
        s"## Output (click arrow to expand)\n\n<details>\n\n```scala\n$output\n```\n\n</details>"
      else s"## Output\n\n```scala\n$output\n```"
    // Sections are joined, not interpolated into a stripMargin template: compiler output lines start with `   |`
    val provenance = s"Based on the OpenCB failure in `${in.project}` - [build logs](${in.logsUrl})"
    val context = Option(in.context.trim).filter(_.nonEmpty).toList
    val versions = s"## Compiler version\n\nLast good release: ${in.lastGood}\nFirst bad release: ${in.firstBad}$bisect"
    val sections = List(provenance) ++ context ++ List(versions, s"## Minimized code\n\n$code", outputSection, s"## Expectation\n\n${in.expectation.trim}")
    sections.mkString("", "\n\n", "\n")
