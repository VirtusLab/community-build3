package triage

import io.circe.Json
import java.sql.{Connection, DriverManager}
import scala.util.Using

final case class IndexedIssue(number: Int, url: String, title: String, state: String, stateReason: Option[String], labels: List[String], snippet: String)

/** Local full-text index of scala/scala3 issues (SQLite FTS5), synchronized incrementally through `gh api`.
  *
  * Used to find candidate duplicates cheaply before asking an agent to judge them.
  */
final class IssueIndex(dbFile: os.Path):

  os.makeDir.all(dbFile / os.up)
  Class.forName("org.sqlite.JDBC")

  private def connect[A](f: Connection => A): A =
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$dbFile"))(f)

  connect: c =>
    Using.resource(c.createStatement()): st =>
      st.execute("""
        CREATE TABLE IF NOT EXISTS issues (
          number INTEGER PRIMARY KEY, url TEXT NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL,
          state TEXT NOT NULL, state_reason TEXT, labels TEXT NOT NULL, updated_at TEXT NOT NULL
        )""")
      st.execute("CREATE VIRTUAL TABLE IF NOT EXISTS issues_fts USING fts5(title, body, labels, tokenize = 'porter unicode61')")
      st.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")

  def lastSync: Option[String] = connect: c =>
    Using.resource(c.prepareStatement("SELECT value FROM meta WHERE key = 'last_sync'")): ps =>
      val rs = ps.executeQuery()
      Option.when(rs.next())(rs.getString(1))

  def size: Int = connect: c =>
    Using.resource(c.createStatement())(_.executeQuery("SELECT COUNT(*) FROM issues").getInt(1))

  /** Insert or replace issues (pull requests are skipped). Returns the number of issues stored. */
  def upsert(issues: Iterator[Json], syncedAt: String): Int = connect: c =>
    c.setAutoCommit(false)
    var count = 0
    Using.resources(
      c.prepareStatement("INSERT OR REPLACE INTO issues VALUES (?, ?, ?, ?, ?, ?, ?, ?)"),
      c.prepareStatement("DELETE FROM issues_fts WHERE rowid = ?"),
      c.prepareStatement("INSERT INTO issues_fts (rowid, title, body, labels) VALUES (?, ?, ?, ?)")
    ): (insert, deleteFts, insertFts) =>
      issues.foreach: json =>
        val i = json.hcursor
        if i.downField("pull_request").failed then
          val number = i.get[Int]("number").getOrElse(0)
          val title = i.get[String]("title").getOrElse("")
          val body = i.get[String]("body").getOrElse("").take(20000)
          val labels = i.downField("labels").as[List[Json]].getOrElse(Nil).flatMap(_.hcursor.get[String]("name").toOption)
          insert.setInt(1, number)
          insert.setString(2, i.get[String]("html_url").getOrElse(""))
          insert.setString(3, title)
          insert.setString(4, body)
          insert.setString(5, i.get[String]("state").getOrElse("open"))
          insert.setString(6, i.get[String]("state_reason").toOption.orNull)
          insert.setString(7, labels.mkString(","))
          insert.setString(8, i.get[String]("updated_at").getOrElse(""))
          insert.executeUpdate()
          deleteFts.setInt(1, number)
          deleteFts.executeUpdate()
          insertFts.setInt(1, number)
          insertFts.setString(2, title)
          insertFts.setString(3, body)
          insertFts.setString(4, labels.mkString(" "))
          insertFts.executeUpdate()
          count += 1
    Using.resource(c.prepareStatement("INSERT OR REPLACE INTO meta VALUES ('last_sync', ?)")): ps =>
      ps.setString(1, syncedAt)
      ps.executeUpdate()
    c.commit()
    count

  /** Best matching issues for free text (error messages, exception names, code) */
  def search(text: String, limit: Int = 20): List[IndexedIssue] =
    IssueIndex.ftsQuery(text) match
      case None        => Nil
      case Some(query) =>
        connect: c =>
          Using.resource(
            c.prepareStatement(
              """SELECT i.number, i.url, i.title, i.state, i.state_reason, i.labels, snippet(issues_fts, 1, '', '', '…', 24)
                 FROM issues_fts JOIN issues i ON i.number = issues_fts.rowid
                 WHERE issues_fts MATCH ? ORDER BY bm25(issues_fts, 5.0, 1.0, 2.0) LIMIT ?"""
            )
          ): ps =>
            ps.setString(1, query)
            ps.setInt(2, limit)
            val rs = ps.executeQuery()
            Iterator
              .continually(rs.next())
              .takeWhile(identity)
              .map: _ =>
                IndexedIssue(
                  rs.getInt(1),
                  rs.getString(2),
                  rs.getString(3),
                  rs.getString(4),
                  Option(rs.getString(5)),
                  rs.getString(6).split(",").toList.filter(_.nonEmpty),
                  rs.getString(7)
                )
              .toList

object IssueIndex:
  private val Stop = Set("error", "errors", "scala", "found", "required", "with", "from", "this", "that", "value", "type", "while", "class", "object", "java", "lang")

  /** FTS5 query: distinctive words joined with OR, ranked by bm25 */
  def ftsQuery(text: String): Option[String] =
    val words = text
      .split("""[^A-Za-z0-9_]+""")
      .map(_.toLowerCase)
      .filter(w => w.length >= 4 && !w.forall(_.isDigit) && !Stop.contains(w))
      .distinct
      .take(30)
    Option.when(words.nonEmpty)(words.map(w => s"\"$w\"").mkString(" OR "))
