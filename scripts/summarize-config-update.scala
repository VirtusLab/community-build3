//> using scala 3.8
//> using jvm 17
//> using toolkit 0.9.2
//> using options -Wunused:all

/** Summarize a build config update as Markdown, for the description of the
  * automated "[Bot] Update build config" pull request.
  *
  * Compares two snapshots of `.github/workflows`, each a directory holding
  * `buildConfig.json` and `buildPlan-*.yaml`. Reports projects added to or
  * removed from the config, and projects that start or stop being tested.
  * Tested plans are the ones a scheduled workflow in `--head` runs; projects of
  * every other plan are in the config but skipped. `--tested=A,B` overrides it.
  *
  * Usage (from community-build3 root):
  *   scala-cli run scripts/summarize-config-update.scala -- \
  *     --base=/tmp/config-base --head=.github/workflows \
  *     [--out=pr-body.md] [--full-out=summary.md] [--tested=A,B]
  *
  * `--out` is capped to fit a PR description; `--full-out` lists everything.
  * Without either, the capped summary goes to stdout.
  */

/** GitHub rejects PR descriptions over 65536 characters. */
val PrBodyLimit = 60000

case class Project(version: String, scalaVersion: String)

case class Snapshot(projects: Map[String, Project], planOf: Map[String, String]):
  def tested(plans: Set[String]): Set[String] =
    planOf.collect { case (p, plan) if plans(plan) => p }.toSet

object Snapshot:
  // Project jobs are matrix entries (8-space indent); workflow steps use 6 spaces.
  private val MatrixEntry = """^        - name: "(.+)"\s*$""".r
  private val PlanFile = """buildPlan-(.+)\.yaml""".r

  def read(dir: os.Path): Snapshot =
    val projects = ujson.read(os.read(dir / "buildConfig.json")).obj.iterator.map { (key, v) =>
      def str(field: String) = v.obj.get(field).flatMap(_.strOpt).getOrElse("")
      key -> Project(str("version"), str("publishedScalaVersion"))
    }.toMap
    val planOf =
      for
        file <- os.list(dir)
        plan <- PlanFile.unapplySeq(file.last).flatMap(_.headOption).toSeq
        line <- os.read.lines(file)
        project <- MatrixEntry.unapplySeq(line).flatMap(_.headOption).toSeq
      yield project -> plan
    Snapshot(projects, planOf.toMap)

/** Plans run by a workflow with a `schedule:` trigger. */
def scheduledPlans(workflows: os.Path): Set[String] =
  val UsesPlan = """^\s*uses:\s*\./\.github/workflows/buildPlan-(.+)\.yaml\s*$""".r
  os.list(workflows).filter(_.ext == "yaml").flatMap { file =>
    val lines = os.read.lines(file)
    if !lines.exists(_.trim == "schedule:") then Nil
    else lines.flatMap(UsesPlan.unapplySeq(_).flatMap(_.headOption))
  }.toSet

@main def summarize(args: String*): Unit =
  val opts = args.map { arg =>
    arg.stripPrefix("--").split("=", 2) match
      case Array(k, v) => k -> v
      case _           => sys.error(s"Unexpected argument: $arg, expected --key=value")
  }.toMap
  def path(key: String) = os.Path(opts.getOrElse(key, sys.error(s"Missing --$key")), os.pwd)

  val headDir = path("head")
  val testedPlans = opts.get("tested") match
    case Some(plans) => plans.split(",").map(_.trim).filter(_.nonEmpty).toSet
    case None        => scheduledPlans(headDir)
  val summary = Summary(Snapshot.read(path("base")), Snapshot.read(headDir), testedPlans)

  opts.get("full-out").foreach(out => os.write.over(os.Path(out, os.pwd), summary.render(Int.MaxValue)))
  opts.get("out") match
    case Some(out) => os.write.over(os.Path(out, os.pwd), summary.render(PrBodyLimit))
    case None if !opts.contains("full-out") => println(summary.render(PrBodyLimit))
    case None => ()

class Summary(base: Snapshot, head: Snapshot, testedPlans: Set[String]):
  private val baseTested = base.tested(testedPlans)
  private val headTested = head.tested(testedPlans)
  private val added = (head.projects.keySet -- base.projects.keySet).toSeq.sorted
  private val removed = (base.projects.keySet -- head.projects.keySet).toSeq.sorted
  private val kept = head.projects.keySet.intersect(base.projects.keySet)
  private val (addedTested, addedSkipped) = added.partition(headTested)
  private val promoted = kept.filter(p => headTested(p) && !baseTested(p)).toSeq.sorted
  private val demoted = kept.filter(p => baseTested(p) && !headTested(p)).toSeq.sorted
  private val updated = kept.count(p => base.projects(p).version != head.projects(p).version)
  private val testedLabel = if testedPlans.isEmpty then "none" else testedPlans.toSeq.sorted.mkString("/")

  private def plan(s: Snapshot, p: String) = s.planOf.getOrElse(p, "–")
  private def field(s: Snapshot, p: String)(f: Project => String) =
    s.projects.get(p).map(f).filter(_.nonEmpty).getOrElse("–")
  private def link(p: String) = s"[$p](https://github.com/$p)"
  private def newRow(p: String) =
    Seq(link(p), field(head, p)(_.version), field(head, p)(_.scalaVersion), plan(head, p))
  private def movedRow(p: String) =
    Seq(link(p), field(head, p)(_.version), s"${plan(base, p)} → ${plan(head, p)}")

  private case class Section(title: String, header: Seq[String], rows: Seq[Seq[String]], open: Boolean)

  private val sections = Seq(
    Section(s"New projects, tested (plans $testedLabel)", Seq("Project", "Version", "Scala", "Plan"),
      addedTested.map(newRow), open = true),
    Section(s"New projects, skipped (not in plans $testedLabel)", Seq("Project", "Version", "Scala", "Plan"),
      addedSkipped.map(newRow), open = false),
    Section("Promoted: existing projects now tested", Seq("Project", "Version", "Plan"),
      promoted.map(movedRow), open = true),
    Section("Demoted: existing projects no longer tested", Seq("Project", "Version", "Plan"),
      demoted.map(movedRow), open = true),
    Section("Removed projects", Seq("Project", "Last version", "Was tested"),
      removed.map(p => Seq(link(p), field(base, p)(_.version),
        if baseTested(p) then s"yes (${plan(base, p)})" else "no")), open = true)
  ).filter(_.rows.nonEmpty)

  private val overview =
    s"""## Build config update summary
       |
       || | Before | After | Change |
       ||---|---:|---:|---:|
       || Projects in config | ${base.projects.size} | ${head.projects.size} | ${delta(head.projects.size - base.projects.size)} |
       || Tested (plans $testedLabel) | ${baseTested.size} | ${headTested.size} | ${delta(headTested.size - baseTested.size)} |
       |
       |- **${added.size}** new projects: ${addedTested.size} tested, ${addedSkipped.size} skipped
       |- **${removed.size}** removed projects, ${removed.count(baseTested)} of them were tested
       |- **${promoted.size}** existing projects promoted to plans $testedLabel, **${demoted.size}** no longer tested
       |- **$updated** existing projects changed version
       |""".stripMargin

  private val footer = "\n_Generated by `scripts/summarize-config-update.scala`._\n"

  private def renderSection(s: Section, limit: Int): String =
    val shown = s.rows.take(limit)
    val more = s.rows.size - shown.size
    val rows =
      s"| ${s.header.mkString(" | ")} |" +:
        s"|${s.header.map(_ => "---").mkString("|")}|" +:
        shown.map(r => s"| ${r.mkString(" | ")} |")
    // The blank line ends the table before the closing HTML tag.
    val tail = if more > 0 then s"\n…and $more more, see the workflow run summary.\n" else "\n"
    // Not stripMargin: it would also strip the leading `|` of every table row.
    (Seq(s"<details${if s.open then " open" else ""}>",
      s"<summary><b>${s.title}</b> (${s.rows.size})</summary>", "") ++ rows ++
      Seq(tail, "</details>", "")).mkString("\n")

  /** Markdown of at most `maxChars`, capping every section at the same row count. */
  def render(maxChars: Int): String =
    if sections.isEmpty then return overview + "\nNo projects were added, removed, promoted or demoted.\n" + footer
    val budget = maxChars.toLong - overview.length - footer.length
    def body(limit: Int) = sections.map(renderSection(_, limit)).mkString("\n")
    // Largest per-section row cap that fits.
    var (lo, hi) = (0, sections.map(_.rows.size).max)
    while lo < hi do
      val mid = (lo + hi + 1) / 2
      if body(mid).length <= budget then lo = mid else hi = mid - 1
    overview + "\n" + body(lo) + footer

def delta(n: Int): String = if n > 0 then s"+$n" else n.toString
