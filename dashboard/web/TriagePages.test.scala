package dashboard.web

import java.time.Instant
import munit.FunSuite

import dashboard.api.TriageEndpoints.CaseDetails
import dashboard.core.*

class TriagePagesTest extends FunSuite:

  private val now = Instant.parse("2026-11-13T10:00:00Z")
  private val session = TriageSession(1, "scheduled_x", "3.8.2-RC1-bin-NIGHTLY", "scheduled_w", "3.8.2-RC1-bin-OLD", Some("3.8.1"), Some("3.8.1"), SessionTrigger.Scheduled, "worker:admin", now)
  private def triageCase(id: Long, novelty: Novelty, category: TriageCategory, status: CaseStatus, kind: FailureKind = FailureKind.Compile) =
    TriageCase(id, 1, s"org/p$id", "https://build", kind, List("Compilation"), novelty, Some("passing"), category, status, Some(s"summary $id"), 0, None, None, None, None, None, None, now)

  private val cases = List(
    triageCase(1, Novelty.New, TriageCategory.CompilerRegression, CaseStatus.AwaitingApproval),
    triageCase(2, Novelty.ContinuousSame, TriageCategory.TestInfra, CaseStatus.PrOpen, FailureKind.Test),
    triageCase(3, Novelty.New, TriageCategory.FlakyInfra, CaseStatus.Flaky),
    triageCase(4, Novelty.ContinuousChanged, TriageCategory.Unknown, CaseStatus.NotReproduced)
  )

  test("tabs separate new, continuous and flaky failures"):
    def shown(tab: TriagePages.Tab) = cases.filter(TriagePages.CaseFilters(tab).matches).map(_.id)
    assertEquals(shown(TriagePages.Tab.New), List(1L, 4L))
    assertEquals(shown(TriagePages.Tab.Continuous), List(2L))
    assertEquals(shown(TriagePages.Tab.Flaky), List(3L))
    assertEquals(cases.filter(TriagePages.CaseFilters(TriagePages.Tab.All, kind = Some(FailureKind.Test)).matches).map(_.id), List(2L))

  test("session page flags unreproduced failures and pending drafts"):
    val html = TriagePages.sessionPage(session, cases, TriagePages.CaseFilters())
    assert(html.contains("could not be reproduced"))
    assert(html.contains("awaiting approval"))
    assert(html.contains("org/p1") && !html.contains("org/p3"), "flaky case belongs to its own tab")

  test("case and draft pages render"):
    val content = DraftContent(DraftKind.Issue, "scala/scala3", "Crash", "body {{GIST_URL}}", List(DraftFile("test.scala", "object A")), List("itype:bug"), None)
    val draft = TriageDraft(5, 1, content, content.digest, DraftState.AwaitingApproval, None, None, None, None, None, now, now)
    val details = CaseDetails(cases.head, Nil, List(CaseArtifact(1, 1, "repro", "source", "test.scala", "object A", now)), List(draft))
    assert(TriagePages.casePage(session, details, None, isAdmin = true).contains("Re-triage"))
    val draftHtml = TriagePages.draftPage(DraftWithCase(draft, cases.head), isAdmin = true, saved = false)
    assert(draftHtml.contains("Approve for publication"))
    assert(!TriagePages.draftPage(DraftWithCase(draft, cases.head), isAdmin = false, saved = false).contains("Approve for publication"))

  test("admins get editable fields, others a read-only view"):
    val details = CaseDetails(cases.head, Nil, Nil, Nil)
    val admin = TriagePages.casePage(session, details, None, isAdmin = true)
    assert(admin.contains("Manual triage") && admin.contains("name=\"trackedIssueUrl\""))
    assert(!TriagePages.casePage(session, details, None, isAdmin = false).contains("Manual triage"))
    val table = TriagePages.sessionPage(session, cases, TriagePages.CaseFilters(TriagePages.Tab.All), isAdmin = true)
    assert(table.contains("/triage/cases/1/field"))
    assert(!TriagePages.sessionPage(session, cases, TriagePages.CaseFilters(TriagePages.Tab.All)).contains("hx-post"))

  test("the triage page explains the workflow, open until the first session exists"):
    val empty = TriagePages.sessionsPage(Nil, Nil, isAdmin = false, flash = None)
    assert(empty.contains("How triage works") && empty.contains("open=\"open\""))
    val withSessions = TriagePages.sessionsPage(List(TriageSessionSummary(session, 4, Map("pending" -> 4))), Nil, isAdmin = false, flash = None)
    assert(withSessions.contains("How triage works") && !withSessions.contains("open=\"open\""))

  test("compare page triage button is disabled for non-admins"):
    val disabled = TriagePages.triageCompareButton(Some("b"), None, Some("t"), None, enabled = false).render
    assert(disabled.contains("Triage (admins)") && !disabled.contains("<form"))
    assert(TriagePages.triageCompareButton(Some("b"), None, Some("t"), None).render.contains("action=\"/triage/sessions\""))
