package dashboard.web

import scalatags.Text.all.*
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

import dashboard.api.TriageEndpoints.CaseDetails
import dashboard.core.*

/** HTML pages of the triage section */
object TriagePages:

  private def path(p: String): String =
    val base = Templates.basePath
    if p.startsWith("/") then s"$base$p" else s"$base/$p"

  private def urlEncode(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8)

  /** Which group of cases is shown on the session page */
  enum Tab derives CanEqual:
    case New, Continuous, Flaky, All

  final case class CaseFilters(
      tab: Tab = Tab.New,
      kind: Option[FailureKind] = None,
      category: Option[TriageCategory] = None,
      status: Option[CaseStatus] = None
  ):
    def matches(c: TriageCase): Boolean =
      val isFlaky = c.category.isFlaky || c.status == CaseStatus.Flaky
      val inTab = tab match
        case Tab.All        => true
        case Tab.Flaky      => isFlaky
        case Tab.New        => !isFlaky && (c.novelty == Novelty.New || c.novelty == Novelty.ContinuousChanged)
        case Tab.Continuous => !isFlaky && (c.novelty == Novelty.Continuous || c.novelty == Novelty.ContinuousSame)
      inTab && kind.forall(_ == c.failureKind) && category.forall(_ == c.category) && status.forall(_ == c.status)

    def query(overrides: (String, Option[String])*): String =
      val base = Map(
        "tab" -> Some(tab.toString.toLowerCase),
        "kind" -> kind.map(_.id),
        "category" -> category.map(_.id),
        "status" -> status.map(_.id)
      ) ++ overrides
      val params = base.toList.sortBy(_._1).collect { case (k, Some(v)) => s"$k=${urlEncode(v)}" }
      if params.isEmpty then "" else params.mkString("?", "&", "")

  object CaseFilters:
    def fromParams(params: Map[String, String]): CaseFilters =
      CaseFilters(
        tab = params.get("tab").flatMap(t => Tab.values.find(_.toString.equalsIgnoreCase(t))).getOrElse(Tab.New),
        kind = params.get("kind").flatMap(FailureKind.fromId),
        category = params.get("category").flatMap(TriageCategory.fromId),
        status = params.get("status").flatMap(CaseStatus.fromId)
      )

  // ==================== Badges ====================

  def statusBadge(status: CaseStatus): Frag =
    val color = status match
      case CaseStatus.Pending          => "bg-gray-100 text-gray-700"
      case CaseStatus.InProgress       => "bg-blue-100 text-blue-800"
      case CaseStatus.Reproduced       => "bg-indigo-100 text-indigo-800"
      case CaseStatus.Minimized        => "bg-violet-100 text-violet-800"
      case CaseStatus.AwaitingApproval => "bg-amber-100 text-amber-800"
      case CaseStatus.Reported         => "bg-orange-100 text-orange-800"
      case CaseStatus.PrOpen           => "bg-cyan-100 text-cyan-800"
      case CaseStatus.Fixed            => "bg-emerald-100 text-emerald-800"
      case CaseStatus.Resolved         => "bg-teal-100 text-teal-800"
      case CaseStatus.WontFix          => "bg-stone-200 text-stone-700"
      case CaseStatus.NotReproduced    => "bg-red-600 text-white"
      case CaseStatus.Flaky            => "bg-yellow-100 text-yellow-800"
      case CaseStatus.NeedsHuman       => "bg-pink-100 text-pink-800"
    span(cls := s"px-2 py-0.5 text-xs font-medium rounded-full whitespace-nowrap $color", status.id)

  def categoryBadge(category: TriageCategory): Frag =
    val color = category match
      case TriageCategory.CompilerRegression | TriageCategory.StdlibRuntimeRegression => "bg-red-100 text-red-800"
      case TriageCategory.FlakyInfra | TriageCategory.FlakyCompiler                  => "bg-yellow-100 text-yellow-800"
      case TriageCategory.MigrationFixable                                           => "bg-blue-100 text-blue-800"
      case TriageCategory.Unknown                                                    => "bg-gray-50 text-gray-500"
      case _                                                                         => "bg-gray-100 text-gray-700"
    span(cls := s"px-2 py-0.5 text-xs font-medium rounded whitespace-nowrap $color", category.id)

  private def kindBadge(kind: FailureKind): Frag =
    val color = kind match
      case FailureKind.Compile    => "bg-red-50 text-red-700 border-red-200"
      case FailureKind.Test       => "bg-yellow-50 text-yellow-700 border-yellow-200"
      case FailureKind.DocPublish => "bg-purple-50 text-purple-700 border-purple-200"
      case FailureKind.BuildInfra => "bg-gray-50 text-gray-700 border-gray-200"
    span(cls := s"px-2 py-0.5 text-xs rounded border whitespace-nowrap $color", kind.id)

  private def reproRung(rung: Int): Frag =
    val labels = List("project", "external deps", "no deps", "minimized")
    if rung <= 0 then span(cls := "text-xs text-gray-400", "—")
    else span(cls := "text-xs font-mono text-indigo-700", title := labels(rung.min(4) - 1), s"R$rung")

  private def secondaryBadge(status: Option[String], version: Option[String]): Frag =
    (status, version) match
      case (Some(s), Some(v)) =>
        val color = s match
          case "passing" => "text-red-700" // regression since the release
          case "failing" => "text-gray-500"
          case _         => "text-gray-400"
        span(cls := s"text-xs $color", title := s"Status in $v", s"$s in $v")
      case _ => frag()

  private def externalLink(url: String, text: String): Frag =
    a(href := url, target := "_blank", rel := "noopener", cls := "text-blue-600 hover:text-blue-800 text-xs", text)

  private def actionButton(label: String, color: String = "bg-blue-600 hover:bg-blue-700"): Frag =
    button(tpe := "submit", cls := s"px-3 py-1.5 text-sm text-white rounded-lg $color", label)

  // ==================== Guide ====================

  private val statusLegend: List[(CaseStatus, String)] = List(
    CaseStatus.Pending -> "waiting for a worker",
    CaseStatus.InProgress -> "a worker is triaging it",
    CaseStatus.Reproduced -> "fails locally the same way as in CI",
    CaseStatus.Minimized -> "self-contained, minimized reproducer verified",
    CaseStatus.AwaitingApproval -> "issue or PR draft waits for an admin",
    CaseStatus.Reported -> "issue published, or an existing issue tracks it",
    CaseStatus.PrOpen -> "configuration PR published",
    CaseStatus.Fixed -> "fixing PR merged or issue closed as completed",
    CaseStatus.Resolved -> "gone through a community-build / config change",
    CaseStatus.WontFix -> "issue closed as not planned",
    CaseStatus.Flaky -> "passed when rerun - infra or compiler flakiness",
    CaseStatus.NotReproduced -> "could not be reproduced locally - investigate manually",
    CaseStatus.NeedsHuman -> "the agents got stuck - see the summary and stage history"
  )

  /** How to work with triage; open by default until the first session exists */
  def guide(open: Boolean): Frag =
    def step(title: String, body: Frag*) =
      li(cls := "space-y-1", div(cls := "font-medium text-gray-900", title), div(cls := "text-gray-600", body))
    def code(text: String) = tag("code")(cls := "px-1 py-0.5 bg-gray-100 rounded text-xs", text)
    tag("details")(
      id := "guide",
      if open then attr("open") := "open" else frag(),
      cls := "bg-white rounded-lg shadow p-4 mb-6 text-sm",
      tag("summary")(cls := "font-semibold text-gray-800 cursor-pointer", "How triage works"),
      div(
        cls := "grid md:grid-cols-2 gap-6 mt-3",
        div(
          ol(
            cls := "list-decimal ml-5 space-y-3",
            step(
              "1. A session is created for a build",
              "Automatically when both weekly scheduled builds (A and B) have finished, or by an admin: the ",
              b("Triage"), " button on the ", a(href := path("/compare"), cls := "text-blue-600", "compare page"),
              " or the form below. LTS builds are compared with the last release of their series; Scala Next with the ",
              "previous scheduled build, plus the last release of the series as a second baseline."
            ),
            step(
              "2. Every failing project becomes a case",
              b("New failures"), " (passed in the baseline) are handled first. ", b("Continuous failures"),
              " are compared with the baseline's error log - unchanged ones inherit the previous case's result."
            ),
            step(
              "3. Local workers triage the cases",
              "Coding agents on a maintainer's machine classify the failure. Only failures that look like infrastructure ",
              "problems (404s, unreachable repositories, timeouts) are rebuilt (twice in CI, once locally); clear compile ",
              "errors go straight to a standalone reproducer built from the project sources. Then they check ",
              "scala/scala3 for duplicates, bisect it and draft an issue. Problems fixable in the build configuration ",
              "(source migrations, tests needing missing infrastructure) get a config PR verified in CI instead."
            ),
            step(
              "4. Admins review and decide",
              "Nothing is published without approval: review ", a(href := path("/triage/drafts"), cls := "text-blue-600", "pending reports"),
              ", edit and approve them - the worker then publishes the issue / gist / PR with the maintainer's account. ",
              "Red ", b("not-reproduced"), " and ", b("needs-human"), " cases need a person: investigate and fill in ",
              "the fields on the case page (manual edits take the case over from the worker), or press ", b("Re-triage"),
              " (reuses verified results of previous runs) or ", b("Re-triage from scratch"), "."
            ),
            step(
              "5. Outcomes are tracked",
              "Published issues and PRs are followed: fixed, won't fix, duplicates (tracking moves to the original) and ",
              "resolved when the project passes again."
            )
          )
        ),
        div(
          cls := "space-y-4",
          div(
            div(cls := "font-medium text-gray-900 mb-1", "Statuses"),
            table(
              cls := "text-xs",
              tbody(statusLegend.map((st, text) => tr(td(cls := "pr-3 py-0.5 align-top", statusBadge(st)), td(cls := "text-gray-600", text))))
            )
          ),
          div(
            div(cls := "font-medium text-gray-900 mb-1", "Reproduction"),
            p(cls := "text-xs text-gray-600", "R1 project build · R2 scala-cli with dependencies · R3 without dependencies · R4 minimized. ",
              "Each rung is verified by the worker: fails with the new compiler the same way as in CI, passes with the baseline.")
          ),
          div(
            div(cls := "font-medium text-gray-900 mb-1", "Running a worker"),
            p(cls := "text-xs text-gray-600 mb-1", "An admin creates a worker token (form below), then on the triage machine:"),
            pre(
              cls := "text-xs bg-gray-50 p-2 rounded overflow-x-auto",
              """export TRIAGE_TOKEN=tw_...
scala-cli run triage-agent -- daemon        # scheduled mode
scala-cli run triage-agent -- worker        # process pending cases once
scala-cli run triage-agent -- publish       # publish approved drafts"""
            ),
            p(
              cls := "text-xs text-gray-600 mt-1",
              "Agents and models per task are configured in ", code("~/.config/opencb-triage/triage.conf"), "; see the ",
              a(href := "https://github.com/VirtusLab/community-build3/tree/master/triage-agent", target := "_blank", cls := "text-blue-600", "worker README"), "."
            )
          )
        )
      )
    )

  private def guideLink: Frag =
    a(href := path("/triage#guide"), cls := "text-xs text-gray-500 hover:text-blue-600", "How triage works")

  // ==================== Sessions list ====================

  def sessionsPage(
      sessions: List[TriageSessionSummary],
      recentBuilds: List[BuildInfo],
      isAdmin: Boolean,
      flash: Option[String]
  ): String =
    Templates.layout(
      "Triage",
      frag(
        div(
          cls := "mb-6",
          h1(cls := "text-2xl font-bold text-gray-900", "Triage"),
          p(
            cls := "text-gray-600 text-sm mt-1",
            "Automated triage of build failures by local coding agents. Sessions compare a target build with its baseline."
          )
        ),
        flash.map(msg => div(cls := "mb-4 p-3 rounded-lg bg-blue-50 text-blue-900 text-sm font-mono break-all", msg)),
        guide(open = sessions.isEmpty),
        div(cls := "mb-4", a(href := path("/triage/drafts"), cls := "text-blue-600 text-sm font-medium", "Pending regression reports and pull requests →")),
        if isAdmin then adminPanel(recentBuilds) else frag(),
        div(
          cls := "bg-white rounded-lg shadow overflow-x-auto",
          table(
            cls := "min-w-full divide-y divide-gray-200 text-sm",
            thead(
              cls := "bg-gray-50",
              tr(
                List("Session", "Target", "Base", "Trigger", "Cases", "Progress", "Created").map: h =>
                  th(cls := "px-4 py-2 text-left text-xs font-medium text-gray-500 uppercase", h)
              )
            ),
            tbody(
              cls := "divide-y divide-gray-100",
              if sessions.isEmpty then
                tr(td(colspan := 7, cls := "px-4 py-6 text-center text-gray-500", "No triage sessions yet"))
              else
                sessions.map: s =>
                  val done = s.byStatus.collect { case (st, n) if CaseStatus.fromId(st).exists(!_.isLeasable) => n }.sum
                  tr(
                    cls := "hover:bg-gray-50",
                    td(cls := "px-4 py-2", a(href := path(s"/triage/sessions/${s.session.id}"), cls := "text-blue-600 font-medium", s"#${s.session.id}")),
                    td(cls := "px-4 py-2", div(cls := "font-mono text-xs", s.session.targetScalaVersion), div(cls := "text-xs text-gray-500", s.session.targetBuildId)),
                    td(
                      cls := "px-4 py-2",
                      div(cls := "font-mono text-xs", s.session.baseScalaVersion),
                      s.session.secondaryBaseScalaVersion.map(v => div(cls := "text-xs text-gray-500", s"+ $v"))
                    ),
                    td(cls := "px-4 py-2 text-xs", s.session.trigger.id),
                    td(cls := "px-4 py-2", s.totalCases.toString),
                    td(cls := "px-4 py-2 text-xs", s"$done / ${s.totalCases} processed"),
                    td(cls := "px-4 py-2 text-xs text-gray-500", s.session.createdAt.toString.take(16).replace('T', ' '))
                  )
            )
          )
        )
      )
    )

  private def adminPanel(recentBuilds: List[BuildInfo]): Frag =
    val selectable = recentBuilds.filter(b => b.kind != BuildKind.TriageRerun && b.kind != BuildKind.TriageVerify)
    def buildOptions = selectable.map(b => option(value := b.buildId, s"${b.buildId} (${b.scalaVersion})"))
    div(
      cls := "grid md:grid-cols-2 gap-4 mb-6",
      form(
        method := "post",
        action := path("/triage/sessions"),
        cls := "bg-white rounded-lg shadow p-4 space-y-2",
        h2(cls := "font-semibold text-gray-800", "New triage session"),
        label(cls := "block text-xs text-gray-600", "Target build"),
        select(name := "targetBuildId", cls := "w-full border rounded px-2 py-1 text-sm", buildOptions),
        label(cls := "block text-xs text-gray-600", "Base build"),
        select(
          name := "baseBuildId",
          cls := "w-full border rounded px-2 py-1 text-sm",
          option(value := "", "Automatic (series baseline)"),
          buildOptions
        ),
        actionButton("Create session")
      ),
      form(
        method := "post",
        action := path("/triage/tokens"),
        cls := "bg-white rounded-lg shadow p-4 space-y-2",
        h2(cls := "font-semibold text-gray-800", "Worker token"),
        p(cls := "text-xs text-gray-600", "Tokens let a local triage-agent worker lease cases. The token is shown only once."),
        input(tpe := "text", name := "label", placeholder := "e.g. my-laptop", required, cls := "w-full border rounded px-2 py-1 text-sm"),
        actionButton("Create token", "bg-gray-700 hover:bg-gray-800")
      )
    )

  // ==================== Session page ====================

  def sessionPage(session: TriageSession, cases: List[TriageCase], filters: CaseFilters, isAdmin: Boolean = false): String =
    val shown = cases.filter(filters.matches)
    val notReproduced = cases.count(_.status == CaseStatus.NotReproduced)
    val awaiting = cases.count(_.status == CaseStatus.AwaitingApproval)
    def tabCount(tab: Tab) = cases.count(filters.copy(tab = tab, kind = None, category = None, status = None).matches)

    def tabLink(tab: Tab, label: String) =
      val active = filters.tab == tab
      a(
        href := path(s"/triage/sessions/${session.id}") + filters.copy(tab = tab).query(),
        cls := (if active then "px-3 py-2 text-sm font-medium border-b-2 border-blue-600 text-blue-700"
                else "px-3 py-2 text-sm text-gray-600 hover:text-gray-900"),
        s"$label (${tabCount(tab)})"
      )

    def filterSelect[E](param: String, labelText: String, values: Seq[E], current: Option[E], id: E => String) =
      div(
        label(cls := "block text-xs text-gray-500", labelText),
        select(
          name := param,
          cls := "border rounded px-2 py-1 text-sm",
          attr("onchange") := "this.form.submit()",
          option(value := "", "any"),
          values.map(v => option(value := id(v), if current.contains(v) then selected else frag(), id(v)))
        )
      )

    Templates.layout(
      s"Triage #${session.id}",
      frag(
        div(
          cls := "mb-4",
          div(cls := "flex justify-between", a(href := path("/triage"), cls := "text-sm text-blue-600", "← All sessions"), guideLink),
          h1(cls := "text-2xl font-bold text-gray-900 mt-1", s"Triage session #${session.id}"),
          div(
            cls := "text-sm text-gray-600 mt-1 space-y-0.5",
            div("Target: ", span(cls := "font-mono", session.targetScalaVersion), s" (${session.targetBuildId})"),
            div("Base: ", span(cls := "font-mono", session.baseScalaVersion), s" (${session.baseBuildId})"),
            session.secondaryBaseScalaVersion.map: v =>
              div("Release base: ", span(cls := "font-mono", v), s" (${session.secondaryBaseBuildId.getOrElse("")})"),
            div(
              a(
                href := path(s"/compare?baseBuildId=${urlEncode(session.baseBuildId)}&targetBuildId=${urlEncode(session.targetBuildId)}"),
                cls := "text-blue-600 text-xs",
                "Open comparison →"
              )
            )
          )
        ),
        if notReproduced > 0 then
          a(
            href := path(s"/triage/sessions/${session.id}") + CaseFilters(Tab.All, status = Some(CaseStatus.NotReproduced)).query(),
            cls := "block mb-3 p-3 rounded-lg bg-red-600 text-white text-sm font-medium",
            s"⚠ $notReproduced failure(s) could not be reproduced locally - manual investigation required"
          )
        else frag(),
        if awaiting > 0 then
          a(
            href := path(s"/triage/sessions/${session.id}") + CaseFilters(Tab.All, status = Some(CaseStatus.AwaitingApproval)).query(),
            cls := "block mb-3 p-3 rounded-lg bg-amber-100 text-amber-900 text-sm font-medium",
            s"$awaiting draft(s) awaiting approval"
          )
        else frag(),
        div(
          cls := "flex gap-2 border-b mb-3",
          tabLink(Tab.New, "New failures"),
          tabLink(Tab.Continuous, "Continuous failures"),
          tabLink(Tab.Flaky, "Flaky (infra / compiler)"),
          tabLink(Tab.All, "All")
        ),
        form(
          method := "get",
          action := path(s"/triage/sessions/${session.id}"),
          cls := "flex flex-wrap gap-3 items-end mb-4",
          input(tpe := "hidden", name := "tab", value := filters.tab.toString.toLowerCase),
          filterSelect("kind", "Failure kind", FailureKind.values.toSeq, filters.kind, _.id),
          filterSelect("category", "Category", TriageCategory.values.toSeq, filters.category, _.id),
          filterSelect("status", "Status", CaseStatus.values.toSeq, filters.status, _.id)
        ),
        div(
          cls := "bg-white rounded-lg shadow overflow-x-auto",
          table(
            cls := "min-w-full divide-y divide-gray-200 text-sm",
            thead(
              cls := "bg-gray-50",
              tr(
                List("Project", "Kind", "Category", "Status", "Repro", "Summary", "Links").map: h =>
                  th(cls := "px-3 py-2 text-left text-xs font-medium text-gray-500 uppercase", h)
              )
            ),
            tbody(
              cls := "divide-y divide-gray-100",
              if shown.isEmpty then tr(td(colspan := 7, cls := "px-4 py-6 text-center text-gray-500", "No cases match"))
              else shown.map(c => caseRow(session, c, isAdmin))
            )
          )
        )
      )
    )

  /** Select that saves one field of a case on change (htmx), for quick manual triage in the session table */
  private def inlineSelect[E](c: TriageCase, field: String, values: Seq[E], current: E, idOf: E => String): Frag =
    val indicator = s"saved-$field-${c.id}"
    div(
      cls := "flex items-center gap-1",
      select(
        name := field,
        cls := "border rounded px-1 py-0.5 text-xs",
        attr("hx-post") := path(s"/triage/cases/${c.id}/field"),
        attr("hx-trigger") := "change",
        attr("hx-target") := s"#$indicator",
        values.map(v => option(value := idOf(v), if v == current then selected else frag(), idOf(v)))
      ),
      span(id := indicator)
    )

  def inlineSaved(changed: Boolean): String =
    span(cls := "text-xs text-emerald-600", if changed then "✓" else "").render

  def inlineError(message: String): String =
    span(cls := "text-xs text-red-600", title := message, "✗").render

  private def caseRow(session: TriageSession, c: TriageCase, isAdmin: Boolean): Frag =
    tr(
      cls := (if c.status == CaseStatus.NotReproduced then "bg-red-50" else "hover:bg-gray-50"),
      td(
        cls := "px-3 py-2 align-top",
        a(href := path(s"/triage/cases/${c.id}"), cls := "text-blue-600 font-medium", c.projectName),
        div(secondaryBadge(c.secondaryBaseStatus, session.secondaryBaseScalaVersion)),
        if c.novelty == Novelty.ContinuousSame then div(cls := "text-xs text-gray-500", "same as before")
        else if c.novelty == Novelty.ContinuousChanged then div(cls := "text-xs text-orange-600", "error changed")
        else frag()
      ),
      td(cls := "px-3 py-2 align-top", kindBadge(c.failureKind)),
      td(
        cls := "px-3 py-2 align-top",
        if isAdmin then inlineSelect(c, "category", TriageCategory.values.toSeq, c.category, _.id) else categoryBadge(c.category)
      ),
      td(
        cls := "px-3 py-2 align-top",
        if isAdmin then inlineSelect(c, "status", CaseStatus.values.toSeq, c.status, _.id) else statusBadge(c.status)
      ),
      td(cls := "px-3 py-2 align-top", reproRung(c.reproRung)),
      td(cls := "px-3 py-2 align-top text-xs text-gray-700 max-w-md", c.summary.getOrElse("")),
      td(
        cls := "px-3 py-2 align-top space-x-2 whitespace-nowrap",
        externalLink(c.buildUrl, "build"),
        a(
          href := path(s"/projects/${c.projectName}/builds/${urlEncode(session.targetBuildId)}/logs"),
          cls := "text-blue-600 hover:text-blue-800 text-xs",
          "logs"
        ),
        c.trackedIssueUrl.orElse(c.issueUrl).map(externalLink(_, "issue")),
        c.prUrl.map(externalLink(_, "PR"))
      )
    )

  // ==================== Case page ====================

  def casePage(
      session: TriageSession,
      details: CaseDetails,
      prior: Option[TriageCase],
      isAdmin: Boolean,
      notice: Option[String] = None
  ): String =
    val c = details.triageCase
    val stageRuns = details.stageRuns
    def field(name: String, value: Frag) =
      div(cls := "flex gap-2 text-sm", span(cls := "text-gray-500 w-36 shrink-0", name), div(value))

    Templates.layout(
      s"${c.projectName} - Triage",
      frag(
        div(
          cls := "mb-4",
          div(cls := "flex justify-between", a(href := path(s"/triage/sessions/${session.id}"), cls := "text-sm text-blue-600", s"← Session #${session.id}"), guideLink),
          h1(cls := "text-2xl font-bold text-gray-900 mt-1", c.projectName),
          div(cls := "flex flex-wrap gap-2 mt-2", kindBadge(c.failureKind), categoryBadge(c.category), statusBadge(c.status))
        ),
        if c.status == CaseStatus.NotReproduced then
          div(
            cls := "mb-4 p-3 rounded-lg bg-red-600 text-white text-sm",
            "This failure could not be reproduced locally. Check the stage history below and investigate manually."
          )
        else frag(),
        notice.map(n => div(cls := "mb-4 p-2 rounded bg-emerald-50 text-emerald-800 text-sm", n)),
        if isAdmin then manualTriageForm(c) else frag(),
        div(
          cls := "bg-white rounded-lg shadow p-4 mb-6 space-y-1",
          if isAdmin then frag()
          else
            frag(
              field("Summary", frag(c.summary.getOrElse("—"))),
              field("Novelty", frag(c.novelty.id)),
              field("Reproduction", reproRung(c.reproRung))
            ),
          field("Failure reasons", frag(c.failureReasons.mkString(", "))),
          session.secondaryBaseScalaVersion.map(v => field(s"In $v", frag(c.secondaryBaseStatus.getOrElse("—")))),
          field("Target build", frag(externalLink(c.buildUrl, session.targetScalaVersion))),
          prior.map(p => field("Previous case", a(href := path(s"/triage/cases/${p.id}"), cls := "text-blue-600 text-sm", s"#${p.id} (${p.status.id})"))),
          c.issueUrl.filter(_ => !isAdmin).map(u => field("Issue", externalLink(u, u))),
          c.trackedIssueUrl.filter(_ => !isAdmin).filterNot(c.issueUrl.contains).map(u => field("Tracked issue", externalLink(u, u))),
          c.prUrl.filter(_ => !isAdmin).map(u => field("Pull request", externalLink(u, u))),
          c.leaseOwner.map(w => field("Leased by", frag(s"$w until ${c.leaseUntil.map(_.toString).getOrElse("?")}")))
        ),
        if isAdmin then
          div(
            cls := "flex gap-2 mb-6",
            form(
              method := "post",
              action := path(s"/triage/cases/${c.id}/reset"),
              attr("onsubmit") := "return confirm('Re-triage this case? Verified results of previous runs are reused.')",
              title := "Process the case again, reusing classification and verified reproducers of previous runs",
              actionButton("Re-triage", "bg-gray-700 hover:bg-gray-800")
            ),
            form(
              method := "post",
              action := path(s"/triage/cases/${c.id}/reset"),
              attr("onsubmit") := "return confirm('Re-triage from scratch? Results of previous runs are discarded.')",
              title := "Discard results of previous runs and triage the case from the beginning",
              input(tpe := "hidden", name := "fresh", value := "true"),
              actionButton("Re-triage from scratch", "bg-gray-500 hover:bg-gray-600")
            )
          )
        else frag(),
        if details.drafts.nonEmpty then
          frag(
            h2(cls := "text-lg font-semibold text-gray-800 mb-2", "Drafts"),
            div(cls := "bg-white rounded-lg shadow mb-6 divide-y", details.drafts.map(draftRow))
          )
        else frag(),
        h2(cls := "text-lg font-semibold text-gray-800 mb-2", "Stage history"),
        if stageRuns.isEmpty then p(cls := "text-sm text-gray-500", "No stages executed yet")
        else
          div(
            cls := "space-y-2",
            stageRuns.map: run =>
              div(
                cls := "bg-white rounded-lg shadow p-3",
                div(
                  cls := "flex flex-wrap gap-3 items-center text-sm",
                  span(cls := "font-medium text-gray-900", run.stage),
                  span(cls := "text-xs px-2 py-0.5 rounded bg-gray-100", run.outcome),
                  run.agent.map(a => span(cls := "text-xs text-gray-500", s"$a${run.model.fold("")(m => s" / $m")}")),
                  span(cls := "text-xs text-gray-400", run.startedAt.toString.take(19).replace('T', ' '))
                ),
                run.resultJson.map: json =>
                  tag("details")(
                    cls := "mt-2",
                    tag("summary")(cls := "text-xs text-blue-600 cursor-pointer", "result"),
                    pre(cls := "mt-1 text-xs bg-gray-50 p-2 rounded overflow-x-auto whitespace-pre-wrap", json)
                  )
              )
          ),
        h2(cls := "text-lg font-semibold text-gray-800 mt-6 mb-2", "Artifacts"),
        p(cls := "text-xs text-gray-500 mb-2", "Artifacts are kept for a limited time; published results live in GitHub issues and gists."),
        if details.artifacts.isEmpty then p(cls := "text-sm text-gray-500", "No artifacts (or already expired)")
        else
          div(
            cls := "space-y-2",
            details.artifacts.map: artifact =>
              tag("details")(
                cls := "bg-white rounded-lg shadow p-3",
                tag("summary")(
                  cls := "text-sm cursor-pointer",
                  span(cls := "font-mono", artifact.name),
                  span(cls := "text-xs text-gray-500 ml-2", s"${artifact.stage} / ${artifact.kind}")
                ),
                pre(cls := "mt-2 text-xs bg-gray-50 p-2 rounded overflow-x-auto whitespace-pre-wrap", artifact.content)
              )
          )
      )
    )

  /** Editable triage fields for admins. Saving overrides the worker and releases its lease. */
  private def manualTriageForm(c: TriageCase): Frag =
    def labelled(text: String, control: Frag) =
      div(label(cls := "block text-xs text-gray-500 mb-0.5", text), control)
    def choice[E](fieldName: String, values: Seq[E], current: E, id: E => String) =
      select(
        name := fieldName,
        cls := "w-full border rounded px-2 py-1 text-sm",
        values.map(v => option(value := id(v), if v == current then selected else frag(), id(v)))
      )
    def url(fieldName: String, current: Option[String]) =
      div(
        cls := "flex gap-2 items-center",
        input(tpe := "url", name := fieldName, value := current.getOrElse(""), placeholder := "https://github.com/...", cls := "w-full border rounded px-2 py-1 text-sm"),
        current.map(u => externalLink(u, "open"))
      )
    val rungs = List(0 -> "— not reproduced", 1 -> "R1 project", 2 -> "R2 external deps", 3 -> "R3 no deps", 4 -> "R4 minimized")
    form(
      method := "post",
      action := path(s"/triage/cases/${c.id}/edit"),
      cls := "bg-white rounded-lg shadow p-4 mb-6 space-y-3",
      div(
        cls := "flex justify-between items-center",
        h2(cls := "font-semibold text-gray-800", "Manual triage"),
        c.leaseOwner.map(w => span(cls := "text-xs text-amber-700", s"Saving takes the case over from worker $w"))
      ),
      div(
        cls := "grid grid-cols-2 md:grid-cols-5 gap-3",
        labelled("Status", choice("status", CaseStatus.values.toSeq, c.status, _.id)),
        labelled("Category", choice("category", TriageCategory.values.toSeq, c.category, _.id)),
        labelled("Failure kind", choice("failureKind", FailureKind.values.toSeq, c.failureKind, _.id)),
        labelled("Novelty", choice("novelty", Novelty.values.toSeq, c.novelty, _.id)),
        labelled(
          "Reproduction",
          select(
            name := "reproRung",
            cls := "w-full border rounded px-2 py-1 text-sm",
            rungs.map((n, text) => option(value := n.toString, if n == c.reproRung then selected else frag(), text))
          )
        )
      ),
      labelled("Summary", textarea(name := "summary", rows := 3, cls := "w-full border rounded px-2 py-1 text-sm", c.summary.getOrElse(""))),
      div(
        cls := "grid md:grid-cols-3 gap-3",
        labelled("Issue", url("issueUrl", c.issueUrl)),
        labelled("Tracked issue (e.g. original of a duplicate)", url("trackedIssueUrl", c.trackedIssueUrl)),
        labelled("Pull request", url("prUrl", c.prUrl))
      ),
      actionButton("Save")
    )

  private def draftStateBadge(state: DraftState): Frag =
    val color = state match
      case DraftState.AwaitingApproval => "bg-amber-100 text-amber-800"
      case DraftState.Approved         => "bg-blue-100 text-blue-800"
      case DraftState.Rejected         => "bg-gray-200 text-gray-600"
      case DraftState.Published        => "bg-emerald-100 text-emerald-800"
    span(cls := s"px-2 py-0.5 text-xs font-medium rounded-full whitespace-nowrap $color", state.id)

  private def draftRow(d: TriageDraft): Frag =
    div(
      cls := "p-3 flex flex-wrap gap-3 items-center text-sm",
      draftStateBadge(d.state),
      span(cls := "text-xs text-gray-500", s"${d.content.kind.id} → ${d.content.repository}"),
      a(href := path(s"/triage/drafts/${d.id}"), cls := "text-blue-600", d.content.title),
      d.publishedUrl.map(externalLink(_, "published"))
    )

  // ==================== Drafts ====================

  def draftsPage(drafts: List[DraftWithCase], state: DraftState): String =
    Templates.layout(
      "Triage drafts",
      frag(
        a(href := path("/triage"), cls := "text-sm text-blue-600", "← Triage"),
        h1(cls := "text-2xl font-bold text-gray-900 mt-1 mb-1", "Pending reports"),
        p(
          cls := "text-sm text-gray-600 mb-4",
          "Issues and pull requests prepared by agents. Nothing is published before an admin approves it; ",
          "the local worker then publishes it with the operator's GitHub account."
        ),
        div(
          cls := "flex gap-2 border-b mb-3",
          DraftState.values.toList.map: st =>
            a(
              href := path(s"/triage/drafts?state=${st.id}"),
              cls := (if st == state then "px-3 py-2 text-sm font-medium border-b-2 border-blue-600 text-blue-700"
                      else "px-3 py-2 text-sm text-gray-600 hover:text-gray-900"),
              st.id
            )
        ),
        if drafts.isEmpty then p(cls := "text-sm text-gray-500", "No drafts")
        else
          div(
            cls := "bg-white rounded-lg shadow divide-y",
            drafts.map: dc =>
              div(
                cls := "p-3",
                div(cls := "flex flex-wrap gap-3 items-center", draftRow(dc.draft)),
                div(
                  cls := "text-xs text-gray-500 ml-3",
                  a(href := path(s"/triage/cases/${dc.triageCase.id}"), cls := "text-blue-600", dc.triageCase.projectName),
                  s" · ${dc.triageCase.category.id}"
                )
              )
          )
      )
    )

  def draftPage(dc: DraftWithCase, isAdmin: Boolean, saved: Boolean): String =
    val d = dc.draft
    val content = d.content
    val editable = isAdmin && (d.state == DraftState.AwaitingApproval || d.state == DraftState.Approved)
    def postButton(verb: String, label: String, color: String, confirmText: String) =
      form(
        method := "post",
        action := path(s"/triage/drafts/${d.id}/$verb"),
        attr("onsubmit") := s"return confirm('$confirmText')",
        actionButton(label, color)
      )

    Templates.layout(
      s"Draft #${d.id}",
      frag(
        a(href := path(s"/triage/cases/${dc.triageCase.id}"), cls := "text-sm text-blue-600", s"← ${dc.triageCase.projectName}"),
        h1(cls := "text-2xl font-bold text-gray-900 mt-1", s"Draft #${d.id}"),
        div(
          cls := "flex flex-wrap gap-3 items-center my-2 text-sm",
          draftStateBadge(d.state),
          span(s"${content.kind.id} → ${content.repository}"),
          content.headBranch.map(b => span(cls := "font-mono text-xs", s"branch: $b")),
          d.approvedBy.map(u => span(cls := "text-xs text-gray-500", s"approved by $u")),
          d.editedBy.map(u => span(cls := "text-xs text-gray-500", s"edited by $u")),
          d.publishedUrl.map(externalLink(_, "published")),
          d.gistUrl.map(externalLink(_, "gist"))
        ),
        if saved then div(cls := "mb-3 p-2 rounded bg-emerald-50 text-emerald-800 text-sm", "Saved - approval is required again") else frag(),
        if d.state == DraftState.Approved then
          div(cls := "mb-3 p-2 rounded bg-blue-50 text-blue-900 text-sm", "Approved - the local worker will publish it on its next `publish` run")
        else frag(),
        form(
          method := "post",
          action := path(s"/triage/drafts/${d.id}/edit"),
          cls := "bg-white rounded-lg shadow p-4 space-y-3",
          label(cls := "block text-xs text-gray-500", "Title"),
          input(tpe := "text", name := "title", value := content.title, cls := "w-full border rounded px-2 py-1 text-sm", if editable then frag() else readonly),
          label(cls := "block text-xs text-gray-500", "Labels (comma separated)"),
          input(tpe := "text", name := "labels", value := content.labels.mkString(", "), cls := "w-full border rounded px-2 py-1 text-sm", if editable then frag() else readonly),
          label(cls := "block text-xs text-gray-500", s"Body (${DraftContent.GistUrlPlaceholder} is replaced with the gist link)"),
          textarea(name := "body", rows := 24, cls := "w-full border rounded px-2 py-1 text-xs font-mono", if editable then frag() else readonly, content.body),
          content.files.zipWithIndex.map: (file, idx) =>
            frag(
              label(cls := "block text-xs text-gray-500", s"Gist file: ${file.name}"),
              textarea(name := s"file_$idx", rows := 12, cls := "w-full border rounded px-2 py-1 text-xs font-mono", if editable then frag() else readonly, file.content)
            ),
          if editable then actionButton("Save changes", "bg-gray-700 hover:bg-gray-800") else frag()
        ),
        if editable then
          div(
            cls := "flex gap-2 mt-4",
            if d.state == DraftState.AwaitingApproval then
              postButton("approve", "Approve for publication", "bg-emerald-600 hover:bg-emerald-700", s"Publish this ${content.kind.id} to ${content.repository} on your behalf?")
            else frag(),
            postButton("reject", "Reject", "bg-red-600 hover:bg-red-700", "Reject this draft?")
          )
        else frag()
      )
    )

  /** Button on the compare page creating a triage session for the compared builds (enabled for admins) */
  def triageCompareButton(
      baseBuildId: Option[String],
      baseScalaVersion: Option[String],
      targetBuildId: Option[String],
      targetScalaVersion: Option[String],
      enabled: Boolean = true
  ): Frag =
    if !enabled then
      a(
        href := path("/auth/github"),
        title := "Starting a triage session requires signing in with GitHub as a dashboard admin",
        cls := "px-3 py-1.5 text-sm text-indigo-300 bg-indigo-50 border border-indigo-100 rounded-lg cursor-help",
        "Triage (admins)"
      )
    else
      form(
        method := "post",
        action := path("/triage/sessions"),
        attr("onsubmit") := "return confirm('Create a triage session for this comparison? Local triage workers will start processing its failures.')",
        baseBuildId.map(v => input(tpe := "hidden", name := "baseBuildId", value := v)),
        baseScalaVersion.map(v => input(tpe := "hidden", name := "baseScalaVersion", value := v)),
        targetBuildId.map(v => input(tpe := "hidden", name := "targetBuildId", value := v)),
        targetScalaVersion.map(v => input(tpe := "hidden", name := "targetScalaVersion", value := v)),
        button(
          tpe := "submit",
          title := "Create a triage session for this comparison",
          cls := "px-3 py-1.5 text-sm text-white bg-indigo-600 hover:bg-indigo-700 rounded-lg",
          "Triage"
        )
      )
