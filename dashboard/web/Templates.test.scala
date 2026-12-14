package dashboard.web

import munit.FunSuite

import java.time.Instant
import scala.concurrent.duration.*

import dashboard.core.ComparisonResult
import dashboard.data.CacheEntryInfo

class CompareCacheStatusTest extends FunSuite:

  private val computedAt = Instant.parse("2026-12-13T14:02:00Z")
  private val info = CacheEntryInfo(computedAt, 30.minutes)

  test("formatCacheDuration rounds to minutes"):
    assertEquals(Templates.formatCacheDuration(20.seconds), "<1 min")
    assertEquals(Templates.formatCacheDuration(12.minutes + 40.seconds), "12 min")
    assertEquals(Templates.formatCacheDuration(2.hours), "2 h")
    assertEquals(Templates.formatCacheDuration(65.minutes), "1 h 5 min")

  test("cacheStatusText shows computed time, age and time to refresh"):
    assertEquals(
      Templates.cacheStatusText(info, computedAt.plusSeconds(12 * 60)),
      "Computed 2026-12-13 14:02 UTC · 12 min ago · refreshes in 18 min"
    )
    assertEquals(
      Templates.cacheStatusText(info, computedAt.plusSeconds(31 * 60)),
      "Computed 2026-12-13 14:02 UTC · 31 min ago · expired"
    )

  test("comparison results render cache status and a Refresh action only when cached"):
    val result = ComparisonResult(Some("3.10.2-RC2"), None, Some("3.11.0-RC1"), None, Nil, Nil, Nil, 5)
    val params = Templates.CompareParams(Some("3.10.2-RC2"), None, Some("3.11.0-RC1"), None)
    val now = computedAt.plusSeconds(12 * 60)

    val cached = Templates.comparisonResultsPartial(result, params, cacheInfo = Some(info), now = now)
    assert(cached.contains("Computed 2026-12-13 14:02 UTC · 12 min ago · refreshes in 18 min"), cached)
    assert(cached.contains("""hx-post="/compare/refresh""""), cached)
    assert(cached.contains("&quot;targetScalaVersion&quot;:&quot;3.11.0-RC1&quot;"), cached)

    val uncached = Templates.comparisonResultsPartial(result, params)
    assert(!uncached.contains("compare-cache-status"))
