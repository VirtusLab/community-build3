package dashboard.auth

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import pdi.jwt.{JwtAlgorithm, JwtCirce, JwtClaim}

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class GitHubOAuthMiddlewareTest extends FunSuite:

  private val secret = "test-secret"

  private def token(login: String, isAdmin: Boolean): String =
    val claim = JwtClaim(
      subject = Some(login),
      expiration = Some(Instant.now().plusSeconds(3600).getEpochSecond)
    ) + ("name", "") + ("avatar_url", "") + ("is_admin", isAdmin)
    JwtCirce.encode(claim, secret, JwtAlgorithm.HS256)

  private def request(as: Option[(String, Boolean)]): Request[IO] =
    val req = Request[IO](Method.POST, uri"/admin/cache/clear")
    as.fold(req)((login, admin) => req.addCookie("auth_token", token(login, admin)))

  private class Fixture:
    val runs = AtomicInteger(0)
    val routes = GitHubOAuth.adminRequired(secret) { user =>
      { case POST -> Root / "admin" / "cache" / "clear" =>
        IO.delay(runs.incrementAndGet()) *> Ok(user.login)
      }
    }
    def status(req: Request[IO]): Option[Status] = routes.run(req).value.unsafeRunSync().map(_.status)

  test("unauthenticated request is rejected without running the handler"):
    val f = Fixture()
    assertEquals(f.status(request(None)), Some(Status.Unauthorized))
    assertEquals(f.runs.get(), 0)

  test("non-admin request is forbidden without running the handler"):
    val f = Fixture()
    assertEquals(f.status(request(Some("someone" -> false))), Some(Status.Forbidden))
    assertEquals(f.runs.get(), 0)

  test("admin request runs the handler with the real user"):
    val f = Fixture()
    val response = f.routes.run(request(Some("admin" -> true))).value.unsafeRunSync()
    assertEquals(response.map(_.status), Some(Status.Ok))
    assertEquals(response.map(_.as[String].unsafeRunSync()), Some("admin"))
    assertEquals(f.runs.get(), 1)

  test("requests that match no route fall through"):
    val f = Fixture()
    assertEquals(f.status(Request[IO](Method.GET, uri"/compare")), None)
