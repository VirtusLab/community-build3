/** Which Scaladex projects fill the `maxProjectsCount` slots of the build config.
  *
  * Projects are ranked by:
  *   1. GitHub stars,
  *   2. Scaladex dependents (projects that depend on it),
  *   3. the newest Scala 3 version it was published with (old ones are likely unmaintained),
  *   4. size, as the number of published modules,
  *   5. coordinates, so the result never depends on the order Scaladex returns ties in.
  *
  * 1 and 2 come with the Scaladex search results. 3 and 4 are known only once a project is loaded,
  * so they decide only between projects that tie on 1 and 2 at the cut-off: that whole tier is loaded.
  * Without this the cut-off fell inside the ~600 projects with 0 stars, whose Scaladex order changes
  * from run to run, and every update swapped ~50 of them.
  */

/** Order of candidates before loading: stars, then dependents, then coordinates. */
val candidateOrdering: Ordering[StarredProject] =
  Ordering.by((p: StarredProject) => (-p.stars, -p.dependents, p.coordinates))

/** Ranking criteria known before loading a project. Candidates sharing it at the cut-off are all loaded. */
def candidateTier(p: StarredProject): (Int, Int) = (p.stars, p.dependents)

/** Newest Scala 3 version the project was published with, from its modules' `scala3-library_3` dependency. */
def newestScala3Version(targets: Seq[Target]): Option[SemVersion] =
  targets
    .flatMap(_.deps)
    .collect { case Dep(TargetId("org.scala-lang", "scala3-library_3"), version) =>
      SemVersion.unapply(version)
    }
    .flatten
    .maxOption

/** Full ranking of loaded candidates, best first. */
val loadedCandidateOrdering: Ordering[(StarredProject, LoadedProject)] =
  type Candidate = (StarredProject, LoadedProject)
  val newestScalaFirst = Ordering.Option(using Ordering[SemVersion]).reverse
  Ordering
    .by((c: Candidate) => (-c._1.stars, -c._1.dependents))
    .orElse(Ordering.by((c: Candidate) => newestScala3Version(c._2.targets))(using newestScalaFirst))
    .orElseBy((c: Candidate) => -c._2.targets.size)
    .orElseBy((c: Candidate) => c._1.coordinates)

/** Picks the best `slots` of the candidates.
  *
  * @param candidates
  *   sorted by [[candidateOrdering]]
  * @param load
  *   loads candidates in the order given; `None` for those that cannot be built (no testable modules, ...)
  */
def selectCandidates(
    candidates: IndexedSeq[StarredProject],
    slots: Int,
    load: Seq[StarredProject] => scala.concurrent.Future[Seq[Option[LoadedProject]]]
)(using scala.concurrent.ExecutionContext): scala.concurrent.Future[Seq[LoadedProject]] =
  import scala.concurrent.Future
  type Loaded = Vector[(StarredProject, LoadedProject)]
  def loadSlice(from: Int, until: Int): Future[Loaded] =
    val slice = candidates.slice(from, until)
    load(slice).map(results => slice.zip(results).collect { case (c, Some(l)) => (c, l) }.toVector)
  def done(loaded: Loaded): Seq[LoadedProject] =
    loaded.sorted(using loadedCandidateOrdering).take(slots).map(_._2)
  // Candidates [0, from) are loaded; `loaded` are those of them that can be built.
  def loop(from: Int, loaded: Loaded): Future[Seq[LoadedProject]] =
    if loaded.size >= slots then
      // The cut-off tier: load all of it, so later criteria decide between its members.
      val tier = candidateTier(loaded(slots - 1)._1)
      val tierEnd = candidates.indexWhere(c => candidateTier(c) != tier, from) match
        case -1 => candidates.size
        case i  => i
      if tierEnd <= from then Future.successful(done(loaded))
      else
        println(s"Cut-off tier (stars, dependents) = $tier: loading ${tierEnd - from} more candidates to rank it")
        loadSlice(from, tierEnd).map(more => done(loaded ++ more))
    else if from >= candidates.size then Future.successful(done(loaded))
    else
      val missing = slots - loaded.size
      // The first batch fills all slots, later ones '10 < 1/2n < 50' more to skip empty entries.
      val batch = if from == 0 then missing else missing + (missing / 2).max(10).min(50)
      if from > 0 then println(s"Filling remaining $missing slots, trying to load $batch next projects")
      loadSlice(from, from + batch).flatMap(more => loop(from + batch, loaded ++ more))
  if slots <= 0 then Future.successful(Nil) else loop(0, Vector.empty)
