package dashboard.core

import java.time.Instant
import io.circe.{Codec, Decoder, Encoder}

/** Triage domain shared between the dashboard and the local `triage-agent` worker.
  *
  * Depends only on `core/Project.scala` and circe - the worker compiles both files directly.
  */

/** Helper for enums persisted / serialized as kebab-case strings */
private[core] trait KebabEnum[E <: scala.reflect.Enum]:
  protected def all: Array[E]
  extension (e: E) def id: String = KebabEnum.kebab(e.toString)
  def fromId(s: String): Option[E] = all.find(v => KebabEnum.kebab(v.toString) == s)
  def unsafeFromId(s: String): E = fromId(s).getOrElse(throw IllegalArgumentException(s"Unknown value: $s"))
  given Codec[E] = Codec.from(
    Decoder.decodeString.emap(s => fromId(s).toRight(s"Unknown value: $s")),
    Encoder.encodeString.contramap(v => KebabEnum.kebab(v.toString))
  )

private[core] object KebabEnum:
  def kebab(s: String): String = s.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase

/** What kind of build step failed */
enum FailureKind derives CanEqual:
  case Compile, Test, DocPublish, BuildInfra

object FailureKind extends KebabEnum[FailureKind]:
  protected def all: Array[FailureKind] = values
  /** Primary failure kind - compilation problems take precedence over test failures */
  def fromReasons(reasons: List[FailureReason]): FailureKind =
    if reasons.exists(r => r == FailureReason.Compilation || r == FailureReason.TestCompilation) then Compile
    else if reasons.contains(FailureReason.Tests) then Test
    else if reasons.exists(r => r == FailureReason.Scaladoc || r == FailureReason.Publish) then DocPublish
    else BuildInfra

/** Was the project already failing in the baseline build? */
enum Novelty derives CanEqual:
  case New // passed (or was absent) in the base build
  case Continuous // failed in the base build, not yet compared
  case ContinuousSame // failed in base with an equivalent error
  case ContinuousChanged // failed in base, but with a different error - triaged like a new failure

object Novelty extends KebabEnum[Novelty]:
  protected def all: Array[Novelty] = values

enum TriageCategory derives CanEqual:
  case Unknown
  case CompilerRegression
  case StdlibRuntimeRegression
  case TestInfra
  case BuildInfra
  case FlakyInfra
  case FlakyCompiler
  case MigrationFixable
  case ProjectIssue

object TriageCategory extends KebabEnum[TriageCategory]:
  protected def all: Array[TriageCategory] = values
  extension (c: TriageCategory)
    def isFlaky: Boolean = c == FlakyInfra || c == FlakyCompiler

enum CaseStatus derives CanEqual:
  case Pending
  case InProgress
  case Reproduced
  case Minimized
  case AwaitingApproval
  case Reported
  case PrOpen
  case Fixed
  case Resolved
  case WontFix
  case NotReproduced
  case Flaky
  case NeedsHuman

object CaseStatus extends KebabEnum[CaseStatus]:
  protected def all: Array[CaseStatus] = values
  /** States in which a worker may pick the case up */
  val leasable: List[CaseStatus] = List(Pending, InProgress, Reproduced, Minimized)

  extension (s: CaseStatus)
    def isLeasable: Boolean = leasable.contains(s)
    def isTerminal: Boolean = List(Fixed, Resolved, WontFix, Flaky).contains(s)

enum SessionTrigger derives CanEqual:
  case Scheduled, Manual

object SessionTrigger extends KebabEnum[SessionTrigger]:
  protected def all: Array[SessionTrigger] = values

/** Kind of a build, derived from its build id */
enum BuildKind derives CanEqual:
  case Scheduled, TriageRerun, TriageVerify, Custom

object BuildKind extends KebabEnum[BuildKind]:
  protected def all: Array[BuildKind] = values
  def fromBuildId(buildId: String): BuildKind =
    if buildId.startsWith("scheduled_") then Scheduled
    else if buildId.startsWith("triage-rerun") then TriageRerun
    else if buildId.startsWith("triage-verify") then TriageVerify
    else Custom

/** Aggregated information about a single build id */
final case class BuildInfo(
    buildId: String,
    scalaVersion: String,
    lastTimestamp: Instant,
    projectCount: Long
) derives Codec.AsObject:
  def kind: BuildKind = BuildKind.fromBuildId(buildId)

final case class TriageSession(
    id: Long,
    targetBuildId: String,
    targetScalaVersion: String,
    baseBuildId: String,
    baseScalaVersion: String,
    // Scala Next only: last release of the series, compared in addition to the (scheduled) base build
    secondaryBaseBuildId: Option[String],
    secondaryBaseScalaVersion: Option[String],
    trigger: SessionTrigger,
    createdBy: String,
    createdAt: Instant
) derives Codec.AsObject

/** Progress counters of a session, keyed by case status id */
final case class TriageSessionSummary(
    session: TriageSession,
    totalCases: Int,
    byStatus: Map[String, Int]
) derives Codec.AsObject

final case class TriageCase(
    id: Long,
    sessionId: Long,
    projectName: String,
    buildUrl: String,
    failureKind: FailureKind,
    failureReasons: List[String],
    novelty: Novelty,
    secondaryBaseStatus: Option[String], // passing | failing | absent in the session's secondary base build
    category: TriageCategory,
    status: CaseStatus,
    summary: Option[String],
    reproRung: Int, // 0 = not reproduced yet, 1-4 = reproduction ladder (project, external deps, no deps, minimized)
    priorCaseId: Option[Long],
    issueUrl: Option[String],
    trackedIssueUrl: Option[String],
    prUrl: Option[String],
    leaseOwner: Option[String],
    leaseUntil: Option[Instant],
    updatedAt: Instant
) derives Codec.AsObject

/** A single stage executed by the worker for a case (agent or deterministic step) */
final case class StageRun(
    id: Long,
    caseId: Long,
    stage: String,
    agent: Option[String],
    model: Option[String],
    startedAt: Instant,
    finishedAt: Option[Instant],
    outcome: String,
    resultJson: Option[String]
) derives Codec.AsObject

// ==================== Worker protocol ====================

/** `caseId` leases that specific case (if it is runnable and not leased), otherwise the next one in priority order */
final case class LeaseRequest(workerId: String, leaseSeconds: Int, caseId: Option[Long] = None) derives Codec.AsObject

/** A leased case together with the context the worker needs to process it */
final case class LeasedCase(
    session: TriageSession,
    triageCase: TriageCase,
    priorCase: Option[TriageCase],
    freshStart: Boolean = false // an admin asked to discard results of previous runs instead of resuming
) derives Codec.AsObject

/** Partial update of a case. `None` fields are left unchanged. */
final case class CaseUpdate(
    workerId: String,
    status: Option[CaseStatus] = None,
    category: Option[TriageCategory] = None,
    novelty: Option[Novelty] = None,
    failureKind: Option[FailureKind] = None,
    summary: Option[String] = None,
    reproRung: Option[Int] = None,
    issueUrl: Option[String] = None,
    trackedIssueUrl: Option[String] = None,
    prUrl: Option[String] = None,
    releaseLease: Boolean = false
) derives Codec.AsObject

final case class StageRunReport(
    workerId: String,
    stage: String,
    agent: Option[String],
    model: Option[String],
    startedAt: Instant,
    finishedAt: Option[Instant],
    outcome: String,
    resultJson: Option[String]
) derives Codec.AsObject

final case class CreateSessionRequest(
    targetBuildId: String,
    baseBuildId: Option[String], // resolved automatically when absent
    secondaryBaseBuildId: Option[String] = None // Scala Next only, resolved automatically when absent
) derives Codec.AsObject

// ==================== Artifacts ====================

/** Text artifact produced by a stage (repro files, logs excerpts, bisect results) */
final case class CaseArtifact(
    id: Long,
    caseId: Long,
    stage: String,
    kind: String,
    name: String,
    content: String,
    createdAt: Instant
) derives Codec.AsObject

final case class ArtifactUpload(workerId: String, stage: String, kind: String, name: String, content: String)
    derives Codec.AsObject

// ==================== Drafts (publication gated by admin approval) ====================

enum DraftKind derives CanEqual:
  case Issue, PullRequest

object DraftKind extends KebabEnum[DraftKind]:
  protected def all: Array[DraftKind] = values

enum DraftState derives CanEqual:
  case AwaitingApproval, Approved, Rejected, Published

object DraftState extends KebabEnum[DraftState]:
  protected def all: Array[DraftState] = values

final case class DraftFile(name: String, content: String) derives Codec.AsObject

final case class DraftContent(
    kind: DraftKind,
    repository: String, // e.g. scala/scala3 or VirtusLab/community-build3
    title: String,
    body: String,
    files: List[DraftFile], // published as a gist (issues); referenced in the body via {{GIST_URL}}
    labels: List[String],
    headBranch: Option[String] // pull requests only
) derives Codec.AsObject:
  /** Digest binding an approval to the exact content that was approved */
  def digest: String =
    val canonical = io.circe.Encoder[DraftContent].apply(this).noSpacesSortKeys
    java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .map("%02x".format(_))
      .mkString

object DraftContent:
  val GistUrlPlaceholder = "{{GIST_URL}}"

final case class TriageDraft(
    id: Long,
    caseId: Long,
    content: DraftContent,
    digest: String,
    state: DraftState,
    editedBy: Option[String],
    approvedBy: Option[String],
    approvedDigest: Option[String],
    publishedUrl: Option[String],
    gistUrl: Option[String],
    createdAt: Instant,
    updatedAt: Instant
) derives Codec.AsObject:
  /** An approval is only valid for the content it was given for */
  def isPublishable: Boolean = state == DraftState.Approved && approvedDigest.contains(digest)

final case class DraftSubmission(workerId: String, content: DraftContent) derives Codec.AsObject

final case class DraftPublished(workerId: String, digest: String, publishedUrl: String, gistUrl: Option[String])
    derives Codec.AsObject

/** Draft together with its case, for the approval queue and the publisher */
final case class DraftWithCase(draft: TriageDraft, triageCase: TriageCase) derives Codec.AsObject

// ==================== Fix tracking ====================

/** Status change discovered by the worker's sync job (GitHub issue / PR state, later builds). No lease required. */
final case class TrackingUpdate(
    workerId: String,
    status: CaseStatus,
    trackedIssueUrl: Option[String],
    note: Option[String]
) derives Codec.AsObject

// ==================== Manual triage ====================

/** Manual triage by an admin in the dashboard. Overrides the worker: the case lease is released. */
final case class ManualCaseEdit(
    status: CaseStatus,
    category: TriageCategory,
    failureKind: FailureKind,
    novelty: Novelty,
    summary: Option[String],
    reproRung: Int,
    issueUrl: Option[String],
    trackedIssueUrl: Option[String],
    prUrl: Option[String]
) derives Codec.AsObject:
  /** Validation errors, empty when the edit is valid */
  def errors: List[String] =
    val urls = List("issue" -> issueUrl, "tracked issue" -> trackedIssueUrl, "pull request" -> prUrl).collect:
      case (name, Some(url)) if !url.startsWith("https://") && !url.startsWith("http://") => s"Invalid $name URL: $url"
    val rung = Option.when(reproRung < 0 || reproRung > 4)(s"Reproduction rung must be between 0 and 4, got $reproRung")
    urls ++ rung.toList

  /** Field name -> (old, new) for every changed field */
  def changes(c: TriageCase): Map[String, (String, String)] =
    def opt(o: Option[String]) = o.getOrElse("")
    List(
      ("status", c.status.id, status.id),
      ("category", c.category.id, category.id),
      ("failureKind", c.failureKind.id, failureKind.id),
      ("novelty", c.novelty.id, novelty.id),
      ("summary", opt(c.summary), opt(summary)),
      ("reproRung", c.reproRung.toString, reproRung.toString),
      ("issueUrl", opt(c.issueUrl), opt(issueUrl)),
      ("trackedIssueUrl", opt(c.trackedIssueUrl), opt(trackedIssueUrl)),
      ("prUrl", opt(c.prUrl), opt(prUrl))
    ).collect { case (name, before, after) if before != after => name -> (before, after) }.toMap

object ManualCaseEdit:
  def from(c: TriageCase): ManualCaseEdit =
    ManualCaseEdit(c.status, c.category, c.failureKind, c.novelty, c.summary, c.reproRung, c.issueUrl, c.trackedIssueUrl, c.prUrl)
