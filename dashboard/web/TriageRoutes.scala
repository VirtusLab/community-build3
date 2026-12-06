package dashboard.web

import cats.effect.IO
import cats.syntax.all.*
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.headers.{`Content-Type`, Location}
import sttp.tapir.server.http4s.Http4sServerInterpreter
import scribe.cats.{io => log}

import dashboard.api.{TriageApi, TriageEndpoints}
import dashboard.auth.GitHubOAuth
import dashboard.core.*
import dashboard.data.ElasticsearchClient

/** Routes of the triage section: JSON API (public + worker) and HTML pages */
object TriageRoutes:

  def apiRoutes(triageApi: TriageApi): HttpRoutes[IO] =
    val interpreter = Http4sServerInterpreter[IO]()
    def authenticated(token: String) = triageApi.authenticateWorker(token)

    List(
      interpreter.toRoutes(TriageEndpoints.listSessions.serverLogic(limit => triageApi.listSessions(limit.getOrElse(50)).map(Right(_)))),
      interpreter.toRoutes(TriageEndpoints.getSession.serverLogic: id =>
        triageApi.getSession(id).map(_.map(TriageEndpoints.SessionDetails.apply).toRight(s"Session $id not found"))),
      interpreter.toRoutes(TriageEndpoints.getCase.serverLogic(id => triageApi.getCase(id).map(_.toRight(s"Case $id not found")))),
      interpreter.toRoutes(TriageEndpoints.listBuilds.serverLogic(limit => triageApi.listBuilds(limit.getOrElse(200)).map(Right(_)))),
      interpreter.toRoutes(TriageEndpoints.listDrafts.serverLogic: state =>
        val id = state.getOrElse(DraftState.AwaitingApproval.id)
        DraftState.fromId(id) match
          case Some(st) => triageApi.listDrafts(List(st)).map(Right(_))
          case None     => IO.pure(Left(s"Unknown draft state: $id"))),
      interpreter.toRoutes(TriageEndpoints.baselineCandidates.serverLogic(triageApi.baselineCandidates)),
      interpreter.toRoutes(
        TriageEndpoints.workerCreateSession
          .serverSecurityLogic(authenticated)
          .serverLogic(user => request => triageApi.createSession(request, SessionTrigger.Scheduled, s"worker:$user"))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerLease.serverSecurityLogic(authenticated).serverLogic(_ => triageApi.lease)
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerHeartbeat
          .serverSecurityLogic(authenticated)
          .serverLogic(_ => (caseId, request) => triageApi.heartbeat(caseId, request))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerUpdateCase
          .serverSecurityLogic(authenticated)
          .serverLogic(_ => (caseId, update) => triageApi.updateCase(caseId, update))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerReportStage
          .serverSecurityLogic(authenticated)
          .serverLogic(_ => (caseId, report) => triageApi.reportStage(caseId, report))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerUploadArtifact
          .serverSecurityLogic(authenticated)
          .serverLogic(_ => (caseId, upload) => triageApi.uploadArtifact(caseId, upload))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerSubmitDraft
          .serverSecurityLogic(authenticated)
          .serverLogic(_ => (caseId, submission) => triageApi.submitDraft(caseId, submission))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerPublishableDrafts
          .serverSecurityLogic(authenticated)
          .serverLogic(_ => _ => triageApi.publishableDrafts.map(Right(_)))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerDraftPublished
          .serverSecurityLogic(authenticated)
          .serverLogic(_ => (draftId, published) => triageApi.draftPublished(draftId, published))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerTracked.serverSecurityLogic(authenticated).serverLogic(_ => _ => triageApi.listTracked.map(Right(_)))
      ),
      interpreter.toRoutes(
        TriageEndpoints.workerTracking
          .serverSecurityLogic(authenticated)
          .serverLogic(_ => (caseId, update) => triageApi.applyTracking(caseId, update))
      )
    ).reduce(_ <+> _)

  def pageRoutes(triageApi: TriageApi, esClient: ElasticsearchClient, jwtSecret: String): HttpRoutes[IO] =
    def html(content: String) = Ok(content, `Content-Type`(MediaType.text.html))
    def redirect(to: String) = SeeOther(Location(Uri.unsafeFromString(Templates.basePath + to)))
    def isAdmin(req: Request[IO]) = GitHubOAuth.extractUser(jwtSecret, req).exists(_.isAdmin)
    val adminOnly = Forbidden("<div class='text-red-600 p-2'>Admin access required</div>", `Content-Type`(MediaType.text.html))

    /** Explicit build id, or the most recent build of the given Scala version */
    def buildIdFrom(form: UrlForm, prefix: String): IO[Option[String]] =
      form.getFirst(s"${prefix}BuildId").filter(_.nonEmpty) match
        case some @ Some(_) => IO.pure(some)
        case None           =>
          form.getFirst(s"${prefix}ScalaVersion").filter(_.nonEmpty).flatTraverse(v => esClient.listBuildIds(Some(v)).map(_.headOption))

    def nonEmpty(form: UrlForm, name: String): Option[String] = form.getFirst(name).map(_.trim).filter(_.nonEmpty)

    /** Manual edit from form fields; absent fields keep their current value, empty text fields are cleared */
    def editFromForm(current: TriageCase, form: UrlForm): Either[String, ManualCaseEdit] =
      val base = ManualCaseEdit.from(current)
      def enumField[E](name: String, parse: String => Option[E], fallback: E): Either[String, E] =
        form.getFirst(name) match
          case None        => Right(fallback)
          case Some(value) => parse(value).toRight(s"Invalid $name: $value")
      def text(name: String, fallback: Option[String]): Option[String] =
        if form.getFirst(name).isDefined then nonEmpty(form, name) else fallback
      for
        status <- enumField("status", CaseStatus.fromId, base.status)
        category <- enumField("category", TriageCategory.fromId, base.category)
        kind <- enumField("failureKind", FailureKind.fromId, base.failureKind)
        novelty <- enumField("novelty", Novelty.fromId, base.novelty)
        rung <- enumField("reproRung", _.toIntOption, base.reproRung)
      yield ManualCaseEdit(
        status, category, kind, novelty,
        summary = text("summary", base.summary).map(_.replace("\r\n", "\n")),
        reproRung = rung,
        issueUrl = text("issueUrl", base.issueUrl),
        trackedIssueUrl = text("trackedIssueUrl", base.trackedIssueUrl),
        prUrl = text("prUrl", base.prUrl)
      )

    def applyEdit(caseId: Long, req: Request[IO], user: GitHubOAuth.User): IO[Either[String, Map[String, (String, String)]]] =
      for
        form <- req.as[UrlForm]
        current <- triageApi.getCase(caseId).map(_.map(_.triageCase))
        result <- current.toRight(s"Case $caseId not found").flatMap(editFromForm(_, form)) match
          case Left(err)   => IO.pure(Left(err))
          case Right(edit) => triageApi.editCase(caseId, edit, user.login)
        _ <- result.fold(_ => IO.unit, changes => log.info(s"Admin ${user.login}: edited case $caseId: ${changes.keys.mkString(", ")}").whenA(changes.nonEmpty))
      yield result

    HttpRoutes.of[IO] {
      case req @ GET -> Root / "triage" =>
        val admin = isAdmin(req)
        for
          sessions <- triageApi.listSessions(limit = 100)
          builds <- if admin then esClient.listBuilds(limit = 60) else IO.pure(Nil)
          response <- html(TriagePages.sessionsPage(sessions, builds, admin, flash = None))
        yield response

      case req @ GET -> Root / "triage" / "sessions" / LongVar(sessionId) =>
        triageApi
          .getSession(sessionId)
          .flatMap:
            case Some((session, cases)) =>
              html(TriagePages.sessionPage(session, cases, TriagePages.CaseFilters.fromParams(req.params), isAdmin(req)))
            case None => NotFound(s"Triage session $sessionId not found")

      case req @ GET -> Root / "triage" / "cases" / LongVar(caseId) =>
        triageApi
          .getCase(caseId)
          .flatMap:
            case None          => NotFound(s"Triage case $caseId not found")
            case Some(details) =>
              val c = details.triageCase
              for
                sessionDetails <- triageApi.getSession(c.sessionId)
                prior <- c.priorCaseId.flatTraverse(id => triageApi.getCase(id).map(_.map(_.triageCase)))
                response <- sessionDetails match
                  case Some((session, _)) =>
                    val notice = req.params.get("saved").map(n => if n == "0" then "No changes" else s"Saved $n change(s)")
                    html(TriagePages.casePage(session, details, prior, isAdmin(req), notice))
                  case None               => NotFound(s"Triage session ${c.sessionId} not found")
              yield response

      // Pending regression reports and pull requests
      case req @ GET -> Root / "triage" / "drafts" =>
        val state = req.params.get("state").flatMap(DraftState.fromId).getOrElse(DraftState.AwaitingApproval)
        triageApi.listDrafts(List(state)).flatMap(drafts => html(TriagePages.draftsPage(drafts, state)))

      case req @ GET -> Root / "triage" / "drafts" / LongVar(draftId) =>
        triageApi
          .getDraft(draftId)
          .flatMap:
            case Some(draft) => html(TriagePages.draftPage(draft, isAdmin(req), saved = req.params.contains("saved")))
            case None        => NotFound(s"Draft $draftId not found")

      // Edit / approve / reject a draft - admin only. Editing invalidates a previous approval.
      case req @ POST -> Root / "triage" / "drafts" / LongVar(draftId) / action =>
        GitHubOAuth.extractUser(jwtSecret, req) match
          case Some(user) if user.isAdmin =>
            val result = action match
              case "approve" => triageApi.approveDraft(draftId, user.login).map(_ -> "")
              case "reject"  => triageApi.rejectDraft(draftId, user.login).map(_ -> "")
              case "edit"    =>
                for
                  form <- req.as[UrlForm]
                  existing <- triageApi.getDraft(draftId)
                  ok <- existing match
                    case None        => IO.pure(false)
                    case Some(draft) =>
                      val old = draft.draft.content
                      val files = old.files.zipWithIndex.map: (file, idx) =>
                        file.copy(content = form.getFirst(s"file_$idx").getOrElse(file.content).replace("\r\n", "\n"))
                      val content = old.copy(
                        title = form.getFirst("title").filter(_.trim.nonEmpty).getOrElse(old.title),
                        body = form.getFirst("body").getOrElse(old.body).replace("\r\n", "\n"),
                        labels = form.getFirst("labels").map(_.split(",").map(_.trim).filter(_.nonEmpty).toList).getOrElse(old.labels),
                        files = files
                      )
                      triageApi.editDraft(draftId, content, user.login)
                yield ok -> "?saved=1"
              case other => IO.raiseError(IllegalArgumentException(s"Unknown draft action: $other"))
            result.attempt.flatMap:
              case Right((true, suffix)) =>
                log.info(s"Admin ${user.login}: $action draft $draftId") *> redirect(s"/triage/drafts/$draftId$suffix")
              case Right((false, _)) => Conflict(s"Draft $draftId cannot be changed in its current state")
              case Left(err)         => BadRequest(err.getMessage)
          case _ => adminOnly

      // Create a session from the triage page or the compare page - admin only
      case req @ POST -> Root / "triage" / "sessions" =>
        GitHubOAuth.extractUser(jwtSecret, req) match
          case Some(user) if user.isAdmin =>
            for
              form <- req.as[UrlForm]
              target <- buildIdFrom(form, "target")
              base <- buildIdFrom(form, "base")
              response <- target match
                case None           => BadRequest("Target build is required")
                case Some(targetId) =>
                  triageApi
                    .createSession(CreateSessionRequest(targetId, base), SessionTrigger.Manual, user.login)
                    .flatMap:
                      case Right(summary) =>
                        log.info(s"Admin ${user.login}: triage session ${summary.session.id} for $targetId") *>
                          redirect(s"/triage/sessions/${summary.session.id}")
                      case Left(err) => BadRequest(s"Cannot create triage session: $err")
            yield response
          case _ => adminOnly

      // Manual triage: full form on the case page
      case req @ POST -> Root / "triage" / "cases" / LongVar(caseId) / "edit" =>
        GitHubOAuth.extractUser(jwtSecret, req) match
          case Some(user) if user.isAdmin =>
            applyEdit(caseId, req, user).flatMap:
              case Right(changes) => redirect(s"/triage/cases/$caseId?saved=${changes.size}")
              case Left(err)      => BadRequest(s"Cannot update case $caseId: $err")
          case _ => adminOnly

      // Manual triage: single field edited inline in the session table (htmx)
      case req @ POST -> Root / "triage" / "cases" / LongVar(caseId) / "field" =>
        GitHubOAuth.extractUser(jwtSecret, req) match
          case Some(user) if user.isAdmin =>
            applyEdit(caseId, req, user).flatMap:
              case Right(changes) => html(TriagePages.inlineSaved(changes.nonEmpty))
              case Left(err)      => Ok(TriagePages.inlineError(err), `Content-Type`(MediaType.text.html))
          case _ => adminOnly

      case req @ POST -> Root / "triage" / "cases" / LongVar(caseId) / "reset" =>
        GitHubOAuth.extractUser(jwtSecret, req) match
          case Some(user) if user.isAdmin =>
            for
              form <- req.as[UrlForm]
              fresh = form.getFirst("fresh").contains("true")
              _ <- log.info(s"Admin ${user.login}: re-triage case $caseId${if fresh then " from scratch" else ""}")
              _ <- triageApi.resetCase(caseId, fresh)
              response <- redirect(s"/triage/cases/$caseId")
            yield response
          case _ => adminOnly

      case req @ POST -> Root / "triage" / "tokens" =>
        GitHubOAuth.extractUser(jwtSecret, req) match
          case Some(user) if user.isAdmin =>
            for
              form <- req.as[UrlForm]
              label = form.getFirst("label").filter(_.nonEmpty).getOrElse("worker")
              token <- triageApi.createWorkerToken(label, user.login)
              _ <- log.info(s"Admin ${user.login}: created worker token '$label'")
              sessions <- triageApi.listSessions(limit = 100)
              builds <- esClient.listBuilds(limit = 60)
              flash = s"Worker token '$label' (copy it now, it will not be shown again): $token"
              response <- html(TriagePages.sessionsPage(sessions, builds, isAdmin = true, flash = Some(flash)))
            yield response
          case _ => adminOnly
    }
