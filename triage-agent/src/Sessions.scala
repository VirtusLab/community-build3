package triage

import java.time.Instant
import java.time.temporal.ChronoUnit

import dashboard.core.*

/** Creates triage sessions for finished scheduled builds (baseline resolved by the dashboard) */
final class Sessions(config: TriageConfig, dashboard: DashboardClient, github: GitHub):

  def createForScheduledBuilds(now: Instant = Instant.now()): List[TriageSessionSummary] =
    if github.anyRunInProgress(config.communityBuildRepo, config.scheduledWorkflows) then
      scribe.info("A scheduled build is still running - not creating sessions yet")
      Nil
    else
      val existing = dashboard.listSessions(500).map(_.session.targetBuildId).toSet
      Sessions
        .pending(dashboard.listBuilds(), existing, now, config.quietPeriodMinutes, config.lookbackDays)
        .flatMap: build =>
          try
            val summary = dashboard.createSession(CreateSessionRequest(build.buildId, None))
            scribe.info(s"Session ${summary.session.id}: ${build.buildId} vs ${summary.session.baseBuildId} (${summary.totalCases} cases)")
            Some(summary)
          catch
            case e: DashboardError =>
              scribe.warn(s"No session for ${build.buildId}: ${e.message}")
              None

object Sessions:
  /** Scheduled builds that finished (no results for the quiet period), are recent and have no session yet */
  def pending(builds: List[BuildInfo], existing: Set[String], now: Instant, quietMinutes: Int, lookbackDays: Int): List[BuildInfo] =
    builds.filter: b =>
      b.kind == BuildKind.Scheduled &&
        !existing.contains(b.buildId) &&
        b.lastTimestamp.isBefore(now.minus(quietMinutes.toLong, ChronoUnit.MINUTES)) &&
        b.lastTimestamp.isAfter(now.minus(lookbackDays.toLong, ChronoUnit.DAYS))
