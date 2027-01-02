package triage

import io.circe.parser.decode
import sttp.client4.*
import sttp.model.Uri
import sttp.tapir.client.sttp4.SttpClientInterpreter
import sttp.tapir.{Endpoint, PublicEndpoint}

import dashboard.api.TriageEndpoints
import dashboard.core.*

/** Client of the dashboard API: triage endpoints (shared Tapir contract) and build results */
final class DashboardClient(config: TriageConfig, backend: SyncBackend = DefaultSyncBackend()):

  private val baseUri: Uri = Uri.unsafeParse(config.dashboardUrl)
  private val interpreter = SttpClientInterpreter()

  private def call[I, O](e: PublicEndpoint[I, String, O, Any], input: I): O =
    interpreter.toClientThrowDecodeFailures(e, Some(baseUri), backend)(input) match
      case Right(value) => value
      case Left(err)    => throw DashboardError(err)

  private def secure[I, O](e: Endpoint[String, I, String, O, Any], input: I): O =
    if config.token.isEmpty then throw DashboardError("No worker token configured (TRIAGE_TOKEN or triage.dashboard.token)")
    interpreter.toSecureClientThrowDecodeFailures(e, Some(baseUri), backend)(config.token)(input) match
      case Right(value) => value
      case Left(err)    => throw DashboardError(err)

  // ==================== Public ====================

  def listSessions(limit: Int = 100): List[TriageSessionSummary] = call(TriageEndpoints.listSessions, Some(limit))
  def listBuilds(limit: Int = 300): List[BuildInfo] = call(TriageEndpoints.listBuilds, Some(limit))
  def getCase(id: Long): TriageEndpoints.CaseDetails = call(TriageEndpoints.getCase, id)

  /** Full build result (including logs) of a project in a build, if it was indexed */
  def buildResult(projectName: String, buildId: String): Option[BuildResult] =
    // The legacy org_repo form avoids an encoded slash inside a path segment
    val project = projectName.replace("/", "_")
    val request = basicRequest.get(baseUri.addPath("api", "v1", "projects", project, "builds", buildId))
    val response = request.send(backend)
    response.body match
      case Right(json)                     => Some(decode[BuildResult](json).fold(throw _, identity))
      case Left(_) if response.code.code == 404 => None
      case Left(err)                       => throw DashboardError(s"Build $projectName / $buildId: ${response.code} $err")

  /** Build history of a project (all Scala versions), used by fix tracking */
  def buildHistory(projectName: String): List[ProjectHistoryEntry] =
    val project = projectName.replace("/", "_")
    basicRequest.get(baseUri.addPath("api", "v1", "projects", project, "history")).send(backend).body match
      case Right(json) => decode[ProjectHistory](json).fold(throw _, _.entries)
      case Left(_)     => Nil

  // ==================== Worker ====================

  def createSession(request: CreateSessionRequest): TriageSessionSummary = secure(TriageEndpoints.workerCreateSession, request)

  def lease(caseId: Option[Long] = None): Option[LeasedCase] =
    secure(TriageEndpoints.workerLease, LeaseRequest(config.workerId, config.leaseSeconds, caseId))

  def getSession(id: Long): TriageEndpoints.SessionDetails = call(TriageEndpoints.getSession, id)

  def heartbeat(caseId: Long): Unit =
    secure(TriageEndpoints.workerHeartbeat, (caseId, LeaseRequest(config.workerId, config.leaseSeconds)))

  def update(caseId: Long, update: CaseUpdate): TriageCase = secure(TriageEndpoints.workerUpdateCase, (caseId, update))

  def reportStage(caseId: Long, report: StageRunReport): Long = secure(TriageEndpoints.workerReportStage, (caseId, report))

  def uploadArtifact(caseId: Long, stage: String, kind: String, name: String, content: String): Unit =
    secure(TriageEndpoints.workerUploadArtifact, (caseId, ArtifactUpload(config.workerId, stage, kind, name, content)))
    ()

  def submitDraft(caseId: Long, content: DraftContent): Long =
    secure(TriageEndpoints.workerSubmitDraft, (caseId, DraftSubmission(config.workerId, content)))

  def publishableDrafts(): List[DraftWithCase] = secure(TriageEndpoints.workerPublishableDrafts, ())

  def draftPublished(draft: TriageDraft, url: String, gistUrl: Option[String]): Unit =
    secure(TriageEndpoints.workerDraftPublished, (draft.id, DraftPublished(config.workerId, draft.digest, url, gistUrl)))

  def tracked(): List[TriageCase] = secure(TriageEndpoints.workerTracked, ())

  def track(caseId: Long, status: CaseStatus, trackedIssueUrl: Option[String], note: Option[String]): Unit =
    secure(TriageEndpoints.workerTracking, (caseId, TrackingUpdate(config.workerId, status, trackedIssueUrl, note)))

final case class DashboardError(message: String) extends RuntimeException(message)
