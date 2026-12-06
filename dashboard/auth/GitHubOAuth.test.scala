package dashboard.auth

import cats.effect.IO
import munit.FunSuite
import org.http4s.Request

class LocalAdminTest extends FunSuite:

  private val noOAuth = GitHubOAuth.Config("", "", "http://localhost:8080/auth/callback", "secret")

  override def afterEach(context: AfterEach): Unit = GitHubOAuth.disableLocalAdmin()

  test("local admin mode makes every request an admin"):
    assertEquals(GitHubOAuth.extractUser("secret", Request[IO]()), None)
    assert(GitHubOAuth.enableLocalAdmin("local-dev", noOAuth).isRight)
    assertEquals(GitHubOAuth.extractUser("secret", Request[IO]()).map(u => (u.login, u.isAdmin)), Some(("local-dev", true)))

  test("local admin mode is refused when GitHub OAuth is configured"):
    assert(GitHubOAuth.enableLocalAdmin("local-dev", noOAuth.copy(clientId = "prod-client")).isLeft)
    assert(!GitHubOAuth.localAdminMode)
    assertEquals(GitHubOAuth.extractUser("secret", Request[IO]()), None)
