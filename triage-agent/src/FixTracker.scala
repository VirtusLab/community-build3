package triage

import scala.util.control.NonFatal

import dashboard.core.*

/** Follows reported issues and pull requests, and later builds, to close the loop on triaged cases.
  *
  *   - fixed: the issue was closed as completed, or by a merged pull request
  *   - duplicate: the tracked issue moves to the issue it duplicates
  *   - won't fix: the issue was closed as not planned
  *   - resolved: the failure went away through a community-build change (merged config PR, or the project passes again)
  */
final class FixTracker(dashboard: DashboardClient, github: GitHub):

  def sync(): Int =
    dashboard
      .tracked()
      .count: c =>
        try syncCase(c)
        catch
          case NonFatal(e) =>
            scribe.warn(s"Tracking case ${c.id} failed: ${e.getMessage}")
            false

  private def syncCase(c: TriageCase): Boolean =
    FixTracker.decide(c, c.prUrl.flatMap(github.issueState), trackedIssue(c), projectPassesLater(c)) match
      case Some(FixTracker.Decision(status, tracked, note)) =>
        scribe.info(s"Case ${c.id} (${c.projectName}): ${c.status.id} -> ${status.id}${tracked.fold("")(t => s", tracking $t")}")
        dashboard.track(c.id, status, tracked, note)
        true
      case None => false

  private def trackedIssue(c: TriageCase): Option[FixTracker.IssueInfo] =
    c.trackedIssueUrl.orElse(c.issueUrl).flatMap: url =>
      github.issueState(url).map: state =>
        val closedByPr = state.state == "closed" && state.stateReason.forall(_ == "completed") && github.closedByMergedPullRequest(url)
        val duplicateOf = Option.when(state.stateReason.contains("duplicate"))(github.duplicateTarget(url)).flatten
        FixTracker.IssueInfo(state, closedByPr, duplicateOf)

  /** Latest build of the project passes and is not the build the case was created for */
  private def projectPassesLater(c: TriageCase): Option[String] =
    dashboard
      .buildHistory(c.projectName)
      .filter(_.timestamp.isAfter(c.updatedAt))
      .maxByOption(_.timestamp)
      .filter(_.status == BuildStatus.Success)
      .map(e => s"${e.buildId} (${e.scalaVersion})")

object FixTracker:
  final case class IssueInfo(state: IssueState, closedByMergedPr: Boolean, duplicateOf: Option[String])
  final case class Decision(status: CaseStatus, trackedIssueUrl: Option[String], note: Option[String])

  /** Pure decision logic, separated for testing */
  def decide(c: TriageCase, pr: Option[IssueState], issue: Option[IssueInfo], passesIn: Option[String]): Option[Decision] =
    val fromPr = pr.collect:
      case s if s.merged && c.status != CaseStatus.Resolved =>
        Decision(CaseStatus.Resolved, None, Some(s"Configuration PR merged: ${s.url}"))
      case s if s.state == "closed" && !s.merged && c.status == CaseStatus.PrOpen =>
        Decision(CaseStatus.NeedsHuman, None, Some(s"Configuration PR closed without merging: ${s.url}"))
    val fromIssue = issue.collect:
      case IssueInfo(_, _, Some(target)) if !c.trackedIssueUrl.contains(target) =>
        Decision(CaseStatus.Reported, Some(target), Some(s"Closed as duplicate of $target"))
      case IssueInfo(s, _, _) if s.state == "closed" && s.stateReason.contains("not_planned") && c.status != CaseStatus.WontFix =>
        Decision(CaseStatus.WontFix, None, Some(s"Issue closed as not planned: ${s.url}"))
      case IssueInfo(s, byPr, None) if s.state == "closed" && (byPr || s.stateReason.forall(_ == "completed")) && c.status != CaseStatus.Fixed =>
        Decision(CaseStatus.Fixed, None, Some(s"Issue closed as fixed: ${s.url}"))
    val fromBuilds = passesIn.collect:
      case build if List(CaseStatus.NotReproduced, CaseStatus.NeedsHuman, CaseStatus.PrOpen).contains(c.status) =>
        Decision(CaseStatus.Resolved, None, Some(s"Project passes again in $build"))
    fromPr.orElse(fromIssue).orElse(fromBuilds)
