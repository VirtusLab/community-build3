package dashboard.data

import cats.effect.{IO, Resource}
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.sql.DataSource
import org.sqlite.{SQLiteConfig, SQLiteDataSource}
import com.augustnagro.magnum.*
import scala.util.Using
import io.circe.syntax.*

import dashboard.SqliteConfig
import dashboard.core.*

/** Persistence of triage sessions, cases and worker activity (dashboard SQLite is the source of truth) */
trait TriageRepository:
  /** Create a session, or return the id of an existing one for the same (target, base) pair */
  def createSession(session: TriageSession): IO[(Long, Boolean)]
  def getSession(id: Long): IO[Option[TriageSession]]
  def listSessions(limit: Int): IO[List[TriageSessionSummary]]

  /** Insert cases for a session, skipping projects that already have a case in it. Returns the number inserted. */
  def insertCases(sessionId: Long, cases: List[TriageRepository.NewCase]): IO[Int]
  def getCase(id: Long): IO[Option[TriageCase]]
  def listCases(sessionId: Long): IO[List[TriageCase]]

  /** Most recent case of the project from a different session, used to link continuous failures */
  def latestCaseForProject(projectName: String, excludingSession: Long): IO[Option[TriageCase]]

  /** Atomically lease the next runnable case: new failures first, newest session first */
  def leaseNext(workerId: String, leaseSeconds: Int, now: Instant, caseId: Option[Long] = None): IO[Option[TriageCase]]
  def heartbeat(caseId: Long, workerId: String, leaseSeconds: Int, now: Instant): IO[Boolean]
  def updateCase(caseId: Long, update: CaseUpdate, now: Instant): IO[Boolean]
  /** Back to pending; `fresh` makes the next worker discard results of previous runs instead of resuming */
  def resetCase(caseId: Long, now: Instant, fresh: Boolean = false): IO[Boolean]

  /** Read and clear the fresh-start request of a case */
  def takeFreshStart(caseId: Long): IO[Boolean]

  /** Manual triage: apply an admin's edit, release the lease and record the change in the stage history */
  def editCase(caseId: Long, edit: ManualCaseEdit, user: String, now: Instant): IO[Option[Map[String, (String, String)]]]

  def addStageRun(caseId: Long, report: StageRunReport): IO[Long]
  def listStageRuns(caseId: Long): IO[List[StageRun]]

  /** Artifacts are short-lived: purged after the retention period, by then results live in issues / gists */
  def addArtifact(caseId: Long, upload: ArtifactUpload, now: Instant): IO[Long]
  def listArtifacts(caseId: Long): IO[List[CaseArtifact]]
  def purgeExpired(olderThan: Instant): IO[(Int, Int)]

  /** Drafts of issues / pull requests awaiting admin approval */
  def insertDraft(caseId: Long, content: DraftContent, now: Instant): IO[Long]
  def getDraft(id: Long): IO[Option[TriageDraft]]
  def listDrafts(states: List[DraftState]): IO[List[TriageDraft]]
  def listDraftsForCase(caseId: Long): IO[List[TriageDraft]]
  def updateDraftContent(id: Long, content: DraftContent, editedBy: String, now: Instant): IO[Boolean]
  def setDraftState(id: Long, from: List[DraftState], to: DraftState, user: String, now: Instant): IO[Boolean]
  def markDraftPublished(id: Long, digest: String, publishedUrl: String, gistUrl: Option[String], now: Instant): IO[Boolean]

  /** Cases whose outcome is tracked on GitHub or by later builds */
  def listTracked(): IO[List[TriageCase]]
  def applyTracking(caseId: Long, update: TrackingUpdate, now: Instant): IO[Boolean]

  /** Worker tokens - only a SHA-256 hash of the token is stored */
  def createWorkerToken(label: String, githubUser: String): IO[String]
  def validateWorkerToken(token: String): IO[Option[String]]

object TriageRepository:

  final case class NewCase(
      projectName: String,
      buildUrl: String,
      failureKind: FailureKind,
      failureReasons: List[String],
      novelty: Novelty,
      secondaryBaseStatus: Option[String],
      priorCaseId: Option[Long]
  )

  def resource(config: SqliteConfig): Resource[IO, TriageRepository] =
    Resource
      .eval(IO.blocking {
        val sqliteConfig = SQLiteConfig()
        sqliteConfig.setJournalMode(SQLiteConfig.JournalMode.WAL)
        sqliteConfig.setBusyTimeout(10_000)
        val ds = SQLiteDataSource(sqliteConfig)
        ds.setUrl(s"jdbc:sqlite:${config.path}")
        ds
      })
      .evalTap(ds => IO.blocking(initializeSchema(ds)))
      .map(ds => TriageRepositoryImpl(ds))

  /** Table definitions; existing databases are reconciled with them on startup (see `reconcile`) */
  private[data] val Tables: List[(String, String)] = List(
    "triage_sessions" -> """CREATE TABLE IF NOT EXISTS triage_sessions (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      target_build_id TEXT NOT NULL,
      target_scala_version TEXT NOT NULL,
      base_build_id TEXT NOT NULL,
      base_scala_version TEXT NOT NULL,
      secondary_base_build_id TEXT,
      secondary_base_scala_version TEXT,
      trigger TEXT NOT NULL,
      created_by TEXT NOT NULL,
      created_at TEXT NOT NULL,
      UNIQUE(target_build_id, base_build_id)
    )""",
    "triage_cases" -> """CREATE TABLE IF NOT EXISTS triage_cases (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      session_id INTEGER NOT NULL REFERENCES triage_sessions(id),
      project_name TEXT NOT NULL,
      build_url TEXT NOT NULL,
      failure_kind TEXT NOT NULL,
      failure_reasons TEXT NOT NULL,
      novelty TEXT NOT NULL,
      secondary_base_status TEXT,
      category TEXT NOT NULL,
      status TEXT NOT NULL,
      summary TEXT,
      repro_rung INTEGER NOT NULL DEFAULT 0,
      prior_case_id INTEGER REFERENCES triage_cases(id),
      issue_url TEXT,
      tracked_issue_url TEXT,
      pr_url TEXT,
      lease_owner TEXT,
      lease_until TEXT,
      updated_at TEXT NOT NULL,
      fresh_start INTEGER NOT NULL DEFAULT 0,
      UNIQUE(session_id, project_name)
    )""",
    "triage_stage_runs" -> """CREATE TABLE IF NOT EXISTS triage_stage_runs (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      case_id INTEGER NOT NULL REFERENCES triage_cases(id),
      stage TEXT NOT NULL,
      agent TEXT,
      model TEXT,
      started_at TEXT NOT NULL,
      finished_at TEXT,
      outcome TEXT NOT NULL,
      result_json TEXT
    )""",
    "triage_artifacts" -> """CREATE TABLE IF NOT EXISTS triage_artifacts (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      case_id INTEGER NOT NULL REFERENCES triage_cases(id),
      stage TEXT NOT NULL,
      kind TEXT NOT NULL,
      name TEXT NOT NULL,
      content TEXT NOT NULL,
      created_at TEXT NOT NULL
    )""",
    "triage_drafts" -> """CREATE TABLE IF NOT EXISTS triage_drafts (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      case_id INTEGER NOT NULL REFERENCES triage_cases(id),
      content_json TEXT NOT NULL,
      digest TEXT NOT NULL,
      state TEXT NOT NULL,
      edited_by TEXT,
      approved_by TEXT,
      approved_digest TEXT,
      published_url TEXT,
      gist_url TEXT,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL
    )""",
    "worker_tokens" -> """CREATE TABLE IF NOT EXISTS worker_tokens (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      token_hash TEXT NOT NULL UNIQUE,
      label TEXT NOT NULL,
      github_user TEXT NOT NULL,
      created_at TEXT NOT NULL,
      last_used_at TEXT,
      revoked INTEGER NOT NULL DEFAULT 0
    )"""
  )

  private val Indexes: List[String] = List(
    "CREATE INDEX IF NOT EXISTS idx_triage_cases_session ON triage_cases(session_id)",
    "CREATE INDEX IF NOT EXISTS idx_triage_cases_project ON triage_cases(project_name)",
    "CREATE INDEX IF NOT EXISTS idx_triage_cases_status ON triage_cases(status)",
    "CREATE INDEX IF NOT EXISTS idx_triage_stage_runs_case ON triage_stage_runs(case_id)",
    "CREATE INDEX IF NOT EXISTS idx_triage_drafts_case ON triage_drafts(case_id)",
    "CREATE INDEX IF NOT EXISTS idx_triage_artifacts_case ON triage_artifacts(case_id)"
  )

  private def initializeSchema(ds: DataSource): Unit =
    Using.resource(ds.getConnection()): conn =>
      Using.resource(conn.createStatement()): st =>
        Tables.foreach: (table, ddl) =>
          st.execute(ddl)
          reconcile(st, table, ddl)
        Indexes.foreach(st.execute)

  private final case class Column(name: String, tpe: String, notNull: Boolean, default: Option[String]):
    def addable: Boolean = !notNull || default.isDefined

  private def columns(st: java.sql.Statement, table: String): List[Column] =
    Using.resource(st.executeQuery(s"PRAGMA table_info($table)")): rs =>
      Iterator
        .continually(rs.next())
        .takeWhile(identity)
        .map(_ => Column(rs.getString("name"), rs.getString("type"), rs.getInt("notnull") == 1, Option(rs.getString("dflt_value"))))
        .toList

  /** Bring a table created by an older version of the dashboard to the current definition.
    *
    * `CREATE TABLE IF NOT EXISTS` never changes an existing table. Missing columns are added when possible; a table
    * that is still empty is recreated; otherwise startup fails with a clear message instead of failing queries later.
    */
  private[data] def reconcile(st: java.sql.Statement, table: String, ddl: String): Unit =
    val probe = s"_expected_$table"
    st.execute(s"DROP TABLE IF EXISTS temp.$probe")
    st.execute(ddl.replace(s"CREATE TABLE IF NOT EXISTS $table (", s"CREATE TEMP TABLE $probe ("))
    val expected = columns(st, probe)
    st.execute(s"DROP TABLE temp.$probe")
    val actual = columns(st, table)
    val missing = expected.filterNot(c => actual.exists(_.name == c.name))
    val obsolete = actual.filterNot(c => expected.exists(_.name == c.name))
    if missing.nonEmpty || obsolete.exists(!_.addable) then
      val isEmpty = Using.resource(st.executeQuery(s"SELECT COUNT(*) FROM $table"))(_.getLong(1) == 0)
      if isEmpty then
        scribe.warn(s"Recreating empty table $table with the current schema")
        st.execute(s"DROP TABLE $table")
        st.execute(ddl)
      else if missing.forall(_.addable) && obsolete.forall(_.addable) then
        missing.foreach: c =>
          scribe.warn(s"Adding column $table.${c.name}")
          val default = c.default.fold("")(d => s" DEFAULT $d")
          st.execute(s"ALTER TABLE $table ADD COLUMN ${c.name} ${c.tpe}$default")
      else
        throw IllegalStateException(
          s"Table $table has an incompatible schema (missing: ${missing.map(_.name).mkString(", ")}, " +
            s"obsolete: ${obsolete.map(_.name).mkString(", ")}) and contains data - migrate it manually"
        )

  /** Artifacts are excerpts - full logs stay in CI. Total storage is capped, oldest artifacts are evicted first. */
  val MaxArtifactChars: Int = 100 * 1024
  val MaxTotalArtifactChars: Long = 10L * 1024 * 1024

  private[data] def sha256(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8")).map("%02x".format(_)).mkString

  private class TriageRepositoryImpl(ds: DataSource) extends TriageRepository:

    override def createSession(session: TriageSession): IO[(Long, Boolean)] =
      IO.blocking:
        transact(ds):
          sql"""
            SELECT id FROM triage_sessions
            WHERE target_build_id = ${session.targetBuildId} AND base_build_id = ${session.baseBuildId}
          """.query[Long].run().headOption match
            case Some(existing) => (existing, false)
            case None           =>
              sql"""
                INSERT INTO triage_sessions
                  (target_build_id, target_scala_version, base_build_id, base_scala_version,
                   secondary_base_build_id, secondary_base_scala_version, trigger, created_by, created_at)
                VALUES (${session.targetBuildId}, ${session.targetScalaVersion}, ${session.baseBuildId},
                        ${session.baseScalaVersion}, ${session.secondaryBaseBuildId}, ${session.secondaryBaseScalaVersion},
                        ${session.trigger.id}, ${session.createdBy}, ${session.createdAt.toString})
              """.update.run()
              (sql"SELECT last_insert_rowid()".query[Long].run().head, true)

    override def getSession(id: Long): IO[Option[TriageSession]] =
      IO.blocking:
        connect(ds):
          sql"""
            SELECT id, target_build_id, target_scala_version, base_build_id, base_scala_version,
                   secondary_base_build_id, secondary_base_scala_version, trigger, created_by, created_at
            FROM triage_sessions WHERE id = $id
          """.query[SessionRow].run().headOption.map(_.toSession)

    override def listSessions(limit: Int): IO[List[TriageSessionSummary]] =
      IO.blocking:
        connect(ds):
          val sessions = sql"""
            SELECT id, target_build_id, target_scala_version, base_build_id, base_scala_version,
                   secondary_base_build_id, secondary_base_scala_version, trigger, created_by, created_at
            FROM triage_sessions ORDER BY created_at DESC LIMIT $limit
          """.query[SessionRow].run().toList.map(_.toSession)
          val counts = sql"""
            SELECT session_id, status, COUNT(*) FROM triage_cases GROUP BY session_id, status
          """.query[(Long, String, Int)].run().toList.groupBy(_._1)
          sessions.map: session =>
            val byStatus = counts.getOrElse(session.id, Nil).map((_, status, count) => status -> count).toMap
            TriageSessionSummary(session, byStatus.values.sum, byStatus)

    override def insertCases(sessionId: Long, cases: List[NewCase]): IO[Int] =
      IO.blocking:
        val now = Instant.now().toString
        transact(ds):
          cases
            .map: c =>
              sql"""
                INSERT OR IGNORE INTO triage_cases
                  (session_id, project_name, build_url, failure_kind, failure_reasons, novelty, secondary_base_status,
                   category, status, prior_case_id, updated_at)
                VALUES ($sessionId, ${c.projectName}, ${c.buildUrl}, ${c.failureKind.id}, ${c.failureReasons.mkString(",")},
                        ${c.novelty.id}, ${c.secondaryBaseStatus}, ${TriageCategory.Unknown.id}, ${CaseStatus.Pending.id},
                        ${c.priorCaseId}, $now)
              """.update.run()
            .sum

    override def getCase(id: Long): IO[Option[TriageCase]] =
      IO.blocking:
        connect(ds):
          sql"SELECT id, session_id, project_name, build_url, failure_kind, failure_reasons, novelty, secondary_base_status, category, status, summary, repro_rung, prior_case_id, issue_url, tracked_issue_url, pr_url, lease_owner, lease_until, updated_at FROM triage_cases WHERE id = $id".query[CaseRow].run().headOption.map(_.toCase)

    override def listCases(sessionId: Long): IO[List[TriageCase]] =
      IO.blocking:
        connect(ds):
          sql"SELECT id, session_id, project_name, build_url, failure_kind, failure_reasons, novelty, secondary_base_status, category, status, summary, repro_rung, prior_case_id, issue_url, tracked_issue_url, pr_url, lease_owner, lease_until, updated_at FROM triage_cases WHERE session_id = $sessionId ORDER BY project_name"
            .query[CaseRow]
            .run()
            .toList
            .map(_.toCase)

    override def latestCaseForProject(projectName: String, excludingSession: Long): IO[Option[TriageCase]] =
      IO.blocking:
        connect(ds):
          sql"""
            SELECT id, session_id, project_name, build_url, failure_kind, failure_reasons, novelty, secondary_base_status, category, status, summary, repro_rung, prior_case_id, issue_url, tracked_issue_url, pr_url, lease_owner, lease_until, updated_at FROM triage_cases
            WHERE project_name = $projectName AND session_id != $excludingSession
            ORDER BY id DESC LIMIT 1
          """.query[CaseRow].run().headOption.map(_.toCase)

    override def leaseNext(workerId: String, leaseSeconds: Int, now: Instant, caseId: Option[Long]): IO[Option[TriageCase]] =
      IO.blocking:
        // Lease timestamps are compared as strings - truncate to keep a fixed-width ISO format
        val nowStr = now.truncatedTo(ChronoUnit.SECONDS).toString
        val until = now.truncatedTo(ChronoUnit.SECONDS).plusSeconds(leaseSeconds.toLong).toString
        val leasable = CaseStatus.leasable.map(_.id)
        transact(ds):
          val candidates = sql"""
            SELECT c.id, c.status FROM triage_cases c JOIN triage_sessions s ON s.id = c.session_id
            WHERE (c.lease_until IS NULL OR c.lease_until < $nowStr)
            ORDER BY CASE c.novelty WHEN ${Novelty.New.id} THEN 0 WHEN ${Novelty.ContinuousChanged.id} THEN 1 ELSE 2 END,
                     s.created_at DESC, c.id
          """.query[(Long, String)].run()
          candidates.find((id, status) => leasable.contains(status) && caseId.forall(_ == id)).flatMap: (caseId, _) =>
            sql"""
              UPDATE triage_cases SET lease_owner = $workerId, lease_until = $until, updated_at = $nowStr
              WHERE id = $caseId
            """.update.run()
            sql"SELECT id, session_id, project_name, build_url, failure_kind, failure_reasons, novelty, secondary_base_status, category, status, summary, repro_rung, prior_case_id, issue_url, tracked_issue_url, pr_url, lease_owner, lease_until, updated_at FROM triage_cases WHERE id = $caseId".query[CaseRow].run().headOption.map(_.toCase)

    override def heartbeat(caseId: Long, workerId: String, leaseSeconds: Int, now: Instant): IO[Boolean] =
      IO.blocking:
        val until = now.truncatedTo(ChronoUnit.SECONDS).plusSeconds(leaseSeconds.toLong).toString
        connect(ds):
          sql"""
            UPDATE triage_cases SET lease_until = $until
            WHERE id = $caseId AND lease_owner = $workerId
          """.update.run() > 0

    override def updateCase(caseId: Long, update: CaseUpdate, now: Instant): IO[Boolean] =
      IO.blocking:
        transact(ds):
          sql"SELECT id, session_id, project_name, build_url, failure_kind, failure_reasons, novelty, secondary_base_status, category, status, summary, repro_rung, prior_case_id, issue_url, tracked_issue_url, pr_url, lease_owner, lease_until, updated_at FROM triage_cases WHERE id = $caseId".query[CaseRow].run().headOption match
            case None                                                          => false
            case Some(row) if !row.leaseOwner.contains(update.workerId)        => false
            case Some(row) =>
              val c = row.toCase
              val releaseLease = update.releaseLease
              sql"""
                UPDATE triage_cases SET
                  status = ${update.status.getOrElse(c.status).id},
                  category = ${update.category.getOrElse(c.category).id},
                  novelty = ${update.novelty.getOrElse(c.novelty).id},
                  failure_kind = ${update.failureKind.getOrElse(c.failureKind).id},
                  summary = ${update.summary.orElse(c.summary)},
                  repro_rung = ${update.reproRung.getOrElse(c.reproRung)},
                  issue_url = ${update.issueUrl.orElse(c.issueUrl)},
                  tracked_issue_url = ${update.trackedIssueUrl.orElse(c.trackedIssueUrl)},
                  pr_url = ${update.prUrl.orElse(c.prUrl)},
                  lease_owner = ${if releaseLease then Option.empty[String] else c.leaseOwner},
                  lease_until = ${if releaseLease then Option.empty[String] else c.leaseUntil.map(_.toString)},
                  updated_at = ${now.toString}
                WHERE id = $caseId
              """.update.run() > 0

    override def resetCase(caseId: Long, now: Instant, fresh: Boolean): IO[Boolean] =
      IO.blocking:
        val freshFlag = if fresh then 1 else 0
        connect(ds):
          sql"""
            UPDATE triage_cases SET status = ${CaseStatus.Pending.id}, lease_owner = NULL, lease_until = NULL,
              fresh_start = $freshFlag, updated_at = ${now.toString}
            WHERE id = $caseId
          """.update.run() > 0

    override def takeFreshStart(caseId: Long): IO[Boolean] =
      IO.blocking:
        transact(ds):
          val fresh = sql"SELECT fresh_start FROM triage_cases WHERE id = $caseId".query[Int].run().headOption.contains(1)
          if fresh then sql"UPDATE triage_cases SET fresh_start = 0 WHERE id = $caseId".update.run()
          fresh

    override def editCase(
        caseId: Long,
        edit: ManualCaseEdit,
        user: String,
        now: Instant
    ): IO[Option[Map[String, (String, String)]]] =
      IO.blocking:
        val nowStr = now.toString
        transact(ds):
          sql"SELECT id, session_id, project_name, build_url, failure_kind, failure_reasons, novelty, secondary_base_status, category, status, summary, repro_rung, prior_case_id, issue_url, tracked_issue_url, pr_url, lease_owner, lease_until, updated_at FROM triage_cases WHERE id = $caseId"
            .query[CaseRow]
            .run()
            .headOption
            .map(_.toCase)
            .map: current =>
              val changes = edit.changes(current)
              if changes.nonEmpty then
                sql"""
                  UPDATE triage_cases SET
                    status = ${edit.status.id}, category = ${edit.category.id}, failure_kind = ${edit.failureKind.id},
                    novelty = ${edit.novelty.id}, summary = ${edit.summary}, repro_rung = ${edit.reproRung},
                    issue_url = ${edit.issueUrl}, tracked_issue_url = ${edit.trackedIssueUrl}, pr_url = ${edit.prUrl},
                    lease_owner = NULL, lease_until = NULL, updated_at = $nowStr
                  WHERE id = $caseId
                """.update.run()
                val details = changes.map((field, change) => field -> Map("from" -> change._1, "to" -> change._2)).asJson.spaces2
                sql"""
                  INSERT INTO triage_stage_runs (case_id, stage, agent, model, started_at, finished_at, outcome, result_json)
                  VALUES ($caseId, 'manual-edit', ${Option.empty[String]}, ${Option.empty[String]}, $nowStr, $nowStr,
                          ${s"edited by $user"}, $details)
                """.update.run()
              changes

    override def addStageRun(caseId: Long, report: StageRunReport): IO[Long] =
      IO.blocking:
        transact(ds):
          sql"""
            INSERT INTO triage_stage_runs (case_id, stage, agent, model, started_at, finished_at, outcome, result_json)
            VALUES ($caseId, ${report.stage}, ${report.agent}, ${report.model}, ${report.startedAt.toString},
                    ${report.finishedAt.map(_.toString)}, ${report.outcome}, ${report.resultJson})
          """.update.run()
          sql"SELECT last_insert_rowid()".query[Long].run().head

    override def listStageRuns(caseId: Long): IO[List[StageRun]] =
      IO.blocking:
        connect(ds):
          sql"""
            SELECT id, case_id, stage, agent, model, started_at, finished_at, outcome, result_json
            FROM triage_stage_runs WHERE case_id = $caseId ORDER BY id
          """.query[StageRunRow].run().toList.map(_.toStageRun)

    override def addArtifact(caseId: Long, upload: ArtifactUpload, now: Instant): IO[Long] =
      IO.blocking:
        val content = upload.content.take(MaxArtifactChars)
        transact(ds):
          sql"""
            INSERT INTO triage_artifacts (case_id, stage, kind, name, content, created_at)
            VALUES ($caseId, ${upload.stage}, ${upload.kind}, ${upload.name}, $content, ${now.toString})
          """.update.run()
          val id = sql"SELECT last_insert_rowid()".query[Long].run().head
          val sizes = sql"SELECT id, length(content) FROM triage_artifacts ORDER BY id DESC".query[(Long, Long)].run()
          val evicted = sizes.scanLeft(0L -> 0L)((acc, row) => (row._1, acc._2 + row._2)).drop(1).collect:
            case (artifactId, total) if total > MaxTotalArtifactChars => artifactId
          evicted.foreach(artifactId => sql"DELETE FROM triage_artifacts WHERE id = $artifactId".update.run())
          id

    override def listArtifacts(caseId: Long): IO[List[CaseArtifact]] =
      IO.blocking:
        connect(ds):
          sql"""
            SELECT id, case_id, stage, kind, name, content, created_at
            FROM triage_artifacts WHERE case_id = $caseId ORDER BY id
          """.query[ArtifactRow].run().toList.map(_.toArtifact)

    override def purgeExpired(olderThan: Instant): IO[(Int, Int)] =
      IO.blocking:
        val cutoff = olderThan.toString
        transact(ds):
          val artifacts = sql"DELETE FROM triage_artifacts WHERE created_at < $cutoff".update.run()
          // Published drafts keep title/body/links; reproducer files live in the gist by now
          val published = sql"""
            SELECT id, content_json FROM triage_drafts
            WHERE state = ${DraftState.Published.id} AND updated_at < $cutoff AND content_json LIKE '%"content"%'
          """.query[(Long, String)].run()
          published.foreach: (id, json) =>
            io.circe.parser.decode[DraftContent](json).foreach: content =>
              val stripped = content.copy(files = Nil).asJson.noSpaces
              sql"UPDATE triage_drafts SET content_json = $stripped WHERE id = $id".update.run()
          (artifacts, published.size)

    override def insertDraft(caseId: Long, content: DraftContent, now: Instant): IO[Long] =
      IO.blocking:
        val nowStr = now.toString
        transact(ds):
          // A new draft of the same kind supersedes unpublished ones
          sql"""
            UPDATE triage_drafts SET state = ${DraftState.Rejected.id}, updated_at = $nowStr
            WHERE case_id = $caseId AND state IN (${DraftState.AwaitingApproval.id}, ${DraftState.Approved.id})
              AND json_extract(content_json, '$$.kind') = ${content.kind.id}
          """.update.run()
          sql"""
            INSERT INTO triage_drafts (case_id, content_json, digest, state, created_at, updated_at)
            VALUES ($caseId, ${content.asJson.noSpaces}, ${content.digest}, ${DraftState.AwaitingApproval.id}, $nowStr, $nowStr)
          """.update.run()
          sql"SELECT last_insert_rowid()".query[Long].run().head

    override def getDraft(id: Long): IO[Option[TriageDraft]] =
      IO.blocking:
        connect(ds):
          sql"""
            SELECT id, case_id, content_json, digest, state, edited_by, approved_by, approved_digest, published_url,
                   gist_url, created_at, updated_at
            FROM triage_drafts WHERE id = $id
          """.query[DraftRow].run().headOption.map(_.toDraft)

    override def listDrafts(states: List[DraftState]): IO[List[TriageDraft]] =
      IO.blocking:
        val wanted = states.map(_.id).toSet
        connect(ds):
          sql"""
            SELECT id, case_id, content_json, digest, state, edited_by, approved_by, approved_digest, published_url,
                   gist_url, created_at, updated_at
            FROM triage_drafts ORDER BY id DESC
          """.query[DraftRow].run().toList.filter(r => wanted.contains(r.state)).map(_.toDraft)

    override def listDraftsForCase(caseId: Long): IO[List[TriageDraft]] =
      IO.blocking:
        connect(ds):
          sql"""
            SELECT id, case_id, content_json, digest, state, edited_by, approved_by, approved_digest, published_url,
                   gist_url, created_at, updated_at
            FROM triage_drafts WHERE case_id = $caseId ORDER BY id DESC
          """.query[DraftRow].run().toList.map(_.toDraft)

    override def updateDraftContent(id: Long, content: DraftContent, editedBy: String, now: Instant): IO[Boolean] =
      IO.blocking:
        connect(ds):
          // Editing invalidates any previous approval
          sql"""
            UPDATE triage_drafts SET content_json = ${content.asJson.noSpaces}, digest = ${content.digest},
              state = ${DraftState.AwaitingApproval.id}, edited_by = $editedBy, approved_by = NULL,
              approved_digest = NULL, updated_at = ${now.toString}
            WHERE id = $id AND state IN (${DraftState.AwaitingApproval.id}, ${DraftState.Approved.id})
          """.update.run() > 0

    override def setDraftState(id: Long, from: List[DraftState], to: DraftState, user: String, now: Instant): IO[Boolean] =
      IO.blocking:
        transact(ds):
          sql"SELECT state, digest FROM triage_drafts WHERE id = $id".query[(String, String)].run().headOption match
            case Some((state, digest)) if from.map(_.id).contains(state) =>
              val (approvedBy, approvedDigest) =
                if to == DraftState.Approved then (Some(user), Some(digest)) else (Option.empty[String], Option.empty[String])
              sql"""
                UPDATE triage_drafts SET state = ${to.id}, approved_by = $approvedBy, approved_digest = $approvedDigest,
                  updated_at = ${now.toString}
                WHERE id = $id
              """.update.run() > 0
            case _ => false

    override def markDraftPublished(
        id: Long,
        digest: String,
        publishedUrl: String,
        gistUrl: Option[String],
        now: Instant
    ): IO[Boolean] =
      IO.blocking:
        val nowStr = now.toString
        transact(ds):
          sql"""
            SELECT id, case_id, content_json, digest, state, edited_by, approved_by, approved_digest, published_url,
                   gist_url, created_at, updated_at
            FROM triage_drafts WHERE id = $id
          """.query[DraftRow].run().headOption.map(_.toDraft) match
            case Some(draft) if draft.isPublishable && draft.digest == digest =>
              sql"""
                UPDATE triage_drafts SET state = ${DraftState.Published.id}, published_url = $publishedUrl,
                  gist_url = $gistUrl, updated_at = $nowStr
                WHERE id = $id
              """.update.run()
              draft.content.kind match
                case DraftKind.Issue =>
                  sql"""
                    UPDATE triage_cases SET status = ${CaseStatus.Reported.id}, issue_url = $publishedUrl,
                      tracked_issue_url = $publishedUrl, updated_at = $nowStr
                    WHERE id = ${draft.caseId}
                  """.update.run()
                case DraftKind.PullRequest =>
                  sql"""
                    UPDATE triage_cases SET status = ${CaseStatus.PrOpen.id}, pr_url = $publishedUrl, updated_at = $nowStr
                    WHERE id = ${draft.caseId}
                  """.update.run()
              true
            case _ => false

    override def listTracked(): IO[List[TriageCase]] =
      IO.blocking:
        val done = List(CaseStatus.Fixed, CaseStatus.Resolved, CaseStatus.WontFix, CaseStatus.Flaky).map(_.id).toSet
        connect(ds):
          sql"""
            SELECT id, session_id, project_name, build_url, failure_kind, failure_reasons, novelty, secondary_base_status, category, status, summary, repro_rung, prior_case_id, issue_url, tracked_issue_url, pr_url, lease_owner, lease_until, updated_at
            FROM triage_cases
            WHERE issue_url IS NOT NULL OR tracked_issue_url IS NOT NULL OR pr_url IS NOT NULL
               OR status IN (${CaseStatus.NotReproduced.id}, ${CaseStatus.NeedsHuman.id})
          """.query[CaseRow].run().toList.map(_.toCase).filterNot(c => done.contains(c.status.id))

    override def applyTracking(caseId: Long, update: TrackingUpdate, now: Instant): IO[Boolean] =
      IO.blocking:
        connect(ds):
          sql"""
            UPDATE triage_cases SET status = ${update.status.id},
              tracked_issue_url = COALESCE(${update.trackedIssueUrl}, tracked_issue_url),
              summary = CASE WHEN ${update.note} IS NULL THEN summary
                             ELSE COALESCE(summary || char(10), '') || ${update.note} END,
              updated_at = ${now.toString}
            WHERE id = $caseId
          """.update.run() > 0

    override def createWorkerToken(label: String, githubUser: String): IO[String] =
      IO.blocking:
        val bytes = new Array[Byte](32)
        java.security.SecureRandom().nextBytes(bytes)
        val token = "tw_" + bytes.map("%02x".format(_)).mkString
        connect(ds):
          sql"""
            INSERT INTO worker_tokens (token_hash, label, github_user, created_at)
            VALUES (${sha256(token)}, $label, $githubUser, ${Instant.now().toString})
          """.update.run()
        token

    override def validateWorkerToken(token: String): IO[Option[String]] =
      IO.blocking:
        val hash = sha256(token)
        connect(ds):
          val user = sql"SELECT github_user FROM worker_tokens WHERE token_hash = $hash AND revoked = 0"
            .query[String]
            .run()
            .headOption
          if user.isDefined then
            sql"UPDATE worker_tokens SET last_used_at = ${Instant.now().toString} WHERE token_hash = $hash".update.run()
          user

  // Row types for database mapping
  private case class SessionRow(
      id: Long,
      targetBuildId: String,
      targetScalaVersion: String,
      baseBuildId: String,
      baseScalaVersion: String,
      secondaryBaseBuildId: Option[String],
      secondaryBaseScalaVersion: Option[String],
      trigger: String,
      createdBy: String,
      createdAt: String
  ) derives DbCodec:
    def toSession: TriageSession =
      TriageSession(
        id = id,
        targetBuildId = targetBuildId,
        targetScalaVersion = targetScalaVersion,
        baseBuildId = baseBuildId,
        baseScalaVersion = baseScalaVersion,
        secondaryBaseBuildId = secondaryBaseBuildId,
        secondaryBaseScalaVersion = secondaryBaseScalaVersion,
        trigger = SessionTrigger.unsafeFromId(trigger),
        createdBy = createdBy,
        createdAt = Instant.parse(createdAt)
      )

  private case class CaseRow(
      id: Long,
      sessionId: Long,
      projectName: String,
      buildUrl: String,
      failureKind: String,
      failureReasons: String,
      novelty: String,
      secondaryBaseStatus: Option[String],
      category: String,
      status: String,
      summary: Option[String],
      reproRung: Int,
      priorCaseId: Option[Long],
      issueUrl: Option[String],
      trackedIssueUrl: Option[String],
      prUrl: Option[String],
      leaseOwner: Option[String],
      leaseUntil: Option[String],
      updatedAt: String
  ) derives DbCodec:
    def toCase: TriageCase =
      TriageCase(
        id = id,
        sessionId = sessionId,
        projectName = projectName,
        buildUrl = buildUrl,
        failureKind = FailureKind.unsafeFromId(failureKind),
        failureReasons = failureReasons.split(",").toList.filter(_.nonEmpty),
        novelty = Novelty.unsafeFromId(novelty),
        secondaryBaseStatus = secondaryBaseStatus,
        category = TriageCategory.unsafeFromId(category),
        status = CaseStatus.unsafeFromId(status),
        summary = summary,
        reproRung = reproRung,
        priorCaseId = priorCaseId,
        issueUrl = issueUrl,
        trackedIssueUrl = trackedIssueUrl,
        prUrl = prUrl,
        leaseOwner = leaseOwner,
        leaseUntil = leaseUntil.map(Instant.parse),
        updatedAt = Instant.parse(updatedAt)
      )

  private case class StageRunRow(
      id: Long,
      caseId: Long,
      stage: String,
      agent: Option[String],
      model: Option[String],
      startedAt: String,
      finishedAt: Option[String],
      outcome: String,
      resultJson: Option[String]
  ) derives DbCodec:
    def toStageRun: StageRun =
      StageRun(id, caseId, stage, agent, model, Instant.parse(startedAt), finishedAt.map(Instant.parse), outcome, resultJson)

  private case class ArtifactRow(
      id: Long,
      caseId: Long,
      stage: String,
      kind: String,
      name: String,
      content: String,
      createdAt: String
  ) derives DbCodec:
    def toArtifact: CaseArtifact = CaseArtifact(id, caseId, stage, kind, name, content, Instant.parse(createdAt))

  private case class DraftRow(
      id: Long,
      caseId: Long,
      contentJson: String,
      digest: String,
      state: String,
      editedBy: Option[String],
      approvedBy: Option[String],
      approvedDigest: Option[String],
      publishedUrl: Option[String],
      gistUrl: Option[String],
      createdAt: String,
      updatedAt: String
  ) derives DbCodec:
    def toDraft: TriageDraft =
      TriageDraft(
        id = id,
        caseId = caseId,
        content = io.circe.parser.decode[DraftContent](contentJson).fold(throw _, identity),
        digest = digest,
        state = DraftState.unsafeFromId(state),
        editedBy = editedBy,
        approvedBy = approvedBy,
        approvedDigest = approvedDigest,
        publishedUrl = publishedUrl,
        gistUrl = gistUrl,
        createdAt = Instant.parse(createdAt),
        updatedAt = Instant.parse(updatedAt)
      )
