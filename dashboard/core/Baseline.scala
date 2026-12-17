package dashboard.core

import io.circe.Codec

/** Selection of the baseline build a target build is compared against during triage.
  *
  *   - LTS series (3.3.x, 3.9.x): latest stable or RC release of the same series, older than and different from the
  *     tested version.
  *   - Scala Next: the last scheduled (weekly) build before the target. The last release of the series (same minor
  *     version, e.g. 3.8.x, otherwise any older Next release) is used as a secondary base, or as the primary one when
  *     there is no scheduled build.
  */
object Baseline:

  enum Strategy derives CanEqual:
    case LastScheduledBuild, LastReleaseInSeries

  object Strategy:
    given Codec[Strategy] = Codec.from(
      io.circe.Decoder.decodeString.map(Strategy.valueOf),
      io.circe.Encoder.encodeString.contramap(_.toString)
    )

  final case class Candidate(build: BuildInfo, strategy: Strategy) derives Codec.AsObject:
    def description: String = strategy match
      case Strategy.LastScheduledBuild  => s"last scheduled build (${build.scalaVersion})"
      case Strategy.LastReleaseInSeries => s"last release in series (${build.scalaVersion})"

  /** Primary base and, for Scala Next, the secondary (release) base */
  final case class Resolved(primary: Candidate, secondary: Option[Candidate])

  /** All baseline candidates for the target, best first. */
  def candidates(target: BuildInfo, builds: List[BuildInfo]): List[Candidate] =
    val series = ScalaSeries.fromScalaVersion(target.scalaVersion)
    // Reruns and config verification builds done by triage itself are never a baseline
    val sameSeries = builds.filter: b =>
      b.buildId != target.buildId && b.scalaVersion != target.scalaVersion &&
        b.kind != BuildKind.TriageRerun && b.kind != BuildKind.TriageVerify &&
        ScalaSeries.fromScalaVersion(b.scalaVersion) == series

    val releases = sameSeries.filter: b =>
      val tpe = VersionType.fromScalaVersion(b.scalaVersion)
      (tpe == VersionType.Stable || tpe == VersionType.RC) && isOlder(b.scalaVersion, target.scalaVersion)

    def latest(bs: List[BuildInfo]) =
      bs.sortBy(b => (SemVersion.unsafeApply(b.scalaVersion), b.lastTimestamp)).lastOption

    val sameMinor = releases.filter(b => minorVersion(b.scalaVersion) == minorVersion(target.scalaVersion))
    val lastReleases =
      (latest(sameMinor).toList ++ latest(releases).toList).map(Candidate(_, Strategy.LastReleaseInSeries))

    val lastScheduled =
      Option
        .when(series == ScalaSeries.Next):
          sameSeries
            .filter(b => b.kind == BuildKind.Scheduled && b.lastTimestamp.isBefore(target.lastTimestamp))
            .maxByOption(_.lastTimestamp)
            .map(Candidate(_, Strategy.LastScheduledBuild))
        .flatten

    (lastScheduled.toList ++ lastReleases).distinctBy(_.build.buildId)

  def resolve(target: BuildInfo, builds: List[BuildInfo]): Option[Resolved] =
    val all = candidates(target, builds)
    all.headOption.map: primary =>
      val secondary = Option
        .when(primary.strategy == Strategy.LastScheduledBuild):
          all.find(_.strategy == Strategy.LastReleaseInSeries)
        .flatten
      Resolved(primary, secondary)

  private def minorVersion(version: String): String = version.split('.').take(2).mkString(".")

  private def isOlder(candidate: String, target: String): Boolean =
    (SemVersion(candidate), SemVersion(target)) match
      case (Some(c), Some(t)) => t.isNewerThan(c)
      case _                  => false
