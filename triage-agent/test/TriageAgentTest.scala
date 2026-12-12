package triage

import com.typesafe.config.ConfigFactory
import java.time.Instant
import munit.FunSuite
import scala.concurrent.duration.*
import sttp.client4.testing.SyncBackendStub

import dashboard.core.*

class EquivalenceTest extends FunSuite:

  private val ciCrash =
    """[error] ## Exception when compiling 12 sources to /build/target/classes
      |[error] java.lang.AssertionError: assertion failed: missing outer accessor in class Foo
      |[error] dotty.tools.dotc.transform.ExplicitOuter$.outer(ExplicitOuter.scala:123)
      |[error]   while compiling: /build/src/main/scala/foo/Foo.scala
      |[error]     during phase: explicitOuter""".stripMargin

  test("minimized crash with renamed identifiers is the same failure"):
    val repro =
      """Exception in thread "main" java.lang.AssertionError: assertion failed: missing outer accessor in class A
        |  while compiling: test.scala
        |    during phase: explicitOuter""".stripMargin
    assertEquals(Equivalence.compare(ciCrash, repro).verdict, Equivalence.Verdict.Same)

  test("colored scala-cli output with a `|` gutter matches the sbt log of the same crash"):
    val sbt = "[error]    | java.lang.NoSuchMethodError: 'dotty.tools.dotc.config.ScalaSettings dotty.tools.dotc.core.Contexts$Context.settings()'"
    val scalaCli =
      "\u001b[31m   |\u001b[0mException occurred while executing macro expansion.\n" +
        "\u001b[31m   |\u001b[0mjava.lang.NoSuchMethodError: 'dotty.tools.dotc.config.ScalaSettings dotty.tools.dotc.core.Contexts$Context.settings()'"
    assertEquals(Equivalence.compare(sbt, scalaCli).verdict, Equivalence.Verdict.Same)

  test("a different exception is a different failure"):
    val other = "[error] java.lang.ClassCastException: class A cannot be cast to class B"
    assertEquals(Equivalence.compare(ciCrash, other).verdict, Equivalence.Verdict.Different)

  test("same crash in a different phase needs a judgement"):
    val otherPhase = ciCrash.replace("explicitOuter", "erasure")
    assertEquals(Equivalence.compare(ciCrash, otherPhase).verdict, Equivalence.Verdict.Unclear)

  test("error codes identify compile errors regardless of identifiers"):
    val ci = "[error] -- [E007] Type Mismatch Error: /src/main/scala/Foo.scala:10:4\n[error] Found: Bar Required: Baz"
    val repro = "-- [E007] Type Mismatch Error: test.scala:3:2\nFound: A Required: B"
    assertEquals(Equivalence.compare(ci, repro).verdict, Equivalence.Verdict.Same)
    assertEquals(Equivalence.compare(ci, "-- [E008] Not Found Error: test.scala:1:1").verdict, Equivalence.Verdict.Different)

  test("two logs without error lines are not the same failure"):
    val ci = "[info] resolving\nServer returned HTTP response code: 503 for URL: https://repo1.maven.org/x.pom\njava.io.IOException: boom"
    val local = "[info] starting\nNo working mill launcher found"
    assertNotEquals(Equivalence.compareProjectLogs("coursier/publish", ci, local).verdict, Equivalence.Verdict.Same)

  test("a passing run is never the same failure"):
    assertEquals(Equivalence.compare(ciCrash, "Compiled successfully").verdict, Equivalence.Verdict.Different)

  test("message templates drop identifiers and paths"):
    assertEquals(Equivalence.template("value `foo` is not a member of /tmp/x/Bar.scala"), "value not member")

  test("excerpt keeps error context and the tail of long logs"):
    val log = ((1 to 1000).map(i => s"[info] line $i") :+ "[error] boom" :+ "[info] done").mkString("\n")
    val excerpt = Equivalence.excerpt(log, maxLines = 30)
    assert(excerpt.contains("[error] boom"))
    assert(excerpt.contains("[info] done"))
    assert(excerpt.linesIterator.size < 60)

class FixTrackerTest extends FunSuite:

  private val base = TriageCase(
    1, 1, "org/repo", "https://build", FailureKind.Compile, Nil, Novelty.New, None, TriageCategory.CompilerRegression,
    CaseStatus.Reported, None, 4, None, Some("https://github.com/scala/scala3/issues/1"),
    Some("https://github.com/scala/scala3/issues/1"), None, None, None, Instant.EPOCH
  )
  private def issue(state: String, reason: Option[String], byPr: Boolean = false, dup: Option[String] = None) =
    FixTracker.IssueInfo(IssueState("https://github.com/scala/scala3/issues/1", state, reason, false, false), byPr, dup)

  test("closed as completed or by a merged PR is fixed"):
    assertEquals(FixTracker.decide(base, None, Some(issue("closed", Some("completed"))), None).map(_.status), Some(CaseStatus.Fixed))
    assertEquals(FixTracker.decide(base, None, Some(issue("closed", None, byPr = true)), None).map(_.status), Some(CaseStatus.Fixed))

  test("not planned is won't fix"):
    assertEquals(FixTracker.decide(base, None, Some(issue("closed", Some("not_planned"))), None).map(_.status), Some(CaseStatus.WontFix))

  test("duplicates move tracking to the original issue"):
    val target = "https://github.com/scala/scala3/issues/42"
    val decision = FixTracker.decide(base, None, Some(issue("closed", Some("duplicate"), dup = Some(target))), None)
    assertEquals(decision.map(d => d.status -> d.trackedIssueUrl), Some(CaseStatus.Reported -> Some(target)))

  test("open issues stay reported"):
    assertEquals(FixTracker.decide(base, None, Some(issue("open", None)), Some("later-build")), None)

  test("merged configuration PR or a passing later build resolves the case"):
    val pr = IssueState("https://github.com/VirtusLab/community-build3/pull/7", "closed", None, true, true)
    val prCase = base.copy(status = CaseStatus.PrOpen, issueUrl = None, trackedIssueUrl = None, prUrl = Some(pr.url))
    assertEquals(FixTracker.decide(prCase, Some(pr), None, None).map(_.status), Some(CaseStatus.Resolved))
    val notReproduced = base.copy(status = CaseStatus.NotReproduced, issueUrl = None, trackedIssueUrl = None)
    assertEquals(FixTracker.decide(notReproduced, None, None, Some("b (3.8.2)")).map(_.status), Some(CaseStatus.Resolved))

class HelpersTest extends FunSuite:

  test("duplicate references are parsed from comments"):
    assertEquals(GitHub.parseDuplicateOf("Thanks!\nDuplicate of #123", "scala/scala3"), Some("https://github.com/scala/scala3/issues/123"))
    assertEquals(
      GitHub.parseDuplicateOf("duplicate of https://github.com/scala/scala3/issues/9", "x/y"),
      Some("https://github.com/scala/scala3/issues/9")
    )
    assertEquals(GitHub.parseDuplicateOf("no reference", "x/y"), None)

  test("run ids are parsed from build URLs"):
    assertEquals(
      GitHub.parseRunUrl("https://github.com/VirtusLab/community-build3/actions/runs/42308818460/job/128205600285"),
      Some("VirtusLab/community-build3" -> 42308818460L)
    )
    assertEquals(GitHub.parseRunUrl("https://ci/elsewhere"), None)

  test("a project needs a real repository in the build plan"):
    val plan = os.temp(
      """{"a/ok": {"repoUrl": "https://github.com/a/ok.git"}, "b/null": {"repoUrl": null}}""",
      suffix = ".json"
    )
    assert(LocalBuilds.hasProjectConfig(plan, "a/ok"))
    assert(!LocalBuilds.hasProjectConfig(plan, "b/null"))
    assert(!LocalBuilds.hasProjectConfig(plan, "c/missing"))

  test("quick check: infrastructure errors are worth a rebuild, compile errors are not"):
    val infra = List(
      "[error] (update) sbt.librarymanagement.ResolveException: Error downloading org.foo:bar_3:1.0",
      "  not found: https://repo1.maven.org/maven2/org/foo/bar_3/1.0/bar_3-1.0.pom",
      "[error] Server returned HTTP response code: 503 for URL: https://oss.sonatype.org/content/x.pom",
      "java.net.ConnectException: Connection refused",
      "Could not find a valid Docker environment",
      "java.lang.OutOfMemoryError: Java heap space"
    )
    infra.foreach(line => assert(Pipeline.infraSignals(line).nonEmpty, line))
    val compile = List(
      "[error] -- [E008] Not Found Error: /build/src/main/scala/Foo.scala:12:4",
      "[error]    |  value settings is not a member of Context - did you mean ctx.setting?",
      "[error] java.lang.NoSuchMethodError: 'dotty.tools.dotc.config.ScalaSettings dotty.tools.dotc.core.Contexts$Context.settings()'",
      "[error] (Compile / compileIncremental) Compilation failed"
    )
    assertEquals(Pipeline.infraSignals(compile.mkString("\n")), Nil)

  test("repository coordinates come from the build plan"):
    val plan = """{"a/b": {"repoUrl": "https://github.com/a/b.git", "revision": "v1.0"}, "c/d": {"repoUrl": "https://github.com/c/d.git", "revision": null}}"""
    assertEquals(Pipeline.repoCoordinates(plan, "a/b"), Some("https://github.com/a/b.git" -> Some("v1.0")))
    assertEquals(Pipeline.repoCoordinates(plan, "c/d"), Some("https://github.com/c/d.git" -> None))
    assertEquals(Pipeline.repoCoordinates(plan, "x/y"), None)

  test("issues referencing the failing run or project are flagged for dedupe"):
    val body = "after scala/scala3#27005 enumeratum crashes: https://github.com/VirtusLab/community-build3/actions/runs/42308818460/job/1"
    assertEquals(Pipeline.mentions(body, "bartholomews/scala-iso", Some("42308818460")), List("the failing CI run 42308818460"))
    assertEquals(Pipeline.mentions("see bartholomews/scala-iso", "bartholomews/scala-iso", None), List("`bartholomews/scala-iso`"))

  test("minimized reproducers must not depend on published artifacts"):
    assert(Pipeline.hasExternalDependencies(List("//> using dep com.beachape::enumeratum:1.9.0\nobject A")))
    assert(Pipeline.hasExternalDependencies(List("scala-cli compile test.scala --dep org::lib:1.0")))
    assert(!Pipeline.hasExternalDependencies(List("//> using options -Yretain-trees\nobject A", "scala-cli --power package lib.scala --library -o lib.jar")))

  test("builds that never reached the project are setup failures"):
    assert(LocalBuilds.setupFailed("Project: --build-config\nClonning null into /opencb/repo/null using revision null"))
    assert(!LocalBuilds.setupFailed("[error] -- [E007] Type Mismatch Error: Foo.scala:1:2"))

  test("config fixes may only touch coordinator configs"):
    assert(Pipeline.isAllowedConfigPath("coordinator/configs/projects-config.conf"))
    assert(!Pipeline.isAllowedConfigPath(".github/workflows/buildConfig.json"))
    assert(!Pipeline.isAllowedConfigPath("coordinator/configs/../../scripts/run.sh"))
    assert(!Pipeline.isAllowedConfigPath("project-builder/mill/millw"))

  test("build infrastructure fixes may also change the build tooling, never workflows"):
    val infra = Pipeline.allowedFixPaths(TriageCategory.BuildInfra)
    assert(Pipeline.isAllowedFixPath("project-builder/mill/millw", infra))
    assert(Pipeline.isAllowedFixPath("coordinator/src/main/scala/ProjectConfigDiscovery.scala", infra))
    assert(!Pipeline.isAllowedFixPath(".github/workflows/buildPlan-A.yaml", infra))
    assert(!Pipeline.isAllowedFixPath(".github/workflows/buildConfig.json", infra))

  test("transient infrastructure errors are told apart from permanent ones"):
    val signals = List(
      "Server returned HTTP response code: 503 for URL: https://repo1.maven.org/x.pom",
      "not found: https://repo1.maven.org/maven2/org/foo/bar_3/1.0/bar_3-1.0.pom",
      "java.lang.OutOfMemoryError: Java heap space"
    )
    assertEquals(Pipeline.transientSignals(signals), signals.take(1))

  test("gist placeholder is replaced, or dropped when there is no gist"):
    assertEquals(Publisher.renderBody("See {{GIST_URL}}", Some("https://gist/1"), "<!-- m -->"), "See https://gist/1\n\n<!-- m -->")
    assertEquals(Publisher.renderBody("Text\nRepro: {{GIST_URL}}", None, "<!-- m -->"), "Text\n\n<!-- m -->")

  test("agent results may be wrapped in markdown fences"):
    assertEquals(AgentRunner.extractJson("```json\n{\"a\": 1}\n```"), "{\"a\": 1}")
    assertEquals(AgentRunner.extractJson(" {\"a\": 1} "), "{\"a\": 1}")
    // A value containing a code block must not be mistaken for a fenced document
    val draft = """{"title": "t", "body": "## Minimized code\n\n```scala\nobject A\n```\n"}"""
    assertEquals(AgentRunner.extractJson(draft), draft)

  test("finished, recent scheduled builds without a session are pending"):
    val now = Instant.parse("2026-11-13T12:00:00Z")
    def b(id: String, hoursAgo: Long) = BuildInfo(id, "3.8.2-RC1-bin-NIGHTLY", now.minusSeconds(hoursAgo * 3600), 10)
    val builds = List(b("scheduled_a", 5), b("scheduled_running", 0), b("scheduled_old", 24 * 30), b("custom", 5), b("scheduled_done", 5))
    assertEquals(Sessions.pending(builds, Set("scheduled_done"), now, 120, 7).map(_.buildId), List("scheduled_a"))

  test("fts query keeps distinctive words"):
    assertEquals(IssueIndex.ftsQuery("[error] java.lang.AssertionError: missing outer"), Some("\"assertionerror\" OR \"missing\" OR \"outer\""))
    assertEquals(IssueIndex.ftsQuery("a b c"), None)

class ConfigAndAgentsTest extends FunSuite:

  private val config = TriageConfig.fromHocon(
    ConfigFactory.parseString("""triage { worker-id = "test", agents.classify { agent = "codex", model = "gpt-x", timeout-minutes = 5 } }""")
  )

  test("reference configuration loads with per-task overrides"):
    assertEquals(config.workerId, "test")
    assertEquals(config.agentFor("classify"), AgentSpec("codex", "gpt-x", 5))
    assertEquals(config.agentFor("unknown-task"), config.agents("default"))
    assertEquals(config.localBuilds, 4)

  test("agent command templates substitute placeholders"):
    val cmd = AgentRunner(config).commandFor(AgentSpec("claude", "claude-opus-5-5", 10), "do it", os.root / "tmp" / "w")
    assert(cmd.containsSlice(Seq("-p", "do it", "--model", "claude-opus-5-5")), cmd.toString)
    assert(cmd.contains("/tmp/w"))

  test("agents and builds run without GitHub credentials"):
    val env = Proc.sanitizedEnv(os.temp.dir() / "gh", Map("X" -> "1"))
    assert(Proc.CredentialVariables.forall(v => !env.contains(v)))
    assertEquals(env.get("X"), Some("1"))
    assert(env.contains("GH_CONFIG_DIR"))

  test("tokens with write scopes are never given to agents"):
    assertEquals(GitHub.writeScopes(""), Nil)
    assertEquals(GitHub.writeScopes("read:org, read:user"), Nil)
    assertEquals(GitHub.writeScopes("public_repo, read:org, workflow, admin:org"), List("public_repo", "workflow", "admin:org"))

  test("processes time out"):
    val result = Proc.run(Seq("sleep", "5"), os.pwd, timeout = 200.millis)
    assert(!result.ok)

  test("dashboard client keeps the base path of the dashboard URL"):
    val backend = SyncBackendStub
      .whenRequestMatches(_.uri.path == List("dashboard", "api", "v1", "triage", "sessions"))
      .thenRespondAdjust("[]")
    val client = DashboardClient(config, backend)
    assertEquals(client.listSessions(), Nil)

class IssueIndexTest extends FunSuite:

  test("issues are indexed and found by error text; pull requests are skipped"):
    val index = IssueIndex(os.temp.dir() / "index.db")
    def issue(n: Int, title: String, body: String, pr: Boolean = false) =
      io.circe.parser.parse(
        s"""{"number": $n, "html_url": "https://github.com/scala/scala3/issues/$n", "title": "$title", "body": "$body",
           | "state": "open", "labels": [{"name": "itype:crash"}], "updated_at": "2026-11-01T00:00:00Z"
           | ${if pr then ""","pull_request": {}""" else ""}}""".stripMargin
      ).toOption.get
    val count = index.upsert(
      Iterator(
        issue(1, "Missing outer accessor crash", "AssertionError in explicitOuter"),
        issue(2, "Unrelated", "Docs typo"),
        issue(3, "PR fixing outer accessor", "patch", pr = true)
      ),
      "2026-11-13T00:00:00Z"
    )
    assertEquals(count, 2)
    assertEquals(index.lastSync, Some("2026-11-13T00:00:00Z"))
    assertEquals(index.search("java.lang.AssertionError: missing outer accessor").map(_.number), List(1))

class LogViewsTest extends FunSuite:

  test("agents get error lines, an excerpt and the full log as separate files"):
    val noise = (1 to 5000).map(i => s"\u001b[32m[info]\u001b[0m compiling $i").mkString("\n")
    val log = s"$noise\n\u001b[31m[error]\u001b[0m -- [E007] Type Mismatch Error: Foo.scala:1:2\n$noise\n[error] (Compile / compileIncremental) Compilation failed"
    val views = LogViews.write(os.temp.dir(), "ci-target", log)
    val errors = os.read(views.errors)
    assertEquals(errors.linesIterator.toList, List("[error] -- [E007] Type Mismatch Error: Foo.scala:1:2", "[error] (Compile / compileIncremental) Compilation failed"))
    assert(!os.read(views.excerpt).contains("\u001b["), "excerpts are free of ANSI colors")
    assert(os.read(views.excerpt).linesIterator.size < 500)
    assertEquals(os.read(views.full), log)
    val prompt = views.describe("- CI build log")
    assert(prompt.contains("(2 lines, read first)") && prompt.contains("do not read it whole"), prompt)

class IssueTemplateTest extends FunSuite:

  private val inputs = IssueTemplate.Inputs(
    project = "bartholomews/scala-iso",
    logsUrl = IssueTemplate.logsUrl("https://scala3.westeurope.cloudapp.azure.com/dashboard", "bartholomews/scala-iso", "scheduled_3.10.2-RC1-bin-20261106-bd6c346-NIGHTLY"),
    context = "",
    expectation = "Should compile, as with 3.10.2-RC1-bin-20261030-5edef6d-NIGHTLY.",
    lastGood = "3.10.2-RC1-bin-20261030-5edef6d-NIGHTLY",
    firstBad = "3.10.2-RC1-bin-20261106-bd6c346-NIGHTLY",
    bisect = Some(BisectResult(None, None, Some("a4e1b441306d129813fdb8c5739edac0bfe7b9cd"), "https://ci/run")),
    files = List("test.scala" -> "//> using dep com.beachape::enumeratum:1.9.0\nobject A"),
    command = "compile",
    output = "\u001b[31m-- Error: /Users/someone/work/repro/test.scala:9:42\u001b[0m\n\u001b[31m   |\u001b[0m   ^^^^\nDownloading https://repo1.maven.org/x.pom\njava.lang.NoSuchMethodError: boom\n1 error found"
  )

  test("issue body follows the OpenCB regression report format"):
    val body = IssueTemplate.body(inputs)
    val sections = List(
      "Based on the OpenCB failure in `bartholomews/scala-iso` - [build logs](https://scala3.westeurope.cloudapp.azure.com/dashboard/projects/bartholomews/scala-iso/builds/scheduled_3.10.2-RC1-bin-20261106-bd6c346-NIGHTLY/logs)",
      "## Compiler version", "Last good release: 3.10.2-RC1-bin-20261030-5edef6d-NIGHTLY", "First bad release: 3.10.2-RC1-bin-20261106-bd6c346-NIGHTLY",
      "Bisect points to https://github.com/scala/scala3/commit/a4e1b441306d129813fdb8c5739edac0bfe7b9cd",
      "## Minimized code", "```scala\n//> using dep com.beachape::enumeratum:1.9.0\nobject A\n```",
      "## Output", "-- Error: test.scala:9:42\n   |   ^^^^", "## Expectation", "Should compile"
    )
    sections.foldLeft(0): (from, section) =>
      val at = body.indexOf(section, from)
      assert(at >= 0, s"missing or out of order: $section\n$body")
      at
    assert(!body.contains("Downloading") && !body.contains("\u001b") && !body.contains("/Users/someone"), body)
    assert(!body.contains("Steps:"), "a single file compiled with scala-cli needs no steps")

  test("script reproducers show the script and how to run it"):
    val script = inputs.copy(
      command = "script",
      files = List("lib.scala" -> "object Lib", "repro.sh" -> "scala-cli --power package lib.scala", "test.scala" -> "object Test")
    )
    val body = IssueTemplate.body(script)
    assert(body.contains("```bash\n# repro.sh\nscala-cli --power package lib.scala\n```"), body)
    assert(body.contains("```scala\n// lib.scala\nobject Lib\n```"), body)
    assert(body.contains("bash repro.sh 3.10.2-RC1-bin-20261106-bd6c346-NIGHTLY"), body)

  test("long output is collapsed and long code goes to a gist"):
    val longOutput = inputs.copy(output = (1 to 80).map(i => s"at frame$i").mkString("\n"))
    assert(IssueTemplate.body(longOutput).contains("<details>"))
    val longCode = inputs.copy(files = List("a.scala" -> ("x\n" * 200)))
    assert(IssueTemplate.body(longCode).contains(dashboard.core.DraftContent.GistUrlPlaceholder))
    assert(!IssueTemplate.inlineCode(longCode.files))

  test("labels always mark a regression; area labels only when they exist"):
    assertEquals(IssueTemplate.labels(crash = false, Nil, None), List("itype:bug", "regression", "stat:needs triage"))
    assertEquals(
      IssueTemplate.labels(crash = true, List("area:typer", "area:made-up", "itype:other"), Some(Set("area:typer"))),
      List("itype:bug", "regression", "stat:needs triage", "itype:crash", "area:typer")
    )

class AgentResumeTest extends FunSuite:

  case class Answer(value: Int) derives io.circe.Codec.AsObject

  /** A fake agent: counts its invocations; writes invalid JSON on the first call when `flaky` exists */
  private def runner(root: os.Path) =
    val script =
      """n=$(cat ../calls 2>/dev/null || echo 0); n=$((n+1)); echo $n > ../calls
        |if [ -f ../flaky ] && [ $n -eq 1 ]; then echo 'not json' > result.json; else echo '{"value": 42}' > result.json; fi""".stripMargin
    val config = TriageConfig.fromHocon(
      ConfigFactory.parseString(s"""triage {
        |  paths.workspace = "${root / "ws"}"
        |  paths.community-build = "$root"
        |  agents.test { agent = "fake", model = "m", timeout-minutes = 1 }
        |  agent-commands.fake = ["sh", "-c", ${io.circe.Json.fromString(script).noSpaces}]
        |}""".stripMargin)
    )
    AgentRunner(config)

  private def task(root: os.Path, reuse: Boolean, cacheKey: String = "") =
    AgentTask("test", root / "task", "Answer 42", """{"value": 0}""", reuse = reuse, cacheKey = cacheKey)

  private def calls(root: os.Path) = os.read(root / "calls").trim.toInt

  test("resuming reuses a result with identical inputs, and only then"):
    val root = os.temp.dir()
    val agents = runner(root)
    assertEquals(agents.run[Answer](task(root, reuse = true)).result, Right(Answer(42)))
    val again = agents.run[Answer](task(root, reuse = true))
    assertEquals((again.result, again.reused, calls(root)), (Right(Answer(42)), true, 1))
    assert(!agents.run[Answer](task(root, reuse = true, cacheKey = "new versions")).reused)
    // Generic rules of TASK.md (e.g. GitHub access) are not part of the fingerprint
    assertEquals(agents.fingerprint(task(root, reuse = true)), agents.fingerprint(task(root, reuse = false)))
    assert(!agents.run[Answer](task(root, reuse = false)).reused)
    assertEquals(calls(root), 3)

  test("an invalid result.json is retried once"):
    val root = os.temp.dir()
    os.write(root / "flaky", "")
    val run = runner(root).run[Answer](task(root, reuse = false))
    assertEquals((run.result, calls(root)), (Right(Answer(42)), 2))
