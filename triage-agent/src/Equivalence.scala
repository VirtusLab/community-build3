package triage

import dashboard.core.{FailureSignature, ProjectName}
import dashboard.core.FailureSignature.similarityScore

/** Deterministic comparison of failures, used to check that a reproduction fails "the same way" as the CI build.
  *
  * Minimization renames identifiers and files, so reproducers are compared by stable failure keys: compiler error
  * codes, exception classes, crash phases and identifier-free message templates. Whole-log similarity (the dashboard's
  * failure signature) is used for project-level reruns, where messages should match closely.
  */
object Equivalence:

  enum Verdict derives CanEqual:
    case Same, Different, Unclear

  final case class Comparison(verdict: Verdict, score: Double, referenceKeys: Set[String], candidateKeys: Set[String])

  private val ErrorCode = """\[E(\d{3})\]""".r
  // Not preceded by a word character, so `|java.lang.X` (scala-cli) and `[error] java.lang.X` (sbt) both match
  private val ExceptionClass = """(?<![\w$.])((?:[a-z_$][\w$]*\.)+[A-Z][\w$]*(?:Exception|Error)|[A-Z][\w$]*(?:Exception|Error))(?=:|\s|$)""".r
  private val Phase = """(?i)(?:during phase|exception (?:occurred )?while|phase)\s*:?\s+([a-z][a-zA-Z]+)""".r
  private val ErrorLine = """^(?:\[error\]|error:|-- .*Error:|.*\.scala:\d+:\d+: error:)\s*(.*)$""".r
  private val Noise = Set("error", "errors", "found", "required", "the", "a", "an", "of", "in", "to", "is", "be", "and", "or")

  /** Stable keys of a failure log */
  def keys(rawLog: String): Set[String] =
    // scala-cli and sbt color their output - escape codes would hide exception names and error codes
    val log = LogViews.stripAnsi(rawLog)
    val lines = log.linesIterator.toVector
    val codes = ErrorCode.findAllMatchIn(log).map(m => s"code:E${m.group(1)}").toSet
    val exceptions = lines.flatMap(l => ExceptionClass.findAllMatchIn(l).map(m => s"exception:${simpleName(m.group(1))}")).toSet
    val phases = Phase.findAllMatchIn(log).map(m => s"phase:${m.group(1).toLowerCase}").toSet
    val messages = lines.collect { case ErrorLine(msg) if msg.trim.nonEmpty => template(msg) }.filter(_.nonEmpty).map("msg:" + _).toSet
    codes ++ exceptions ++ phases ++ messages

  /** Message without identifiers, paths, numbers and quoted fragments */
  def template(message: String): String =
    message
      .replaceAll("""`[^`]*`|'[^']*'|"[^"]*"""", " ")
      .replaceAll("""\S*[/\\]\S*""", " ")
      .replaceAll("""[^A-Za-z ]""", " ")
      .split("\\s+")
      .filter(w => w.length > 1 && w.forall(_.isLower) && !Noise.contains(w))
      .take(12)
      .mkString(" ")

  private def simpleName(cls: String): String = cls.split('.').last

  /** Does `candidate` fail the same way as `reference`? */
  def compare(reference: String, candidate: String): Comparison =
    val ref = keys(reference)
    val cand = keys(candidate)
    def kind(prefix: String, ks: Set[String]) = ks.filter(_.startsWith(prefix))
    val refStrong = kind("code:", ref) ++ kind("exception:", ref)
    val candStrong = kind("code:", cand) ++ kind("exception:", cand)
    val refMsgs = kind("msg:", ref)
    val candMsgs = kind("msg:", cand)
    val msgOverlap =
      if refMsgs.isEmpty || candMsgs.isEmpty then 0.0
      else refMsgs.intersect(candMsgs).size.toDouble / refMsgs.size.min(candMsgs.size)
    val phasesConflict =
      kind("phase:", ref).nonEmpty && kind("phase:", cand).nonEmpty && kind("phase:", ref).intersect(kind("phase:", cand)).isEmpty

    val (verdict, score) =
      if cand.isEmpty then (Verdict.Different, 0.0)
      else if refStrong.nonEmpty && candStrong.nonEmpty then
        val shared = refStrong.intersect(candStrong)
        if shared.isEmpty then (Verdict.Different, 0.0)
        else if phasesConflict then (Verdict.Unclear, 0.5)
        else (Verdict.Same, shared.size.toDouble / refStrong.size)
      else if msgOverlap >= 0.5 then (Verdict.Same, msgOverlap)
      else if msgOverlap > 0 || (refStrong.isEmpty && refMsgs.isEmpty) then (Verdict.Unclear, msgOverlap)
      else (Verdict.Different, msgOverlap)
    Comparison(verdict, score, ref, cand)

  /** Whole-log similarity of two project builds (same sources, so messages should match) */
  def projectLogSimilarity(projectName: String, reference: String, candidate: String): Double =
    val name = ProjectName(projectName).getOrElse(ProjectName.unsafeApply("unknown/unknown"))
    FailureSignature.fromLogs(name, "reference", reference).similarityScore(FailureSignature.fromLogs(name, "candidate", candidate))

  /** Project rerun equivalence: close whole-log match, or the same failure keys.
    *
    * Whole-log similarity only counts when both logs have error lines (two empty signatures are not a match), and
    * never overrides failures with different exceptions or error codes.
    */
  def compareProjectLogs(projectName: String, reference: String, candidate: String): Comparison =
    val name = ProjectName(projectName).getOrElse(ProjectName.unsafeApply("unknown/unknown"))
    val ref = FailureSignature.fromLogs(name, "reference", reference)
    val cand = FailureSignature.fromLogs(name, "candidate", candidate)
    val byKeys = compare(reference, candidate)
    val comparable = ref.normalizedErrors.nonEmpty && cand.normalizedErrors.nonEmpty
    val similarity = if comparable then ref.similarityScore(cand) else 0.0
    val conflicting = byKeys.verdict == Verdict.Different && byKeys.candidateKeys.exists(k => k.startsWith("exception:") || k.startsWith("code:"))
    if similarity >= 0.5 && !conflicting then byKeys.copy(verdict = Verdict.Same, score = similarity.max(byKeys.score))
    else byKeys

  /** Relevant excerpt of a long build log for prompts and artifacts: error lines with context, plus the tail */
  def excerpt(log: String, maxLines: Int = 400): String =
    val lines = log.linesIterator.toVector
    val interesting = lines.indices.filter: i =>
      val l = lines(i).toLowerCase
      l.contains("[error]") || l.contains("error:") || l.contains("exception") || l.contains("failed")
    val withContext = interesting.flatMap(i => (i - 2).max(0) to (i + 8).min(lines.size - 1)).distinct.sorted
    val selected = (withContext.take(maxLines * 2 / 3) ++ (lines.size - maxLines / 3).max(0).until(lines.size)).distinct.sorted
    selected
      .foldLeft((List.empty[String], -1)):
        case ((acc, prev), i) =>
          val gap = if prev >= 0 && i > prev + 1 then List("...") else Nil
          (acc ++ gap :+ lines(i), i)
      ._1
      .mkString("\n")
