package dashboard.data

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite

import java.time.Instant
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*

import dashboard.core.ComparisonResult

class InMemoryCacheTest extends FunSuite:

  private val start = Instant.parse("2026-12-13T12:00:00Z")

  private class Fixture(ttl: FiniteDuration = 30.minutes):
    val clock = AtomicReference(start)
    val computations = AtomicInteger(0)
    val cache = InMemoryCache[String, Int](ttl, maxSize = 10, now = () => clock.get())
    def advance(d: FiniteDuration): Unit = clock.updateAndGet(_.plusMillis(d.toMillis))
    def compute(value: Int): IO[Int] = IO.delay { computations.incrementAndGet(); value }

  test("getOrComputeWithMeta reports when the value was computed and when it expires"):
    val f = Fixture()
    val first = f.cache.getOrComputeWithMeta("k", f.compute(1)).unsafeRunSync()
    assertEquals(first.value, 1)
    assertEquals(first.info.createdAt, start)
    assertEquals(first.info.expiresAt, start.plusSeconds(30 * 60))

    f.advance(12.minutes)
    val hit = f.cache.getOrComputeWithMeta("k", f.compute(2)).unsafeRunSync()
    assertEquals(hit.value, 1, "cached value should be served")
    assertEquals(hit.info.createdAt, start)
    assertEquals(hit.info.age(f.clock.get()), 12.minutes)
    assertEquals(hit.info.remaining(f.clock.get()), 18.minutes)
    assertEquals(f.computations.get(), 1)

  test("getOrCompute keeps working for existing callers"):
    val f = Fixture()
    assertEquals(f.cache.getOrCompute("k", f.compute(1)).unsafeRunSync(), 1)
    assertEquals(f.cache.getOrCompute("k", f.compute(2)).unsafeRunSync(), 1)
    assertEquals(f.computations.get(), 1)

  test("expired entries are recomputed"):
    val f = Fixture(ttl = 10.minutes)
    f.cache.getOrCompute("k", f.compute(1)).unsafeRunSync()
    f.advance(11.minutes)
    val fresh = f.cache.getOrComputeWithMeta("k", f.compute(2)).unsafeRunSync()
    assertEquals(fresh.value, 2)
    assertEquals(fresh.info.createdAt, f.clock.get())
    assertEquals(f.computations.get(), 2)

  test("invalidate drops a single entry"):
    val f = Fixture()
    f.cache.put("a", 1).unsafeRunSync()
    f.cache.put("b", 2).unsafeRunSync()
    assert(f.cache.invalidate("a").unsafeRunSync())
    assert(!f.cache.invalidate("a").unsafeRunSync(), "second invalidate should report nothing removed")
    assertEquals(f.cache.get("a").unsafeRunSync(), None)
    assertEquals(f.cache.get("b").unsafeRunSync(), Some(2))

  test("invalidateWhere drops matching entries"):
    val f = Fixture()
    List("x1" -> 1, "x2" -> 2, "y" -> 3).foreach((k, v) => f.cache.put(k, v).unsafeRunSync())
    assertEquals(f.cache.invalidateWhere(_.startsWith("x")).unsafeRunSync(), 2)
    assertEquals(f.cache.get("y").unsafeRunSync(), Some(3))

  test("refresh recomputes and replaces the entry"):
    val f = Fixture()
    f.cache.getOrCompute("k", f.compute(1)).unsafeRunSync()
    f.advance(5.minutes)
    val refreshed = f.cache.refresh("k", f.compute(2)).unsafeRunSync()
    assertEquals(refreshed.value, 2)
    assertEquals(refreshed.info.createdAt, f.clock.get())
    assertEquals(f.cache.get("k").unsafeRunSync(), Some(2))

  test("refresh keeps the old entry when the computation fails"):
    val f = Fixture()
    f.cache.getOrCompute("k", f.compute(1)).unsafeRunSync()
    f.advance(5.minutes)
    val failed = f.cache.refresh("k", IO.raiseError(RuntimeException("ES down"))).attempt.unsafeRunSync()
    assert(failed.isLeft)
    val kept = f.cache.getWithMeta("k").unsafeRunSync()
    assertEquals(kept.map(_.value), Some(1))
    assertEquals(kept.map(_.info.createdAt), Some(start))

  test("refresh does not recompute entries younger than minAge"):
    val f = Fixture()
    f.cache.getOrCompute("k", f.compute(1)).unsafeRunSync()
    f.advance(10.seconds)
    assertEquals(f.cache.refresh("k", f.compute(2), minAge = 30.seconds).unsafeRunSync().value, 1)
    assertEquals(f.computations.get(), 1)
    f.advance(30.seconds)
    assertEquals(f.cache.refresh("k", f.compute(3), minAge = 30.seconds).unsafeRunSync().value, 3)
    assertEquals(f.computations.get(), 2)

  test("refresh computes a missing entry"):
    val f = Fixture()
    assertEquals(f.cache.refresh("k", f.compute(7), minAge = 30.seconds).unsafeRunSync().value, 7)

class ComparisonCacheTest extends FunSuite:

  private def result(stillPassing: Int) =
    ComparisonResult(Some("3.10.2-RC2"), None, Some("3.11.0-RC1"), None, Nil, Nil, Nil, stillPassing)

  test("comparison cache exposes metadata, refresh and invalidate per key"):
    val clock = AtomicReference(Instant.parse("2026-12-13T12:00:00Z"))
    val cache = ComparisonCache.inMemory(now = () => clock.get()).unsafeRunSync()
    val byVersion = ComparisonCache.Key.fromParams(Some("3.10.2-RC2"), None, Some("3.11.0-RC1"), None)
    val byBuildId = ComparisonCache.Key.fromParams(Some("3.10.2-RC2"), None, None, Some("scheduled_3.11.0-RC1"))

    cache.getOrCompute(byVersion, IO.pure(result(1))).unsafeRunSync()
    cache.getOrCompute(byBuildId, IO.pure(result(1))).unsafeRunSync()

    // Within the minimal refresh age the cached entry is served
    assertEquals(cache.refresh(byVersion, IO.pure(result(2))).unsafeRunSync().value.stillPassing, 1)

    clock.updateAndGet(_.plusSeconds(60))
    val refreshed = cache.refresh(byVersion, IO.pure(result(2))).unsafeRunSync()
    assertEquals(refreshed.value.stillPassing, 2)
    assertEquals(refreshed.info.createdAt, clock.get())
    // Other keys are untouched
    assertEquals(cache.get(byBuildId).unsafeRunSync().map(_.stillPassing), Some(1))

    assert(cache.invalidate(byBuildId).unsafeRunSync())
    val recomputed = cache.getOrComputeWithMeta(byBuildId, IO.pure(result(3))).unsafeRunSync()
    assertEquals(recomputed.value.stillPassing, 3)

class CacheManagerTest extends FunSuite:

  test("clear by name clears only that cache and rejects unknown names"):
    val manager = (
      for
        c <- ComparisonCache.inMemory()
        h <- HistoryCache.inMemory()
        b <- BuildsCache.inMemory()
        l <- LogsCache.inMemory()
        p <- ProjectsCache.inMemory()
        f <- FailureStreaksCache.inMemory()
        key = ComparisonCache.Key.fromParams(Some("a"), None, Some("b"), None)
        _ <- c.put(key, ComparisonResult(Some("a"), None, Some("b"), None, Nil, Nil, Nil, 0))
        _ <- b.getOrCompute(BuildsCache.Key.Latest, IO.pure(Nil))
      yield CacheManager(c, h, b, l, p, f)
    ).unsafeRunSync()

    assertEquals(manager.clear("comparisons").unsafeRunSync(), Some(1))
    assertEquals(manager.allStats.unsafeRunSync().builds.size, 1)
    assertEquals(manager.clear("nope").unsafeRunSync(), None)
    assertEquals(CacheManager.Names.toSet.size, ClearAllResult(0, 0, 0, 0, 0, 0).productArity)
