package dashboard.core

import java.time.Instant
import munit.FunSuite

class BaselineTest extends FunSuite:

  private def build(id: String, version: String, day: Int): BuildInfo =
    BuildInfo(id, version, Instant.parse(f"2026-10-$day%02dT00:00:00Z"), 100)

  private val builds = List(
    build("3.3.6", "3.3.6", 1),
    build("3.3.7-RC1", "3.3.7-RC1", 3),
    build("3.3.7", "3.3.7", 5),
    build("lts-nightly", "3.3.8-RC1-bin-20261010-abcdef0-NIGHTLY", 10),
    build("3.8.0", "3.8.0", 2),
    build("3.8.1-RC1", "3.8.1-RC1", 4),
    build("scheduled_old", "3.9.1-RC1-bin-20261001-1111111-NIGHTLY", 1),
    build("scheduled_3.8.2-RC1-bin-20261006-2222222-NIGHTLY", "3.8.2-RC1-bin-20261006-2222222-NIGHTLY", 6),
    build("custom-run", "3.8.2-RC1-bin-20261008-3333333-NIGHTLY", 8),
    build("scheduled_3.8.2-RC1-bin-20261013-4444444-NIGHTLY", "3.8.2-RC1-bin-20261013-4444444-NIGHTLY", 13)
  )

  private def target(id: String) = builds.find(_.buildId == id).get

  test("LTS nightly compares against the latest stable release of its series"):
    val result = Baseline.resolve(target("lts-nightly"), builds)
    assertEquals(result.map(_.primary.build.buildId), Some("3.3.7"))
    assertEquals(result.map(_.primary.strategy), Some(Baseline.Strategy.LastReleaseInSeries))
    assertEquals(result.flatMap(_.secondary), None)

  test("LTS release compares against an older release, never itself"):
    assertEquals(Baseline.resolve(target("3.3.7"), builds).map(_.primary.build.buildId), Some("3.3.7-RC1"))

  test("Next nightly compares against the previous scheduled build, then the latest release"):
    val candidates = Baseline.candidates(target("scheduled_3.8.2-RC1-bin-20261013-4444444-NIGHTLY"), builds)
    assertEquals(
      candidates.map(_.build.buildId),
      List("scheduled_3.8.2-RC1-bin-20261006-2222222-NIGHTLY", "3.8.1-RC1")
    )

  test("Next nightly uses the last release of the series as the secondary base"):
    val result = Baseline.resolve(target("scheduled_3.8.2-RC1-bin-20261013-4444444-NIGHTLY"), builds)
    assertEquals(result.map(_.primary.build.buildId), Some("scheduled_3.8.2-RC1-bin-20261006-2222222-NIGHTLY"))
    assertEquals(result.flatMap(_.secondary).map(_.build.buildId), Some("3.8.1-RC1"))

  test("Next prefers the latest release of the same minor version"):
    val extra = builds :+ build("3.7.4", "3.7.4", 9)
    val candidates = Baseline.candidates(build("n", "3.8.2-RC1-bin-20261020-5555555-NIGHTLY", 20), extra)
    assertEquals(candidates.collect { case c if c.strategy == Baseline.Strategy.LastReleaseInSeries => c.build.buildId }, List("3.8.1-RC1"))

  test("Next without a release of the same minor falls back to the latest Next release"):
    val candidates = Baseline.candidates(build("n", "3.10.0-RC1-bin-20261020-5555555-NIGHTLY", 20), builds)
    assertEquals(candidates.map(_.build.buildId), List("scheduled_3.8.2-RC1-bin-20261013-4444444-NIGHTLY", "3.8.1-RC1"))

  test("scheduled builds from other series or later dates are ignored"):
    val candidates = Baseline.candidates(target("scheduled_3.8.2-RC1-bin-20261006-2222222-NIGHTLY"), builds)
    assertEquals(candidates.map(_.build.buildId), List("3.8.1-RC1"))

  test("no baseline when the series has no older release"):
    assertEquals(Baseline.resolve(target("3.3.6"), builds), None)

  test("triage reruns are never used as a baseline"):
    val extra = builds :+ build("triage-rerun_1_org/repo_1", "3.8.1", 12)
    val candidates = Baseline.candidates(target("scheduled_3.8.2-RC1-bin-20261013-4444444-NIGHTLY"), extra)
    assert(!candidates.exists(_.build.buildId.startsWith("triage-rerun")))
