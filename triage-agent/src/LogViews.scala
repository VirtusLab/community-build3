package triage

/** Build logs can be huge, so agents get them as files of increasing size: error lines only, an excerpt with
  * context and the tail, and the full log they should search (grep / rg) instead of reading whole.
  */
final case class LogViews(full: os.Path, excerpt: os.Path, errors: os.Path):
  private def lines(p: os.Path) = if os.exists(p) then os.read.lines.stream(p).count(_ => true) else 0

  /** Prompt fragment describing the files and how to use them */
  def describe(title: String): String =
    s"""$title:
       |  - error lines only (${lines(errors)} lines, read first): `$errors`
       |  - excerpt with context and the end of the log (${lines(excerpt)} lines): `$excerpt`
       |  - full log (${lines(full)} lines): `$full` - do not read it whole; search it (`rg -n <pattern>`, `grep -n -A20`)""".stripMargin

object LogViews:
  private val Ansi = "\u001b\\[[0-9;?]*[ -/]*[@-~]".r
  private val ErrorLine = """(?i)\[error\]|\berror:|exception|\*\*\* failed|==> x|failed tests|tests: .*failed [1-9]|assertion failed|^\s+at [\w.$]+\(""".r

  def stripAnsi(text: String): String = Ansi.replaceAllIn(text, "")

  /** Distinct error lines, keeping the first `max` */
  def errorLines(log: String, max: Int = 300): String =
    stripAnsi(log).linesIterator
      .filter(l => ErrorLine.findFirstIn(l).isDefined)
      .map(_.stripTrailing())
      .distinct
      .take(max)
      .mkString("\n")

  /** Write the views of `log` as `<name>.log`, `<name>.excerpt.log` and `<name>.errors.log` in `dir` */
  def write(dir: os.Path, name: String, log: String, excerptLines: Int = 400): LogViews =
    val views = at(dir, name)
    os.write.over(views.full, log, createFolders = true)
    os.write.over(views.excerpt, Equivalence.excerpt(stripAnsi(log), excerptLines))
    os.write.over(views.errors, errorLines(log))
    views

  def at(dir: os.Path, name: String): LogViews =
    LogViews(dir / s"$name.log", dir / s"$name.excerpt.log", dir / s"$name.errors.log")
