package triage

import io.circe.Json
import io.circe.parser.parse
import scala.concurrent.duration.*

final case class WorkflowRun(id: Long, title: String, status: String, conclusion: Option[String], url: String):
  def completed: Boolean = status == "completed"
  def succeeded: Boolean = conclusion.contains("success")

/** State of a GitHub issue or pull request relevant for fix tracking */
final case class IssueState(
    url: String,
    state: String, // open | closed
    stateReason: Option[String], // completed | not_planned | duplicate | reopened
    isPullRequest: Boolean,
    merged: Boolean
)

/** GitHub access through the operator's local `gh` CLI. Only the worker uses it - agents never do. */
final class GitHub(config: TriageConfig):

  private def gh(args: String*): String = Proc.runOrThrow("gh" +: args, config.communityBuild, 5.minutes)

  private def json(args: String*): Json = parse(gh(args*)).fold(throw _, identity)

  // ==================== Workflows ====================

  /** Dispatch a workflow and return its run, located by the unique run name it produces */
  def dispatch(repo: String, workflow: String, ref: String, inputs: Map[String, String], runName: String): WorkflowRun =
    val fields = inputs.toList.flatMap((k, v) => List("-f", s"$k=$v"))
    gh(List("workflow", "run", workflow, "-R", repo, "--ref", ref) ++ fields*)
    // The run shows up asynchronously
    val deadline = System.currentTimeMillis() + 3.minutes.toMillis
    def find(): WorkflowRun =
      findRun(repo, workflow, runName) match
        case Some(run) => run
        case None if System.currentTimeMillis() < deadline =>
          Thread.sleep(10.seconds.toMillis)
          find()
        case None => throw RuntimeException(s"Dispatched $workflow but run '$runName' did not appear")
    find()

  def findRun(repo: String, workflow: String, runName: String): Option[WorkflowRun] =
    json("run", "list", "-R", repo, "-w", workflow, "-L", "100", "--json", "databaseId,displayTitle,status,conclusion,url").asArray
      .getOrElse(Vector.empty)
      .map(parseRun)
      .find(_.title == runName)

  def run(repo: String, id: Long): WorkflowRun =
    parseRun(json("run", "view", id.toString, "-R", repo, "--json", "databaseId,displayTitle,status,conclusion,url"))

  def awaitRun(repo: String, id: Long, timeout: FiniteDuration, poll: FiniteDuration = 1.minute): WorkflowRun =
    val deadline = System.currentTimeMillis() + timeout.toMillis
    def loop(): WorkflowRun =
      val current = run(repo, id)
      if current.completed || System.currentTimeMillis() > deadline then current
      else
        Thread.sleep(poll.toMillis)
        loop()
    loop()

  /** Commit a GitHub Actions build ran on, from a run or job URL of the community build */
  def runCommit(buildUrl: String): Option[String] =
    GitHub.parseRunUrl(buildUrl).flatMap: (repo, runId) =>
      scala.util.Try(json("api", s"repos/$repo/actions/runs/$runId").hcursor.get[String]("head_sha").toOption).toOption.flatten

  def anyRunInProgress(repo: String, workflows: List[String]): Boolean =
    workflows.exists: workflow =>
      List("in_progress", "queued").exists: status =>
        json("run", "list", "-R", repo, "-w", workflow, "-s", status, "-L", "1", "--json", "databaseId").asArray.exists(_.nonEmpty)

  def downloadArtifact(repo: String, runId: Long, name: String, into: os.Path): Boolean =
    os.makeDir.all(into)
    Proc.run(Seq("gh", "run", "download", runId.toString, "-R", repo, "-n", name, "-D", into.toString), config.communityBuild).ok

  private def parseRun(j: Json): WorkflowRun =
    val c = j.hcursor
    WorkflowRun(
      id = c.get[Long]("databaseId").fold(throw _, identity),
      title = c.get[String]("displayTitle").getOrElse(""),
      status = c.get[String]("status").getOrElse(""),
      conclusion = c.get[String]("conclusion").toOption.filter(_.nonEmpty),
      url = c.get[String]("url").getOrElse("")
    )

  // ==================== Publication (after approval only) ====================

  def createGist(description: String, files: List[(String, String)], public: Boolean, dir: os.Path): String =
    os.remove.all(dir)
    os.makeDir.all(dir)
    files.foreach((name, content) => os.write.over(dir / name, content))
    val visibility = if public then List("--public") else Nil
    gh(List("gist", "create", "-d", description) ++ visibility ++ files.map((name, _) => (dir / name).toString)*).trim.linesIterator.toList.last

  /** Create an issue; labels are best effort since non-collaborators cannot set them */
  def createIssue(repo: String, title: String, body: String, labels: List[String], dir: os.Path): String =
    os.makeDir.all(dir)
    val bodyFile = dir / "issue-body.md"
    os.write.over(bodyFile, body)
    val base = List("issue", "create", "-R", repo, "--title", title, "--body-file", bodyFile.toString)
    val withLabels = labels.flatMap(l => List("--label", l))
    val attempt = Proc.run("gh" +: (base ++ withLabels), config.communityBuild)
    val output =
      if attempt.ok then attempt.output
      else
        scribe.warn(s"Creating issue with labels failed, retrying without: ${Proc.tail(attempt.output, 3)}")
        gh(base*)
    output.trim.linesIterator.toList.last

  def createPullRequest(repo: String, head: String, base: String, title: String, body: String, dir: os.Path): String =
    os.makeDir.all(dir)
    val bodyFile = dir / "pr-body.md"
    os.write.over(bodyFile, body)
    gh("pr", "create", "-R", repo, "--head", head, "--base", base, "--title", title, "--body-file", bodyFile.toString).trim.linesIterator.toList.last

  /** Find an issue created earlier by the publisher for the same draft (idempotent retries) */
  def findIssueByMarker(repo: String, marker: String): Option[String] =
    json("issue", "list", "-R", repo, "--state", "all", "--search", s"\"$marker\" in:body", "--json", "url", "-L", "1").asArray
      .flatMap(_.headOption)
      .flatMap(_.hcursor.get[String]("url").toOption)

  def findPullRequestByHead(repo: String, head: String): Option[String] =
    json("pr", "list", "-R", repo, "--head", head, "--state", "all", "--json", "url", "-L", "1").asArray
      .flatMap(_.headOption)
      .flatMap(_.hcursor.get[String]("url").toOption)

  /** Title, state, labels, body and comments of an issue as markdown (read-only), for agents without GitHub access */
  def issueMarkdown(repo: String, number: Int): Option[String] =
    scala.util.Try:
      val c = json("issue", "view", number.toString, "-R", repo, "--json", "title,state,stateReason,labels,body,comments,url").hcursor
      val labels = c.downField("labels").as[List[Json]].getOrElse(Nil).flatMap(_.hcursor.get[String]("name").toOption)
      val comments = c.downField("comments").as[List[Json]].getOrElse(Nil).map: comment =>
        val cc = comment.hcursor
        s"### Comment by ${cc.downField("author").get[String]("login").getOrElse("?")}\n\n${cc.get[String]("body").getOrElse("")}"
      s"""# #$number ${c.get[String]("title").getOrElse("")}
         |
         |${c.get[String]("url").getOrElse("")} - ${c.get[String]("state").getOrElse("")}${c.get[String]("stateReason").toOption.filter(_.nonEmpty).fold("")(r => s" ($r)")} - labels: ${labels.mkString(", ")}
         |
         |${c.get[String]("body").getOrElse("")}
         |
         |${comments.mkString("\n\n")}
         |""".stripMargin
    .toOption

  /** Labels defined in a repository, None when they cannot be listed */
  def labels(repo: String): Option[Set[String]] =
    scala.util.Try(json("label", "list", "-R", repo, "--limit", "1000", "--json", "name").asArray.toVector.flatten.flatMap(_.hcursor.get[String]("name").toOption).toSet).toOption

  // ==================== Fix tracking ====================

  def issueState(url: String): Option[IssueState] =
    GitHub.parseIssueUrl(url).map: (repo, number) =>
      val issue = json("api", s"repos/$repo/issues/$number").hcursor
      val isPr = issue.downField("pull_request").succeeded
      val merged = isPr && json("api", s"repos/$repo/pulls/$number").hcursor.get[Boolean]("merged").getOrElse(false)
      IssueState(
        url = url,
        state = issue.get[String]("state").getOrElse("open"),
        stateReason = issue.get[String]("state_reason").toOption.filter(_.nonEmpty),
        isPullRequest = isPr,
        merged = merged
      )

  /** Was the issue closed by (or cross-referenced from) a merged pull request? */
  def closedByMergedPullRequest(url: String): Boolean =
    GitHub.parseIssueUrl(url).exists: (repo, number) =>
      val events = gh("api", "--paginate", s"repos/$repo/issues/$number/timeline", "--jq", ".[] | tojson")
        .linesIterator
        .flatMap(parse(_).toOption)
        .toList
      val referencedByMergedPr = events.exists: e =>
        val c = e.hcursor
        c.get[String]("event").contains("cross-referenced") &&
        c.downField("source").downField("issue").downField("pull_request").get[String]("merged_at").isRight
      val closedByCommit =
        events.exists(e => e.hcursor.get[String]("event").contains("closed") && e.hcursor.get[String]("commit_id").isRight)
      referencedByMergedPr || closedByCommit

  /** Target of a duplicate: "Duplicate of #123" in comments, as written by GitHub's duplicate tooling */
  def duplicateTarget(url: String): Option[String] =
    GitHub.parseIssueUrl(url).flatMap: (repo, _) =>
      val comments = gh("api", "--paginate", s"${GitHub.apiPath(url)}/comments", "--jq", ".[].body")
      GitHub.parseDuplicateOf(comments, repo)

  /** Issues of the compiler repository updated since the given ISO timestamp, as JSON objects */
  def issuesSince(repo: String, since: Option[String]): Iterator[Json] =
    val sinceArg = since.toList.flatMap(s => List("-f", s"since=$s"))
    val args = List("api", "-X", "GET", "--paginate", s"repos/$repo/issues", "-f", "state=all", "-f", "per_page=100") ++
      sinceArg ++ List("--jq", ".[] | tojson")
    Proc.runOrThrow("gh" +: args, config.communityBuild, 60.minutes).linesIterator.flatMap(parse(_).toOption)

object GitHub:
  /** Classic token scopes that allow writing; fine-grained tokens report no scopes */
  private val WriteScopes = Set("repo", "public_repo", "workflow", "gist", "delete_repo", "write:packages", "write:discussion", "write:org", "write:repo_hook")

  def writeScopes(scopesHeader: String): List[String] =
    scopesHeader.split(",").map(_.trim).filter(_.nonEmpty).filter(s => WriteScopes.contains(s) || s.startsWith("admin:") || s.startsWith("write:")).toList

  /** Accept a token for agents only when it is valid and carries no write scopes */
  def verifyReadOnlyToken(token: String): Either[String, Unit] =
    import java.net.http.{HttpClient, HttpRequest, HttpResponse}
    scala.util.Try {
      val request = HttpRequest.newBuilder(java.net.URI.create("https://api.github.com/rate_limit"))
        .header("Authorization", s"Bearer $token")
        .header("Accept", "application/vnd.github+json")
        .build()
      HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding())
    }.toEither.left.map(e => s"cannot reach GitHub: ${e.getMessage}").flatMap: response =>
      val scopes = response.headers().firstValue("x-oauth-scopes").orElse("")
      if response.statusCode() != 200 then Left(s"GitHub rejected the token (HTTP ${response.statusCode()})")
      else
        writeScopes(scopes) match
          case Nil    => Right(())
          case unsafe => Left(s"the token has write scopes (${unsafe.mkString(", ")}) - create one without permissions")

  private val IssueUrl = """https://github\.com/([^/]+/[^/]+)/(?:issues|pull)/(\d+).*""".r

  def parseIssueUrl(url: String): Option[(String, Int)] = url match
    case IssueUrl(repo, number) => Some(repo -> number.toInt)
    case _                      => None

  private val RunUrl = """https://github\.com/([^/]+/[^/]+)/actions/runs/(\d+).*""".r

  def parseRunUrl(url: String): Option[(String, Long)] = url match
    case RunUrl(repo, runId) => Some(repo -> runId.toLong)
    case _                   => None

  def apiPath(url: String): String = parseIssueUrl(url).fold(url)((repo, n) => s"repos/$repo/issues/$n")

  private val DuplicateOf = """(?i)duplicate of\s+(?:https://github\.com/([^/\s]+/[^/\s]+)/issues/|#)(\d+)""".r

  def parseDuplicateOf(text: String, defaultRepo: String): Option[String] =
    DuplicateOf.findAllMatchIn(text).toList.lastOption.map: m =>
      val repo = Option(m.group(1)).getOrElse(defaultRepo)
      s"https://github.com/$repo/issues/${m.group(2)}"
