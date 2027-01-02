package dashboard.web

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import java.nio.file.Files
import java.time.Instant
import munit.FunSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.headers.Authorization
import org.http4s.implicits.*

import dashboard.SqliteConfig
import dashboard.api.{ComparisonApi, TriageApi}
import dashboard.core.*
import dashboard.core.BuildInfo
import dashboard.data.{ElasticsearchClient, TriageRepository}

/** Session creation and the worker protocol, end to end over HTTP with a fake build index */
class TriageRoutesTest extends FunSuite:

  private val t0 = Instant.parse("2026-11-01T00:00:00Z")

  private def result(project: String, buildId: String, version: String, status: BuildStatus, failure: Boolean) =
    val task = TaskResult(if failure then TaskStatus.Failed else TaskStatus.Success)
    BuildResult(
      ProjectName.unsafeApply(project), "1.0", version, buildId, BuildTool.Sbt, status, s"https://ci/$project/$buildId", t0,
      List(ModuleSummary("core", task, TaskResult(TaskStatus.Success), TestResult(TaskStatus.Success), TaskResult(TaskStatus.Skipped), TaskResult(TaskStatus.Skipped))),
      Some(s"[error] log of $project")
    )

  private val release = "3.8.1"
  private val lastWeek = "scheduled_3.8.2-RC1-bin-20261024-aaaaaaa-NIGHTLY"
  private val thisWeek = "scheduled_3.8.2-RC1-bin-20261031-bbbbbbb-NIGHTLY"
  private val results = Map(
    release -> List(result("a/new", release, "3.8.1", BuildStatus.Success, false), result("b/old", release, "3.8.1", BuildStatus.Success, false)),
    lastWeek -> List(result("a/new", lastWeek, "3.8.2-RC1-bin-20261024-aaaaaaa-NIGHTLY", BuildStatus.Success, false), result("b/old", lastWeek, "3.8.2-RC1-bin-20261024-aaaaaaa-NIGHTLY", BuildStatus.Failure, true)),
    thisWeek -> List(result("a/new", thisWeek, "3.8.2-RC1-bin-20261031-bbbbbbb-NIGHTLY", BuildStatus.Failure, true), result("b/old", thisWeek, "3.8.2-RC1-bin-20261031-bbbbbbb-NIGHTLY", BuildStatus.Failure, true))
  )

  private object FakeEs extends ElasticsearchClient:
    def validateConnection() = IO.unit
    def getBuildsByScalaVersion(scalaVersion: String) = IO.pure(results.values.flatten.filter(_.scalaVersion == scalaVersion).toList)
    def getBuildsByBuildId(buildId: String) = IO.pure(results.getOrElse(buildId, Nil))
    def getProjectHistory(projectName: ProjectName) = IO.pure(Nil)
    def getFailureStreakInfo(projectName: ProjectName) = IO.pure(None)
    def getBuildDetails(projectName: ProjectName, buildId: String) = IO.pure(results.getOrElse(buildId, Nil).find(_.projectName == projectName))
    def getLatestBuilds() = IO.pure(Nil)
    def listAllProjects() = IO.pure(ProjectsList(Nil, 0, 0, 0))
    def listScalaVersions() = IO.pure(Nil)
    def listBuildIds(scalaVersion: Option[String]) = IO.pure(results.keys.toList)
    def listBuilds(limit: Int) = IO.pure(
      List(
        BuildInfo(thisWeek, "3.8.2-RC1-bin-20261031-bbbbbbb-NIGHTLY", t0.plusSeconds(7 * 86400), 2),
        BuildInfo(lastWeek, "3.8.2-RC1-bin-20261024-aaaaaaa-NIGHTLY", t0, 2),
        BuildInfo(release, release, t0.minusSeconds(86400), 2)
      )
    )

  private val fixture = FunFixture[(HttpApp[IO], String)](
    setup = _ =>
      val db = Files.createTempFile("triage-routes", ".db").toString
      val repo = TriageRepository.resource(SqliteConfig(db)).allocated.unsafeRunSync()._1
      val api = TriageApi(FakeEs, ComparisonApi(FakeEs), repo)
      val token = repo.createWorkerToken("test", "admin").unsafeRunSync()
      (TriageRoutes.apiRoutes(api).orNotFound, token),
    teardown = _ => ()
  )

  private def send(app: HttpApp[IO], req: Request[IO]): (Status, Json) =
    val response = app.run(req).unsafeRunSync()
    val body = response.as[String].unsafeRunSync()
    (response.status, io.circe.parser.parse(body).getOrElse(Json.fromString(body)))

  private def post(path: Uri, token: String, body: Json) =
    Request[IO](Method.POST, path)
      .withEntity(body)
      .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))

  fixture.test("worker creates a session with automatic baselines and leases new failures first"):
    (app, token) =>
      val (status, summary) = send(app, post(uri"/api/v1/triage/worker/sessions", token, Json.obj("targetBuildId" -> thisWeek.asJson)))
      assertEquals(status, Status.Ok, summary.noSpaces)
      val session = summary.hcursor.downField("session")
      assertEquals(session.get[String]("baseBuildId"), Right(lastWeek))
      assertEquals(session.get[String]("secondaryBaseBuildId"), Right(release))
      assertEquals(summary.hcursor.get[Int]("totalCases"), Right(2))

      val (_, leased) = send(app, post(uri"/api/v1/triage/worker/lease", token, LeaseRequest("w1", 600).asJson))
      val first = decode[LeasedCase](leased.noSpaces).fold(throw _, identity)
      assertEquals(first.triageCase.projectName, "a/new")
      assertEquals(first.triageCase.novelty, Novelty.New)
      assertEquals(first.triageCase.secondaryBaseStatus, Some("passing"), "passed in the 3.8.1 release")

      val (_, second) = send(app, post(uri"/api/v1/triage/worker/lease", token, LeaseRequest("w2", 600).asJson))
      assertEquals(decode[LeasedCase](second.noSpaces).map(_.triageCase.novelty), Right(Novelty.Continuous))

  fixture.test("worker endpoints require a valid token and the lease"):
    (app, token) =>
      val (unauthorized, _) = send(app, post(uri"/api/v1/triage/worker/lease", "nope", LeaseRequest("w1", 600).asJson))
      assertNotEquals(unauthorized, Status.Ok)

      send(app, post(uri"/api/v1/triage/worker/sessions", token, Json.obj("targetBuildId" -> thisWeek.asJson)))
      val (_, leased) = send(app, post(uri"/api/v1/triage/worker/lease", token, LeaseRequest("w1", 600).asJson))
      val caseId = decode[LeasedCase](leased.noSpaces).fold(throw _, identity).triageCase.id
      val update = Request[IO](Method.PATCH, Uri.unsafeFromString(s"/api/v1/triage/worker/cases/$caseId"))
        .withEntity(CaseUpdate("someone-else", status = Some(CaseStatus.Flaky)).asJson)
        .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))
      assertNotEquals(send(app, update)._1, Status.Ok)

      val content = DraftContent(DraftKind.Issue, "scala/scala3", "t", "b", Nil, Nil, None)
      val (draftStatus, _) = send(app, post(Uri.unsafeFromString(s"/api/v1/triage/worker/cases/$caseId/drafts"), token, DraftSubmission("w1", content).asJson))
      assertEquals(draftStatus, Status.Ok)
      val (_, details) = send(app, Request[IO](Method.GET, Uri.unsafeFromString(s"/api/v1/triage/cases/$caseId")))
      assertEquals(details.hcursor.downField("triageCase").get[String]("status"), Right("awaiting-approval"))
      // Not approved yet - nothing to publish
      val (_, publishable) = send(app, Request[IO](Method.GET, uri"/api/v1/triage/worker/drafts/publishable").putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token))))
      assertEquals(publishable, Json.arr())
