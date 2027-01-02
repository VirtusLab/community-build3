package dashboard.data

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.nio.file.Files
import java.time.Instant
import munit.FunSuite

import dashboard.SqliteConfig
import dashboard.core.*

class TriageRepositoryTest extends FunSuite:

  private val withRepo = FunFixture[TriageRepository](
    setup = _ =>
      val dbFile = Files.createTempFile("triage-test", ".db")
      TriageRepository.resource(SqliteConfig(dbFile.toString)).allocated.unsafeRunSync()._1,
    teardown = _ => ()
  )

  private val now = Instant.parse("2026-11-13T10:00:00Z")

  private def session(target: String, base: String) =
    TriageSession(0, target, "3.8.2-RC1-bin-NIGHTLY", base, "3.8.1", Some("3.8.1"), Some("3.8.1"), SessionTrigger.Manual, "tester", now)

  private def newCase(project: String, novelty: Novelty) =
    TriageRepository.NewCase(project, "https://example/build", FailureKind.Compile, List("Compilation"), novelty, Some("passing"), None)

  private def run[A](io: IO[A]): A = io.unsafeRunSync()

  withRepo.test("sessions are unique per (target, base) and cases per project"):
    repo =>
      val (id1, created1) = run(repo.createSession(session("t1", "b1")))
      val (id2, created2) = run(repo.createSession(session("t1", "b1")))
      assertEquals((id1, created1, created2), (id2, true, false))

      assertEquals(run(repo.insertCases(id1, List(newCase("a/a", Novelty.New), newCase("b/b", Novelty.Continuous)))), 2)
      assertEquals(run(repo.insertCases(id1, List(newCase("a/a", Novelty.New)))), 0)

      val summary = run(repo.listSessions(10)).head
      assertEquals(summary.totalCases, 2)
      assertEquals(summary.byStatus, Map("pending" -> 2))
      assertEquals(run(repo.listCases(id1)).map(_.secondaryBaseStatus), List(Some("passing"), Some("passing")))

  withRepo.test("lease hands out new failures first and never the same case twice"):
    repo =>
      val (sessionId, _) = run(repo.createSession(session("t1", "b1")))
      run(repo.insertCases(sessionId, List(newCase("a/continuous", Novelty.Continuous), newCase("z/new", Novelty.New))))

      val first = run(repo.leaseNext("w1", 600, now))
      val second = run(repo.leaseNext("w2", 600, now))
      val third = run(repo.leaseNext("w3", 600, now))
      assertEquals(first.map(_.projectName), Some("z/new"))
      assertEquals(second.map(_.projectName), Some("a/continuous"))
      assertEquals(third, None)

      // A specific case is leased only while it is runnable and free
      assertEquals(run(repo.leaseNext("w4", 600, now, caseId = first.map(_.id))), None)

      // Expired leases become available again
      assertEquals(run(repo.leaseNext("w3", 600, now.plusSeconds(601), caseId = second.map(_.id))).map(_.projectName), Some("a/continuous"))
      assertEquals(run(repo.leaseNext("w3", 600, now.plusSeconds(601))).map(_.projectName), Some("z/new"))

  withRepo.test("only the lease owner can update a case, releasing the lease when asked"):
    repo =>
      val (sessionId, _) = run(repo.createSession(session("t1", "b1")))
      run(repo.insertCases(sessionId, List(newCase("a/a", Novelty.New))))
      val leased = run(repo.leaseNext("w1", 600, now)).get

      assert(!run(repo.updateCase(leased.id, CaseUpdate("intruder", status = Some(CaseStatus.Flaky)), now)))
      assert(
        run(
          repo.updateCase(
            leased.id,
            CaseUpdate("w1", status = Some(CaseStatus.NotReproduced), summary = Some("no repro"), releaseLease = true),
            now
          )
        )
      )
      val updated = run(repo.getCase(leased.id)).get
      assertEquals((updated.status, updated.summary, updated.leaseOwner), (CaseStatus.NotReproduced, Some("no repro"), None))
      // Not-reproduced cases are not picked up again automatically
      assertEquals(run(repo.leaseNext("w1", 600, now)), None)

  withRepo.test("a from-scratch re-triage is handed to the next worker once"):
    repo =>
      val (sessionId, _) = run(repo.createSession(session("t1", "b1")))
      run(repo.insertCases(sessionId, List(newCase("a/a", Novelty.New))))
      val c = run(repo.leaseNext("w1", 600, now)).get
      assert(!run(repo.takeFreshStart(c.id)))
      assert(run(repo.resetCase(c.id, now, fresh = true)))
      assertEquals(run(repo.getCase(c.id)).map(_.leaseOwner), Some(None))
      assert(run(repo.takeFreshStart(c.id)))
      assert(!run(repo.takeFreshStart(c.id)), "the request is consumed")

  withRepo.test("worker tokens are validated by hash"):
    repo =>
      val token = run(repo.createWorkerToken("laptop", "admin"))
      assertEquals(run(repo.validateWorkerToken(token)), Some("admin"))
      assertEquals(run(repo.validateWorkerToken(token + "x")), None)

  private def draft(title: String) =
    DraftContent(DraftKind.Issue, "scala/scala3", title, s"body ${DraftContent.GistUrlPlaceholder}", List(DraftFile("test.scala", "object A")), List("itype:bug"), None)

  private def leasedCase(repo: TriageRepository): TriageCase =
    val (sessionId, _) = run(repo.createSession(session("t1", "b1")))
    run(repo.insertCases(sessionId, List(newCase("a/a", Novelty.New))))
    run(repo.leaseNext("w1", 600, now)).get

  withRepo.test("approval is bound to the approved content"):
    repo =>
      val c = leasedCase(repo)
      val draftId = run(repo.insertDraft(c.id, draft("Crash in typer"), now))
      assert(run(repo.setDraftState(draftId, List(DraftState.AwaitingApproval), DraftState.Approved, "admin", now)))
      val approved = run(repo.getDraft(draftId)).get
      assert(approved.isPublishable)

      // Editing after approval revokes it
      assert(run(repo.updateDraftContent(draftId, draft("Crash in typer (edited)"), "admin", now)))
      val edited = run(repo.getDraft(draftId)).get
      assertEquals((edited.state, edited.isPublishable), (DraftState.AwaitingApproval, false))
      assert(!run(repo.markDraftPublished(draftId, edited.digest, "https://github.com/scala/scala3/issues/1", None, now)))

      // Re-approved content can be published once, and the case becomes reported
      assert(run(repo.setDraftState(draftId, List(DraftState.AwaitingApproval), DraftState.Approved, "admin", now)))
      assert(!run(repo.markDraftPublished(draftId, approved.digest, "https://x", None, now)), "stale digest must be rejected")
      assert(run(repo.markDraftPublished(draftId, edited.digest, "https://github.com/scala/scala3/issues/1", Some("https://gist"), now)))
      val reported = run(repo.getCase(c.id)).get
      assertEquals((reported.status, reported.issueUrl), (CaseStatus.Reported, Some("https://github.com/scala/scala3/issues/1")))

  withRepo.test("a new draft supersedes unpublished drafts of the same kind"):
    repo =>
      val c = leasedCase(repo)
      val first = run(repo.insertDraft(c.id, draft("v1"), now))
      val second = run(repo.insertDraft(c.id, draft("v2"), now))
      assertEquals(run(repo.getDraft(first)).map(_.state), Some(DraftState.Rejected))
      assertEquals(run(repo.getDraft(second)).map(_.state), Some(DraftState.AwaitingApproval))

  withRepo.test("artifacts are truncated, evicted beyond the total cap and purged after retention"):
    repo =>
      val c = leasedCase(repo)
      val big = "x" * (TriageRepository.MaxArtifactChars + 10)
      val count = (TriageRepository.MaxTotalArtifactChars / TriageRepository.MaxArtifactChars).toInt + 5
      (1 to count).foreach(i => run(repo.addArtifact(c.id, ArtifactUpload("w1", "stage", "log", s"a$i", big), now)))
      val stored = run(repo.listArtifacts(c.id))
      assert(stored.forall(_.content.length == TriageRepository.MaxArtifactChars))
      assert(stored.map(_.content.length.toLong).sum <= TriageRepository.MaxTotalArtifactChars)
      assertEquals(stored.last.name, s"a$count", "newest artifacts are kept")

      val (purged, _) = run(repo.purgeExpired(now.plusSeconds(1)))
      assertEquals(purged, stored.size)

  withRepo.test("tracking updates apply without a lease"):
    repo =>
      val c = leasedCase(repo)
      assert(run(repo.applyTracking(c.id, TrackingUpdate("sync", CaseStatus.NotReproduced, None, None), now)))
      assertEquals(run(repo.listTracked()).map(_.id), List(c.id))
      assert(run(repo.applyTracking(c.id, TrackingUpdate("sync", CaseStatus.Resolved, None, Some("passes in later build")), now)))
      assertEquals(run(repo.listTracked()), Nil)
      assertEquals(run(repo.getCase(c.id)).flatMap(_.summary), Some("passes in later build"))

  withRepo.test("manual edits override the worker, release the lease and are audited"):
    repo =>
      val c = leasedCase(repo)
      val edit = ManualCaseEdit.from(c).copy(
        status = CaseStatus.Reported,
        category = TriageCategory.CompilerRegression,
        summary = Some("Known crash"),
        trackedIssueUrl = Some("https://github.com/scala/scala3/issues/22704")
      )
      val changes = run(repo.editCase(c.id, edit, "admin", now)).get
      assertEquals(changes.keySet, Set("status", "category", "summary", "trackedIssueUrl"))
      val edited = run(repo.getCase(c.id)).get
      assertEquals((edited.status, edited.leaseOwner), (CaseStatus.Reported, None))
      assert(!run(repo.updateCase(c.id, CaseUpdate("w1", status = Some(CaseStatus.Flaky)), now)), "worker lost the lease")
      val audit = run(repo.listStageRuns(c.id)).last
      assertEquals((audit.stage, audit.outcome), ("manual-edit", "edited by admin"))
      assert(audit.resultJson.exists(_.contains("issues/22704")))
      // Saving the same values again changes nothing and adds no audit entry
      assertEquals(run(repo.editCase(c.id, edit, "admin", now)), Some(Map.empty))
      assertEquals(run(repo.listStageRuns(c.id)).size, 1)
      assertEquals(run(repo.editCase(999, edit, "admin", now)), None)

  test("manual edits validate URLs and the reproduction rung"):
    val c = TriageCase(1, 1, "a/a", "u", FailureKind.Compile, Nil, Novelty.New, None, TriageCategory.Unknown, CaseStatus.Pending, None, 0, None, None, None, None, None, None, now)
    assertEquals(ManualCaseEdit.from(c).errors, Nil)
    assertEquals(ManualCaseEdit.from(c).copy(issueUrl = Some("scala/scala3#1"), reproRung = 7).errors.size, 2)

class TriageSchemaMigrationTest extends FunSuite:

  private def oldDatabase(withDraft: Boolean): String =
    val db = Files.createTempFile("triage-old", ".db").toString
    val conn = java.sql.DriverManager.getConnection(s"jdbc:sqlite:$db")
    try
      val st = conn.createStatement()
      // Shape of the drafts / sessions tables from the first triage iteration
      st.execute("""CREATE TABLE triage_drafts (id INTEGER PRIMARY KEY AUTOINCREMENT, case_id INTEGER NOT NULL, kind TEXT NOT NULL,
        title TEXT NOT NULL, body TEXT NOT NULL, files_json TEXT NOT NULL DEFAULT '[]', digest TEXT NOT NULL, state TEXT NOT NULL,
        edited_by TEXT, approved_by TEXT, approved_digest TEXT, published_url TEXT, gist_url TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
      st.execute("""CREATE TABLE triage_sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, target_build_id TEXT NOT NULL,
        target_scala_version TEXT NOT NULL, base_build_id TEXT NOT NULL, base_scala_version TEXT NOT NULL, trigger TEXT NOT NULL,
        created_by TEXT NOT NULL, created_at TEXT NOT NULL, UNIQUE(target_build_id, base_build_id))""")
      st.execute("INSERT INTO triage_sessions VALUES (1, 't', '3.8.2', 'b', '3.8.1', 'manual', 'admin', '2026-11-13T00:00:00Z')")
      if withDraft then
        st.execute("INSERT INTO triage_drafts VALUES (1, 1, 'issue', 't', 'b', '[]', 'd', 'awaiting-approval', NULL, NULL, NULL, NULL, NULL, 'x', 'x')")
    finally conn.close()
    db

  test("empty outdated tables are recreated, tables with data get missing columns"):
    val db = oldDatabase(withDraft = false)
    val repo = TriageRepository.resource(SqliteConfig(db)).allocated.unsafeRunSync()._1
    val session = repo.getSession(1).unsafeRunSync()
    assertEquals(session.map(s => (s.targetBuildId, s.secondaryBaseBuildId)), Some(("t", None)))
    assertEquals(repo.listDrafts(DraftState.values.toList).unsafeRunSync(), Nil)

  test("outdated tables holding data that cannot be migrated fail loudly"):
    val db = oldDatabase(withDraft = true)
    val error = intercept[IllegalStateException](TriageRepository.resource(SqliteConfig(db)).allocated.unsafeRunSync())
    assert(error.getMessage.contains("triage_drafts"), error.getMessage)
