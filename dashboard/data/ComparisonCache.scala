package dashboard.data

import cats.effect.IO

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import dashboard.core.{
  BuildResult,
  ComparisonResult,
  FailureStreakInfo,
  ParsedLogs,
  ProjectHistory,
  ProjectName,
  ProjectsList
}

/** Metadata of a cached entry: when it was computed and how long it stays valid */
final case class CacheEntryInfo(
    createdAt: Instant,
    ttl: FiniteDuration
):
  def expiresAt: Instant = createdAt.plusMillis(ttl.toMillis)
  def isExpired(now: Instant): Boolean = now.isAfter(expiresAt)
  def age(now: Instant): FiniteDuration =
    math.max(0L, now.toEpochMilli - createdAt.toEpochMilli).millis
  def remaining(now: Instant): FiniteDuration =
    math.max(0L, expiresAt.toEpochMilli - now.toEpochMilli).millis

/** A value together with its cache metadata */
final case class Cached[V](value: V, info: CacheEntryInfo)

/** Generic in-memory cache with TTL */
class InMemoryCache[K, V](
    defaultTtl: FiniteDuration,
    maxSize: Int,
    now: () => Instant = () => Instant.now()
):
  private case class CacheEntry(result: V, info: CacheEntryInfo):
    def isExpired(at: Instant): Boolean = info.isExpired(at)

  private val cache = new ConcurrentHashMap[K, CacheEntry]()

  def getOrCompute(key: K, compute: IO[V]): IO[V] =
    getOrComputeWithMeta(key, compute).map(_.value)

  /** Like [[getOrCompute]], but also returns when the value was computed and when it expires */
  def getOrComputeWithMeta(key: K, compute: IO[V]): IO[Cached[V]] =
    getWithMeta(key).flatMap:
      case Some(cached) => IO.pure(cached)
      case None         => compute.flatMap(result => putWithMeta(key, result))

  def get(key: K): IO[Option[V]] = getWithMeta(key).map(_.map(_.value))

  def getWithMeta(key: K): IO[Option[Cached[V]]] =
    IO.delay:
      val at = now()
      Option(cache.get(key)).flatMap: entry =>
        if entry.isExpired(at) then
          cache.remove(key, entry)
          None
        else Some(Cached(entry.result, entry.info))

  def put(key: K, result: V): IO[Unit] = putWithMeta(key, result).void

  private def putWithMeta(key: K, result: V): IO[Cached[V]] =
    IO.delay:
      // Evict old entries if cache is too large
      if cache.size() >= maxSize then evictOldest()

      val entry = CacheEntry(result, CacheEntryInfo(now(), defaultTtl))
      cache.put(key, entry)
      Cached(entry.result, entry.info)

  /** Drop a single entry. Returns true if an entry was present. */
  def invalidate(key: K): IO[Boolean] =
    IO.delay(cache.remove(key) != null)

  /** Drop all entries whose key matches the predicate. Returns the number of removed entries. */
  def invalidateWhere(p: K => Boolean): IO[Int] =
    IO.delay:
      val keys = cache.keySet().asScala.filter(p).toList
      keys.count(k => cache.remove(k) != null)

  /** Recompute the value for a key and replace the cached entry.
    *
    * The old entry stays in place until the new value is computed, so a failing computation keeps serving the previous
    * result. If the current entry is younger than `minAge` it is returned as is, to avoid repeated recomputation of
    * the same key.
    */
  def refresh(key: K, compute: IO[V], minAge: FiniteDuration = Duration.Zero): IO[Cached[V]] =
    getWithMeta(key).flatMap:
      case Some(cached) if cached.info.age(now()) < minAge => IO.pure(cached)
      case _                                                => compute.flatMap(result => putWithMeta(key, result))

  /** Clear all entries from the cache */
  def clear(): IO[Int] =
    IO.delay:
      val size = cache.size()
      cache.clear()
      size

  /** Get current cache statistics */
  def stats: IO[CacheStats] =
    IO.delay:
      val at = now()
      val entries = cache.entrySet().asScala.toList
      val expired = entries.count(_.getValue.isExpired(at))
      CacheStats(
        size = entries.size,
        expiredCount = expired,
        activeCount = entries.size - expired
      )

  private def evictOldest(): Unit =
    val at = now()
    // First, remove expired entries
    cache.entrySet().removeIf(e => e.getValue.isExpired(at))

    // If still too large, remove oldest entries
    if cache.size() >= maxSize then
      val toRemove = cache
        .entrySet()
        .asScala
        .toList
        .sortBy(_.getValue.info.createdAt)
        .take(maxSize / 4)
      toRemove.foreach(e => cache.remove(e.getKey))

/** Cache statistics */
final case class CacheStats(
    size: Int,
    expiredCount: Int,
    activeCount: Int
)

/** Cache for comparison results to avoid re-querying Elasticsearch when filtering */
trait ComparisonCache:
  /** Get cached result or compute it */
  def getOrCompute(key: ComparisonCache.Key, compute: IO[ComparisonResult]): IO[ComparisonResult]

  /** Get cached result or compute it, together with the cache entry metadata */
  def getOrComputeWithMeta(
      key: ComparisonCache.Key,
      compute: IO[ComparisonResult]
  ): IO[Cached[ComparisonResult]]

  /** Recompute the result for a key and replace the cached entry (see [[InMemoryCache.refresh]]) */
  def refresh(
      key: ComparisonCache.Key,
      compute: IO[ComparisonResult],
      minAge: FiniteDuration = ComparisonCache.RefreshMinAge
  ): IO[Cached[ComparisonResult]]

  /** Drop a single cached entry */
  def invalidate(key: ComparisonCache.Key): IO[Boolean]

  /** Get cached result if available */
  def get(key: ComparisonCache.Key): IO[Option[ComparisonResult]]

  /** Store a result */
  def put(key: ComparisonCache.Key, result: ComparisonResult): IO[Unit]

  /** Clear all cached entries */
  def clear(): IO[Int]

  /** Get cache statistics */
  def stats: IO[CacheStats]

object ComparisonCache:
  /** Entries younger than this are not recomputed on refresh (protects Elasticsearch from refresh spam) */
  val RefreshMinAge: FiniteDuration = 30.seconds

  /** Cache key based on comparison parameters */
  final case class Key(
      baseScalaVersion: Option[String],
      baseBuildId: Option[String],
      targetScalaVersion: Option[String],
      targetBuildId: Option[String]
  ):
    def isValid: Boolean =
      (baseScalaVersion.isDefined || baseBuildId.isDefined) &&
        (targetScalaVersion.isDefined || targetBuildId.isDefined)

  object Key:
    def fromParams(
        baseScalaVersion: Option[String],
        baseBuildId: Option[String],
        targetScalaVersion: Option[String],
        targetBuildId: Option[String]
    ): Key = Key(baseScalaVersion, baseBuildId, targetScalaVersion, targetBuildId)

  /** Create an in-memory cache with TTL */
  def inMemory(
      ttl: FiniteDuration = 30.minutes,
      maxSize: Int = 100,
      now: () => Instant = () => Instant.now()
  ): IO[ComparisonCache] =
    IO.delay:
      val underlying = new InMemoryCache[Key, ComparisonResult](ttl, maxSize, now)
      new ComparisonCache:
        override def getOrCompute(key: Key, compute: IO[ComparisonResult]): IO[ComparisonResult] =
          underlying.getOrCompute(key, compute)
        override def getOrComputeWithMeta(key: Key, compute: IO[ComparisonResult]): IO[Cached[ComparisonResult]] =
          underlying.getOrComputeWithMeta(key, compute)
        override def refresh(
            key: Key,
            compute: IO[ComparisonResult],
            minAge: FiniteDuration
        ): IO[Cached[ComparisonResult]] =
          underlying.refresh(key, compute, minAge)
        override def invalidate(key: Key): IO[Boolean] = underlying.invalidate(key)
        override def get(key: Key): IO[Option[ComparisonResult]] =
          underlying.get(key)
        override def put(key: Key, result: ComparisonResult): IO[Unit] =
          underlying.put(key, result)
        override def clear(): IO[Int] = underlying.clear()
        override def stats: IO[CacheStats] = underlying.stats

/** Cache for project history to avoid re-querying Elasticsearch when filtering */
trait HistoryCache:
  /** Get cached history or compute it */
  def getOrCompute(projectName: ProjectName, compute: IO[ProjectHistory]): IO[ProjectHistory]

  /** Clear all cached entries */
  def clear(): IO[Int]

  /** Get cache statistics */
  def stats: IO[CacheStats]

object HistoryCache:
  /** Create an in-memory cache with TTL */
  def inMemory(ttl: FiniteDuration = 30.minutes, maxSize: Int = 200): IO[HistoryCache] =
    IO.delay:
      val underlying = new InMemoryCache[ProjectName, ProjectHistory](ttl, maxSize)
      new HistoryCache:
        override def getOrCompute(projectName: ProjectName, compute: IO[ProjectHistory]): IO[ProjectHistory] =
          underlying.getOrCompute(projectName, compute)
        override def clear(): IO[Int] = underlying.clear()
        override def stats: IO[CacheStats] = underlying.stats

/** Cache for build results (by scala version or build ID) */
trait BuildsCache:
  /** Get cached builds or compute them */
  def getOrCompute(key: BuildsCache.Key, compute: IO[List[BuildResult]]): IO[List[BuildResult]]

  /** Clear all cached entries */
  def clear(): IO[Int]

  /** Get cache statistics */
  def stats: IO[CacheStats]

object BuildsCache:
  /** Cache key - either by scala version or by build ID */
  enum Key:
    case ByScalaVersion(version: String)
    case ByBuildId(buildId: String)
    case Latest

  /** Create an in-memory cache with TTL */
  def inMemory(ttl: FiniteDuration = 10.minutes, maxSize: Int = 50): IO[BuildsCache] =
    IO.delay:
      val underlying = new InMemoryCache[Key, List[BuildResult]](ttl, maxSize)
      new BuildsCache:
        override def getOrCompute(key: Key, compute: IO[List[BuildResult]]): IO[List[BuildResult]] =
          underlying.getOrCompute(key, compute)
        override def clear(): IO[Int] = underlying.clear()
        override def stats: IO[CacheStats] = underlying.stats

/** Cache for build logs - longer TTL since logs are stable once stored */
trait LogsCache:
  /** Get cached logs or compute them */
  def getOrCompute(key: LogsCache.Key, compute: IO[ParsedLogs]): IO[ParsedLogs]

  /** Clear all cached entries */
  def clear(): IO[Int]

  /** Get cache statistics */
  def stats: IO[CacheStats]

object LogsCache:
  /** Cache key - project name + build ID */
  final case class Key(projectName: String, buildId: String)

  /** Create an in-memory cache with TTL - logs are stable so use longer TTL */
  def inMemory(ttl: FiniteDuration = 2.hours, maxSize: Int = 100): IO[LogsCache] =
    IO.delay:
      val underlying = new InMemoryCache[Key, ParsedLogs](ttl, maxSize)
      new LogsCache:
        override def getOrCompute(key: Key, compute: IO[ParsedLogs]): IO[ParsedLogs] =
          underlying.getOrCompute(key, compute)
        override def clear(): IO[Int] = underlying.clear()
        override def stats: IO[CacheStats] = underlying.stats

/** Cache for all projects list */
trait ProjectsCache:
  /** Get cached projects list or compute it */
  def getOrCompute(compute: IO[ProjectsList]): IO[ProjectsList]

  /** Clear the cache */
  def clear(): IO[Int]

  /** Get cache statistics */
  def stats: IO[CacheStats]

object ProjectsCache:
  /** Create an in-memory cache with TTL */
  def inMemory(ttl: FiniteDuration = 15.minutes): IO[ProjectsCache] =
    IO.delay:
      // Single-entry cache (just use Unit as key)
      val underlying = new InMemoryCache[Unit, ProjectsList](ttl, 1)
      new ProjectsCache:
        override def getOrCompute(compute: IO[ProjectsList]): IO[ProjectsList] =
          underlying.getOrCompute((), compute)
        override def clear(): IO[Int] = underlying.clear()
        override def stats: IO[CacheStats] = underlying.stats

/** Cache for failure streaks (info per project) - expensive to compute */
trait FailureStreaksCache:
  /** Get cached failure streaks or compute them */
  def getOrCompute(
      key: FailureStreaksCache.Key,
      compute: IO[Map[ProjectName, FailureStreakInfo]]
  ): IO[Map[ProjectName, FailureStreakInfo]]

  /** Clear all cached entries */
  def clear(): IO[Int]

  /** Get cache statistics */
  def stats: IO[CacheStats]

object FailureStreaksCache:
  /** Cache key - by scala version or build ID */
  final case class Key(scalaVersion: Option[String], buildId: Option[String])

  /** Create an in-memory cache with TTL */
  def inMemory(ttl: FiniteDuration = 15.minutes, maxSize: Int = 50): IO[FailureStreaksCache] =
    IO.delay:
      val underlying = new InMemoryCache[Key, Map[ProjectName, FailureStreakInfo]](ttl, maxSize)
      new FailureStreaksCache:
        override def getOrCompute(
            key: Key,
            compute: IO[Map[ProjectName, FailureStreakInfo]]
        ): IO[Map[ProjectName, FailureStreakInfo]] =
          underlying.getOrCompute(key, compute)
        override def clear(): IO[Int] = underlying.clear()
        override def stats: IO[CacheStats] = underlying.stats

/** Aggregated cache manager for clearing all caches */
trait CacheManager:
  /** Clear all caches and return total cleared entries */
  def clearAll(): IO[ClearAllResult]

  /** Clear a single cache by name (see [[CacheManager.Names]]). Returns None for an unknown name. */
  def clear(name: String): IO[Option[Int]]

  /** Get statistics for all caches */
  def allStats: IO[AllCacheStats]

final case class ClearAllResult(
    comparisons: Int,
    history: Int,
    builds: Int,
    logs: Int,
    projects: Int,
    failureStreaks: Int
):
  def total: Int = comparisons + history + builds + logs + projects + failureStreaks

final case class AllCacheStats(
    comparisons: CacheStats,
    history: CacheStats,
    builds: CacheStats,
    logs: CacheStats,
    projects: CacheStats,
    failureStreaks: CacheStats
)

object CacheManager:
  /** Names accepted by [[CacheManager.clear]], matching the fields of [[ClearAllResult]] */
  val Names: List[String] = List("comparisons", "history", "builds", "logs", "projects", "failureStreaks")

  def apply(
      comparisonCache: ComparisonCache,
      historyCache: HistoryCache,
      buildsCache: BuildsCache,
      logsCache: LogsCache,
      projectsCache: ProjectsCache,
      failureStreaksCache: FailureStreaksCache
  ): CacheManager = new CacheManager:
    override def clearAll(): IO[ClearAllResult] =
      for
        c <- comparisonCache.clear()
        h <- historyCache.clear()
        b <- buildsCache.clear()
        l <- logsCache.clear()
        p <- projectsCache.clear()
        f <- failureStreaksCache.clear()
      yield ClearAllResult(c, h, b, l, p, f)

    override def clear(name: String): IO[Option[Int]] =
      name match
        case "comparisons"    => comparisonCache.clear().map(Some(_))
        case "history"        => historyCache.clear().map(Some(_))
        case "builds"         => buildsCache.clear().map(Some(_))
        case "logs"           => logsCache.clear().map(Some(_))
        case "projects"       => projectsCache.clear().map(Some(_))
        case "failureStreaks" => failureStreaksCache.clear().map(Some(_))
        case _                => IO.pure(None)

    override def allStats: IO[AllCacheStats] =
      for
        c <- comparisonCache.stats
        h <- historyCache.stats
        b <- buildsCache.stats
        l <- logsCache.stats
        p <- projectsCache.stats
        f <- failureStreaksCache.stats
      yield AllCacheStats(c, h, b, l, p, f)
