package dashboard.api

import java.time.Instant
import sttp.tapir.*
import sttp.tapir.json.circe.*

import dashboard.core.*

/** Triage API contract, shared with the local `triage-agent` worker (compiled there via `//> using file`).
  *
  * Depends only on `core/Triage.scala`, `core/Baseline.scala`, `core/Project.scala` and Tapir.
  */
object TriageEndpoints:

  object Schemas:
    given Schema[Instant] = Schema.string.format("date-time")
    given Schema[FailureKind] = Schema.string
    given Schema[Novelty] = Schema.string
    given Schema[TriageCategory] = Schema.string
    given Schema[CaseStatus] = Schema.string
    given Schema[SessionTrigger] = Schema.string
    given Schema[Baseline.Strategy] = Schema.string
    given Schema[BuildInfo] = Schema.derived
    given Schema[Baseline.Candidate] = Schema.derived
    given Schema[TriageSession] = Schema.derived
    given Schema[TriageSessionSummary] = Schema.derived
    given Schema[TriageCase] = Schema.derived
    given Schema[StageRun] = Schema.derived
    given Schema[LeaseRequest] = Schema.derived
    given Schema[LeasedCase] = Schema.derived
    given Schema[CaseUpdate] = Schema.derived
    given Schema[StageRunReport] = Schema.derived
    given Schema[CreateSessionRequest] = Schema.derived
    given Schema[DraftKind] = Schema.string
    given Schema[DraftState] = Schema.string
    given Schema[CaseArtifact] = Schema.derived
    given Schema[ArtifactUpload] = Schema.derived
    given Schema[DraftFile] = Schema.derived
    given Schema[DraftContent] = Schema.derived
    given Schema[TriageDraft] = Schema.derived
    given Schema[DraftSubmission] = Schema.derived
    given Schema[DraftPublished] = Schema.derived
    given Schema[DraftWithCase] = Schema.derived
    given Schema[TrackingUpdate] = Schema.derived
    given Schema[SessionDetails] = Schema.derived
    given Schema[CaseDetails] = Schema.derived

  import Schemas.given

  final case class SessionDetails(session: TriageSession, cases: List[TriageCase])
      derives io.circe.Codec.AsObject
  final case class CaseDetails(
      triageCase: TriageCase,
      stageRuns: List[StageRun],
      artifacts: List[CaseArtifact],
      drafts: List[TriageDraft]
  ) derives io.circe.Codec.AsObject

  private val triage = endpoint.in("api" / "v1" / "triage").tag("Triage").errorOut(stringBody)

  // ==================== Public (read-only) ====================

  val listSessions: PublicEndpoint[Option[Int], String, List[TriageSessionSummary], Any] =
    triage.get
      .in("sessions")
      .in(query[Option[Int]]("limit"))
      .out(jsonBody[List[TriageSessionSummary]])
      .description("List triage sessions with progress counters (newest first)")

  val getSession: PublicEndpoint[Long, String, SessionDetails, Any] =
    triage.get
      .in("sessions" / path[Long]("sessionId"))
      .out(jsonBody[SessionDetails])
      .description("Get a triage session with all its cases")

  val getCase: PublicEndpoint[Long, String, CaseDetails, Any] =
    triage.get
      .in("cases" / path[Long]("caseId"))
      .out(jsonBody[CaseDetails])
      .description("Get a triage case with its stage history")

  val baselineCandidates: PublicEndpoint[String, String, List[Baseline.Candidate], Any] =
    triage.get
      .in("baseline")
      .in(query[String]("targetBuildId"))
      .out(jsonBody[List[Baseline.Candidate]])
      .description("Baseline builds the target build would be compared against (best first)")

  val listBuilds: PublicEndpoint[Option[Int], String, List[BuildInfo], Any] =
    triage.get
      .in("builds")
      .in(query[Option[Int]]("limit"))
      .out(jsonBody[List[BuildInfo]])
      .description("Recent builds with Scala version and last activity (newest first)")

  val listDrafts: PublicEndpoint[Option[String], String, List[DraftWithCase], Any] =
    triage.get
      .in("drafts")
      .in(query[Option[String]]("state").description("awaiting-approval (default), approved, rejected or published"))
      .out(jsonBody[List[DraftWithCase]])
      .description("Issue / pull request drafts prepared by agents")

  // ==================== Worker (bearer token minted by an admin) ====================

  private val worker = triage.securityIn(auth.bearer[String]()).in("worker")

  val workerCreateSession: Endpoint[String, CreateSessionRequest, String, TriageSessionSummary, Any] =
    worker.post
      .in("sessions")
      .in(jsonBody[CreateSessionRequest])
      .out(jsonBody[TriageSessionSummary])
      .description("Create (or reuse) a scheduled triage session; the base build is resolved when omitted")

  val workerLease: Endpoint[String, LeaseRequest, String, Option[LeasedCase], Any] =
    worker.post
      .in("lease")
      .in(jsonBody[LeaseRequest])
      .out(jsonBody[Option[LeasedCase]])
      .description("Lease the next runnable case (new failures first)")

  val workerHeartbeat: Endpoint[String, (Long, LeaseRequest), String, Unit, Any] =
    worker.post
      .in("cases" / path[Long]("caseId") / "heartbeat")
      .in(jsonBody[LeaseRequest])
      .description("Extend the lease of a case")

  val workerUpdateCase: Endpoint[String, (Long, CaseUpdate), String, TriageCase, Any] =
    worker.patch
      .in("cases" / path[Long]("caseId"))
      .in(jsonBody[CaseUpdate])
      .out(jsonBody[TriageCase])
      .description("Update case status / classification; set releaseLease to hand the case back")

  val workerReportStage: Endpoint[String, (Long, StageRunReport), String, Long, Any] =
    worker.post
      .in("cases" / path[Long]("caseId") / "stages")
      .in(jsonBody[StageRunReport])
      .out(jsonBody[Long])
      .description("Record a finished (or failed) stage run")

  val workerUploadArtifact: Endpoint[String, (Long, ArtifactUpload), String, Long, Any] =
    worker.post
      .in("cases" / path[Long]("caseId") / "artifacts")
      .in(jsonBody[ArtifactUpload])
      .out(jsonBody[Long])
      .description("Attach a short-lived text artifact (excerpt, repro file) to a leased case")

  val workerSubmitDraft: Endpoint[String, (Long, DraftSubmission), String, Long, Any] =
    worker.post
      .in("cases" / path[Long]("caseId") / "drafts")
      .in(jsonBody[DraftSubmission])
      .out(jsonBody[Long])
      .description("Submit an issue / PR draft for admin approval; the case moves to awaiting-approval")

  val workerPublishableDrafts: Endpoint[String, Unit, String, List[DraftWithCase], Any] =
    worker.get
      .in("drafts" / "publishable")
      .out(jsonBody[List[DraftWithCase]])
      .description("Approved drafts whose content still matches the approved digest")

  val workerDraftPublished: Endpoint[String, (Long, DraftPublished), String, Unit, Any] =
    worker.post
      .in("drafts" / path[Long]("draftId") / "published")
      .in(jsonBody[DraftPublished])
      .description("Record the URL of a published draft (rejected if the content changed since approval)")

  val workerTracked: Endpoint[String, Unit, String, List[TriageCase], Any] =
    worker.get
      .in("tracked")
      .out(jsonBody[List[TriageCase]])
      .description("Cases whose outcome is tracked on GitHub or by later builds")

  val workerTracking: Endpoint[String, (Long, TrackingUpdate), String, Unit, Any] =
    worker.post
      .in("cases" / path[Long]("caseId") / "tracking")
      .in(jsonBody[TrackingUpdate])
      .description("Record a status change found by fix tracking (fixed, resolved, won't fix, duplicate)")

  val all: List[AnyEndpoint] = List(
    listSessions,
    getSession,
    getCase,
    baselineCandidates,
    listBuilds,
    listDrafts,
    workerCreateSession,
    workerLease,
    workerHeartbeat,
    workerUpdateCase,
    workerReportStage,
    workerUploadArtifact,
    workerSubmitDraft,
    workerPublishableDrafts,
    workerDraftPublished,
    workerTracked,
    workerTracking
  )
