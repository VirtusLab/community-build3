package dashboard.api

import cats.effect.IO
import cats.syntax.all.*
import java.time.Instant
import scribe.cats.{io => log}

import dashboard.core.*
import dashboard.data.{ElasticsearchClient, TriageRepository}

/** Service for triage sessions: creation from comparisons, baseline resolution and the worker protocol */
class TriageApi(esClient: ElasticsearchClient, comparisonApi: ComparisonApi, repo: TriageRepository):

  /** Baseline candidates for a target build (best first) */
  def baselineCandidates(targetBuildId: String): IO[Either[String, List[Baseline.Candidate]]] =
    esClient
      .listBuilds()
      .map: builds =>
        builds.find(_.buildId == targetBuildId) match
          case None         => Left(s"Unknown build id: $targetBuildId")
          case Some(target) => Right(Baseline.candidates(target, builds))

  /** Create (or reuse) a session comparing `targetBuildId` with an explicit or automatically resolved base */
  def createSession(
      request: CreateSessionRequest,
      trigger: SessionTrigger,
      createdBy: String
  ): IO[Either[String, TriageSessionSummary]] =
    esClient
      .listBuilds()
      .flatMap: builds =>
        def find(buildId: String) = builds.find(_.buildId == buildId).toRight(s"Unknown build id: $buildId")
        val resolved = for
          target <- find(request.targetBuildId)
          auto = Baseline.resolve(target, builds)
          base <- request.baseBuildId match
            case Some(baseId) => find(baseId)
            case None => auto.map(_.primary.build).toRight(s"No baseline found for ${target.buildId} (${target.scalaVersion})")
          secondary <- request.secondaryBaseBuildId match
            case Some(secondaryId) => find(secondaryId).map(Some(_))
            case None              => Right(auto.flatMap(_.secondary).map(_.build).filter(_.buildId != base.buildId))
        yield (target, base, secondary)

        resolved match
          case Left(err)                        => IO.pure(Left(err))
          case Right((target, base, secondary)) => createSessionFor(target, base, secondary, trigger, createdBy)

  private def createSessionFor(
      target: BuildInfo,
      base: BuildInfo,
      secondary: Option[BuildInfo],
      trigger: SessionTrigger,
      createdBy: String
  ): IO[Either[String, TriageSessionSummary]] =
    val session = TriageSession(
      id = 0,
      targetBuildId = target.buildId,
      targetScalaVersion = target.scalaVersion,
      baseBuildId = base.buildId,
      baseScalaVersion = base.scalaVersion,
      secondaryBaseBuildId = secondary.map(_.buildId),
      secondaryBaseScalaVersion = secondary.map(_.scalaVersion),
      trigger = trigger,
      createdBy = createdBy,
      createdAt = Instant.now()
    )
    def compareWith(baseBuild: BuildInfo) =
      comparisonApi.compare(CompareRequest(None, Some(baseBuild.buildId), None, Some(target.buildId)))

    (compareWith(base), secondary.traverse(compareWith)).parTupled
      .flatMap:
        case (Left(err), _)       => IO.pure(Left(err))
        case (_, Some(Left(err))) => IO.pure(Left(err))
        case (Right(comparison), secondaryComparison) =>
          val secondaryStatus = secondaryComparison.collect { case Right(c) => secondaryBaseStatuses(c) }
          for
            (sessionId, created) <- repo.createSession(session)
            newCases <- toNewCases(sessionId, comparison, secondaryStatus)
            inserted <- repo.insertCases(sessionId, newCases)
            _ <- log.info(
              s"Triage session $sessionId (${if created then "created" else "existing"}): " +
                s"${target.buildId} vs ${base.buildId}${secondary.fold("")(s => s" / ${s.buildId}")}, $inserted new cases"
            )
            summary <- repo.listSessions(limit = 200).map(_.find(_.session.id == sessionId))
          yield summary.toRight(s"Session $sessionId not found after creation")

  /** Status of each failing target project in the secondary base: passing | failing | absent */
  private def secondaryBaseStatuses(comparison: ComparisonResult): Map[String, String] =
    (comparison.newFailures ++ comparison.stillFailing).map: diff =>
      val status = diff.baseStatus match
        case Some(BuildStatus.Success) => "passing"
        case Some(BuildStatus.Failure) => "failing"
        case _                         => "absent"
      (diff.projectName: String) -> status
    .toMap

  private def toNewCases(
      sessionId: Long,
      comparison: ComparisonResult,
      secondaryStatus: Option[Map[String, String]]
  ): IO[List[TriageRepository.NewCase]] =
    val newFailures = comparison.newFailures.map(_ -> Novelty.New)
    val continuous = comparison.stillFailing.map(_ -> Novelty.Continuous)
    (newFailures ++ continuous).traverse: (diff, novelty) =>
      val priorCase =
        if novelty == Novelty.Continuous then repo.latestCaseForProject(diff.projectName, excludingSession = sessionId)
        else IO.pure(None)
      priorCase.map: prior =>
        TriageRepository.NewCase(
          projectName = diff.projectName,
          buildUrl = diff.buildURL,
          failureKind = FailureKind.fromReasons(diff.failureReasons),
          failureReasons = diff.failureReasons.map(_.toString),
          novelty = novelty,
          secondaryBaseStatus = secondaryStatus.map(_.getOrElse(diff.projectName, "absent")),
          priorCaseId = prior.map(_.id)
        )

  def listSessions(limit: Int): IO[List[TriageSessionSummary]] = repo.listSessions(limit)

  def getSession(id: Long): IO[Option[(TriageSession, List[TriageCase])]] =
    repo
      .getSession(id)
      .flatMap:
        case None          => IO.pure(None)
        case Some(session) => repo.listCases(id).map(cases => Some(session -> cases))

  def getCase(id: Long): IO[Option[TriageEndpoints.CaseDetails]] =
    repo
      .getCase(id)
      .flatMap:
        case None    => IO.pure(None)
        case Some(c) =>
          (repo.listStageRuns(id), repo.listArtifacts(id), repo.listDraftsForCase(id)).mapN: (runs, artifacts, drafts) =>
            Some(TriageEndpoints.CaseDetails(c, runs, artifacts, drafts))

  def listBuilds(limit: Int): IO[List[BuildInfo]] = esClient.listBuilds(limit.max(1).min(1000))

  def listDrafts(states: List[DraftState]): IO[List[DraftWithCase]] =
    repo
      .listDrafts(states)
      .flatMap(_.flatTraverse(d => repo.getCase(d.caseId).map(_.map(DraftWithCase(d, _)).toList)))

  def getDraft(id: Long): IO[Option[DraftWithCase]] =
    repo.getDraft(id).flatMap(_.flatTraverse(d => repo.getCase(d.caseId).map(_.map(DraftWithCase(d, _)))))

  def editDraft(id: Long, content: DraftContent, user: String): IO[Boolean] =
    repo.updateDraftContent(id, content, user, Instant.now())

  def approveDraft(id: Long, user: String): IO[Boolean] =
    repo.setDraftState(id, List(DraftState.AwaitingApproval), DraftState.Approved, user, Instant.now())

  def rejectDraft(id: Long, user: String): IO[Boolean] =
    repo.setDraftState(id, List(DraftState.AwaitingApproval, DraftState.Approved), DraftState.Rejected, user, Instant.now())

  def resetCase(id: Long, fresh: Boolean = false): IO[Boolean] = repo.resetCase(id, Instant.now(), fresh)

  /** Manual triage by an admin; returns the changed fields */
  def editCase(id: Long, edit: ManualCaseEdit, user: String): IO[Either[String, Map[String, (String, String)]]] =
    edit.errors match
      case Nil    => repo.editCase(id, edit, user, Instant.now()).map(_.toRight(s"Case $id not found"))
      case errors => IO.pure(Left(errors.mkString("; ")))

  def createWorkerToken(label: String, githubUser: String): IO[String] = repo.createWorkerToken(label, githubUser)

  // ==================== Worker protocol ====================

  def authenticateWorker(token: String): IO[Either[String, String]] =
    repo.validateWorkerToken(token).map(_.toRight("Invalid worker token"))

  def lease(request: LeaseRequest): IO[Either[String, Option[LeasedCase]]] =
    val leaseSeconds = request.leaseSeconds.max(60).min(4 * 3600)
    repo
      .leaseNext(request.workerId, leaseSeconds, Instant.now(), request.caseId)
      .flatMap:
        case None    => IO.pure(Right(None))
        case Some(c) =>
          (repo.getSession(c.sessionId), c.priorCaseId.flatTraverse(repo.getCase), repo.takeFreshStart(c.id)).mapN:
            (session, prior, fresh) =>
              session
                .toRight(s"Session ${c.sessionId} not found")
                .map(s => Some(LeasedCase(s, c, prior, fresh)))

  def heartbeat(caseId: Long, request: LeaseRequest): IO[Either[String, Unit]] =
    repo
      .heartbeat(caseId, request.workerId, request.leaseSeconds.max(60).min(4 * 3600), Instant.now())
      .map(ok => Either.cond(ok, (), s"Case $caseId is not leased by ${request.workerId}"))

  def updateCase(caseId: Long, update: CaseUpdate): IO[Either[String, TriageCase]] =
    repo
      .updateCase(caseId, update, Instant.now())
      .flatMap:
        case false => IO.pure(Left(s"Case $caseId is not leased by ${update.workerId}"))
        case true  => repo.getCase(caseId).map(_.toRight(s"Case $caseId not found"))

  private def withLease[A](caseId: Long, workerId: String)(action: TriageCase => IO[A]): IO[Either[String, A]] =
    repo
      .getCase(caseId)
      .flatMap:
        case Some(c) if c.leaseOwner.contains(workerId) => action(c).map(Right(_))
        case Some(_)                                    => IO.pure(Left(s"Case $caseId is not leased by $workerId"))
        case None                                       => IO.pure(Left(s"Case $caseId not found"))

  def reportStage(caseId: Long, report: StageRunReport): IO[Either[String, Long]] =
    withLease(caseId, report.workerId)(_ => repo.addStageRun(caseId, report))

  def uploadArtifact(caseId: Long, upload: ArtifactUpload): IO[Either[String, Long]] =
    withLease(caseId, upload.workerId)(_ => repo.addArtifact(caseId, upload, Instant.now()))

  def submitDraft(caseId: Long, submission: DraftSubmission): IO[Either[String, Long]] =
    withLease(caseId, submission.workerId): _ =>
      for
        draftId <- repo.insertDraft(caseId, submission.content, Instant.now())
        _ <- repo.updateCase(caseId, CaseUpdate(submission.workerId, status = Some(CaseStatus.AwaitingApproval)), Instant.now())
      yield draftId

  def publishableDrafts: IO[List[DraftWithCase]] =
    listDrafts(List(DraftState.Approved)).map(_.filter(_.draft.isPublishable))

  def draftPublished(draftId: Long, published: DraftPublished): IO[Either[String, Unit]] =
    repo
      .markDraftPublished(draftId, published.digest, published.publishedUrl, published.gistUrl, Instant.now())
      .flatMap: ok =>
        log.info(s"Draft $draftId published by ${published.workerId}: ${published.publishedUrl}").whenA(ok) *>
          IO.pure(Either.cond(ok, (), s"Draft $draftId is not approved for this content"))

  def listTracked: IO[List[TriageCase]] = repo.listTracked()

  def applyTracking(caseId: Long, update: TrackingUpdate): IO[Either[String, Unit]] =
    repo
      .applyTracking(caseId, update, Instant.now())
      .map(ok => Either.cond(ok, (), s"Case $caseId not found"))
