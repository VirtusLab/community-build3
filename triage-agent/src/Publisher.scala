package triage

import scala.util.control.NonFatal

import dashboard.core.*

/** Publishes drafts an admin approved in the dashboard, using the operator's `gh` account.
  *
  * The dashboard only hands out drafts whose content still matches the approved digest, and re-checks the digest when
  * the publication is recorded. Each issue carries a hidden marker so retries never create duplicates.
  */
final class Publisher(config: TriageConfig, dashboard: DashboardClient, github: GitHub):

  def publishApproved(dryRun: Boolean): Int =
    val drafts = dashboard.publishableDrafts()
    if drafts.isEmpty then scribe.info("No approved drafts to publish")
    drafts.count: dc =>
      try
        publish(dc, dryRun)
        true
      catch
        case NonFatal(e) =>
          scribe.error(s"Publishing draft ${dc.draft.id} failed: ${e.getMessage}")
          false

  private def publish(dc: DraftWithCase, dryRun: Boolean): Unit =
    val draft = dc.draft
    val content = draft.content
    val workDir = config.workspace / "publish" / s"draft-${draft.id}"
    content.kind match
      case DraftKind.Issue       => publishIssue(draft, content, workDir, dryRun)
      case DraftKind.PullRequest => publishPullRequest(draft, content, workDir, dryRun)

  private def publishIssue(draft: TriageDraft, content: DraftContent, workDir: os.Path, dryRun: Boolean): Unit =
    val marker = Publisher.marker(draft)
    github.findIssueByMarker(content.repository, marker) match
      case Some(existing) =>
        scribe.info(s"Draft ${draft.id} was already published as $existing")
        if !dryRun then dashboard.draftPublished(draft, existing, draft.gistUrl)
      case None if dryRun =>
        scribe.info(
          s"[dry-run] would create a ${if config.gistPublic then "public" else "secret"} gist with ${content.files.map(_.name).mkString(", ")}" +
            s" and issue '${content.title}' in ${content.repository} with labels ${content.labels.mkString(", ")}"
        )
      case None =>
        val gistUrl = Option.when(content.files.nonEmpty):
          github.createGist(content.title, content.files.map(f => f.name -> f.content), config.gistPublic, workDir / "gist")
        val body = Publisher.renderBody(content.body, gistUrl, marker)
        val url = github.createIssue(content.repository, content.title, body, content.labels, workDir)
        scribe.info(s"Published draft ${draft.id}: $url")
        dashboard.draftPublished(draft, url, gistUrl)

  private def publishPullRequest(draft: TriageDraft, content: DraftContent, workDir: os.Path, dryRun: Boolean): Unit =
    val head = content.headBranch.getOrElse(throw IllegalStateException(s"Draft ${draft.id} has no head branch"))
    github.findPullRequestByHead(content.repository, head) match
      case Some(existing) =>
        scribe.info(s"Draft ${draft.id} already has a pull request: $existing")
        if !dryRun then dashboard.draftPublished(draft, existing, None)
      case None if dryRun =>
        scribe.info(s"[dry-run] would open PR '${content.title}' from $head in ${content.repository}")
      case None =>
        val body = s"${content.body}\n\n${Publisher.marker(draft)}"
        val url = github.createPullRequest(content.repository, head, config.communityBuildBaseBranch, content.title, body, workDir)
        scribe.info(s"Published draft ${draft.id}: $url")
        dashboard.draftPublished(draft, url, None)

object Publisher:
  def marker(draft: TriageDraft): String = s"<!-- opencb-triage-draft:${draft.id} -->"

  def renderBody(body: String, gistUrl: Option[String], marker: String): String =
    val withGist = gistUrl match
      case Some(url) => body.replace(DraftContent.GistUrlPlaceholder, url)
      case None      => body.linesIterator.filterNot(_.contains(DraftContent.GistUrlPlaceholder)).mkString("\n")
    s"$withGist\n\n$marker"
