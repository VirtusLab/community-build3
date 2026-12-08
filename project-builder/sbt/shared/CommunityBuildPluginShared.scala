import sbt._
import sbt.Keys._
import sjsonnew._, LList.:*:
import sjsonnew.BasicJsonProtocol._
import sjsonnew.support.scalajson.unsafe.{Converter, Parser}
import sbt.protocol.testing.TestResult
import xsbti.compile.{CompileAnalysis, FileAnalysisStore}
import xsbti.{CompileFailed, Problem, Severity}
import scala.collection.JavaConverters._
import scala.collection.mutable

import Scala3CommunityBuild.{Utils => _, _}
import Scala3CommunityBuild.Utils.{
  LibraryDependency,
  isMigratingBuild,
  logOnce,
  testingModeForBuild
}
import TaskEvaluator.EvalResult
import CommunityBuildConfigFormats._

trait CommunityBuildPluginShared extends AutoPlugin {
  override def trigger = allRequirements

  val runBuild = inputKey[Unit]("")
  val moduleMappings = inputKey[Unit]("")
  // Evaluates the task graph planned by runBuild for a parallel build of all modules.
  // @transient: must never be cached (sbt 2), its value is set right before evaluation.
  @transient
  val runPlannedBuild = taskKey[Unit]("Internal OpenCB task, evaluated by runBuild")
  private val plannedBuild = new java.util.concurrent.atomic.AtomicReference[Task[Unit]]()

  import complete.DefaultParsers._

  lazy val customMavenRepoRepository = sys.env
    .get("CB_MVN_REPO_URL")
    .filter(_.nonEmpty)
    .map("Community Build Repo".at(_))
    .toSeq


  private lazy val scala3NightliesRepo = "The Scala Nightly Repository"
    .at("https://repo.scala-lang.org/artifactory/maven-nightlies/")

  private lazy val extraOpenCBMavenRepos =
    customMavenRepoRepository ++
      Seq(scala3NightliesRepo) 

  override def projectSettings = Seq(
    resolvers ++= extraOpenCBMavenRepos,
    // Fix for cyclic dependency when trying to use crossScalaVersion ~= ???
    crossScalaVersions := (thisProjectRef / crossScalaVersions).value,
    // Use explicitly required scala version, otherwise we might stumble onto the default projects Scala versions
    libraryDependencies ++= extraLibraryDependencies(
      buildScalaVersion = sys.props.get("communitybuild.scala").filter(_.nonEmpty),
      projectScalaVersion = (thisProjectRef / scalaVersion).value
    ),
    // Community build must not authenticate to remote repositories; clearCredentials reinforces this after ++.
    credentials := Nil,
    // Disable remote publish; runBuild only invokes publishLocal.
    // publish/skip alone also skips publishLocal in sbt, which breaks projects that shell out to
    // coursier (e.g. smithy4s genSmithy resolving smithy4s-protocol from ivy local).
    publish / skip := true,
    publishLocal / skip := false
  )

  private def extraLibraryDependencies(
      buildScalaVersion: Option[String],
      projectScalaVersion: String
  ): Seq[ModuleID] =
    if (!projectScalaVersion.startsWith("3.")) Nil
    else
      Scala3CommunityBuild.Utils
        .extraLibraryDependencies(
          buildScalaVersion.getOrElse(projectScalaVersion)
        )
        .map {
          case LibraryDependency(
                org,
                artifact,
                version,
                scalaColons
              ) =>
            scalaColons match {
              case 3 => org % artifact % version cross CrossVersion.full
              case 2 => org %% artifact % version
              case _ => org % artifact % version
            }
        }

  private def stripScala3Suffix(s: String) = s match {
    case WithExtractedScala3Suffix(prefix, _) => prefix; case _ => s
  }

  // Published artifact name, e.g. foo_3 or foo_sjs1_3. Under sbt 2 the platform is not part of
  // crossVersion, so add it back, otherwise JVM, JS and Native modules would share one name.
  private def crossVersionedName(
      module: ModuleID,
      platform: Option[String],
      sv: String,
      sbv: String
  ): String = {
    val name = (module.crossVersion, platform) match {
      case (_: sbt.librarymanagement.Disabled, _) => module.name
      case (_, Some(platform))                    => s"${module.name}_$platform"
      case _                                      => module.name
    }
    CrossVersion(module.crossVersion, sv, sbv).fold(name)(_(name))
  }

  val disableFatalWarnings =
    keyTransformCommand("disableFatalWarnings", Keys.scalacOptions) { (_, _) =>
      val flags = Seq("-Xfatal-warnings", "-Werror")
      (_: Scope, currentSettings: Seq[String]) => currentSettings.filterNot(flags.contains)
    }

  // Written from setCrossScalaVersions transforms evaluated in parallel by sbt's
  // EvaluateSettings pool — must be concurrent (mutable.HashMap livelocks under races).
  private val projectCrossScalaVersions =
    scala.collection.concurrent.TrieMap.empty[String, Seq[String]]

  /** Helper command used to update crossScalaVersion It's needed for sbt 1.7.x, which does force
    * exact match in `++ <scalaVersion>` command for defined crossScalaVersions,
    */
  val setCrossScalaVersions =
    projectBasedKeyTransformCommand(
      "setCrossScalaVersions",
      Keys.crossScalaVersions
    ) { (args, extracted) =>
      val scalaVersion = args.head
      val partialVersion = CrossVersion.partialVersion(scalaVersion)
      val targetsScala3 = partialVersion.exists(_._1 == 3)
      // sbt-projectmatrix builds (e.g. tapir) define separate Scala 2 and Scala 3 projects;
      // only builds without a dedicated Scala 3 project need their Scala 2 projects cross-built
      lazy val buildHasScala3Project = extracted.structure.allProjectRefs.exists { ref =>
        CrossVersion.partialVersion(extracted.get(ref / Keys.scalaVersion)).exists(_._1 == 3)
      }

      (ref: ProjectRef, currentCrossVersions: Seq[String]) => {
        val currentScalaVersion = extracted.get(ref / Keys.scalaVersion)
        projectCrossScalaVersions.putIfAbsent(
          ref.project,
          currentCrossVersions
            .diff(Seq(scalaVersion)) ++ // exclude current version
            sys.env
              .get("OVERRIDEN_SCALA_VERSION")
              .filterNot(_.isEmpty) // overriden before start of built tool
        )

        def updateVersion(fromVersion: String) = {
          logOnce(
            s"Changing crossVersion $fromVersion -> $scalaVersion in ${ref.project}/crossScalaVersions"
          )
          scalaVersion
        }
        def withCrossVersion(version: String) =
          (version -> CrossVersion.partialVersion(version))
        val crossVersionsWithPartial =
          currentCrossVersions.map(withCrossVersion).toMap
        val currentScalaWithPartial =
          Seq(currentScalaVersion).map(withCrossVersion).toMap
        val partialCrossVersions = crossVersionsWithPartial.values.toSet
        val allPartialVersions =
          crossVersionsWithPartial ++ currentScalaWithPartial

        type PartialVersion = Option[(Long, Long)]
        def mapVersions(versionsWithPartial: Map[String, PartialVersion]) =
          versionsWithPartial
            .map {
              case (version, Some((3, _))) if targetsScala3 =>
                updateVersion(version)
              case (version, `partialVersion`) => updateVersion(version)
              case (version, _)                => version // not changed
            }
            .toSeq
            .distinct

        allPartialVersions(currentScalaVersion) match {
          // Check currently used version of given project
          // Some projects only set scalaVersion, while leaving crossScalaVersions default, eg. softwaremill/tapir in xxx3, xxx2_13 projects
          case pv if partialCrossVersions.contains(pv) =>
            mapVersions(allPartialVersions)
          // Default scalaVersion is Scala 2, but the project cross-builds for Scala 3 (e.g. scalaVersion := 2.13.x, crossScalaVersions += 3.x)
          case _ if targetsScala3 && !buildHasScala3Project && partialCrossVersions.exists(_.exists(_._1 == 3)) =>
            mapVersions(allPartialVersions)
          case _ => // if version is not a part of cross version allow only current version
            val allowedCrossVersions = mapVersions(currentScalaWithPartial)
            logOnce(
              s"Limitting incorrect crossVersions $currentCrossVersions -> $allowedCrossVersions in ${ref.project}/crossScalaVersions"
            )
            allowedCrossVersions
        }
      }
    }

  /** Clears publish credentials on every project without triggering sbt 2 settings reapply. */
  val clearCredentials =
    projectBasedKeyTransformCommand("clearCredentials", Keys.credentials) { (_, _) =>
      (_: ProjectRef, _: Seq[Credentials]) => Nil
    }

  val mapScalacOptions =
    keyTransformCommand("mapScalacOptions", Keys.scalacOptions) {
      (args, extracted) => (scope: Scope, currentScalacOptions: Seq[String]) =>
        val scalaVersion = extracted.get(scope / Keys.scalaVersion)
        val safeArgs = args.map(Scala3CommunityBuild.Utils.splitScalacOptionArgs)
        val ignoredVersions = safeArgs.lift(2).getOrElse(Nil)
        val shouldIgnore = ignoredVersions.exists(scalaVersion.startsWith)
        val append = safeArgs.lift(0).getOrElse(Nil)
        lazy val (appendScala3Exclusive, appendScala3Inclusive) =
          append.partition { opt =>
            scala3ExclusiveFlags.exists(opt.contains(_))
          }
        // Make sure to not modify Scala 2 project scalacOptions
        // these can compiled as transitive dependency of custom startup task
        val filteredAppend =
          if (shouldIgnore) Nil
          else if (scalaVersion.startsWith("3.")) append
          else {
            appendScala3Exclusive.foreach { setting =>
              logOnce(
                s"Exclude Scala3 specific scalacOption `$setting` in Scala ${scalaVersion} module $scope"
              )
            }
            appendScala3Inclusive
          }

        val remove = safeArgs.lift(1).getOrElse(Nil)
        val filteredRemove =
          if (shouldIgnore) Nil
          else if (scalaVersion.startsWith("3.")) remove
          else remove ++ appendScala3Exclusive

        Scala3CommunityBuild.Utils.mapScalacOptions(
          scalaVersion = Some(scalaVersion),
          current = currentScalacOptions,
          append = filteredAppend,
          remove = filteredRemove
        )
    }

  // format: off
  val scala3ExclusiveFlags = Seq(
    "-source", "-rewrite", "-from-tasty", "-experimental",
    "-new-syntax", "-old-syntax", "-indent", "-no-indent",
    "-print-tasty", "-print-lines", "-uniqid", "-semanticdb-text", "-semanticdb-target",
    "-coverage-out", "-explain-types", "-scalajs",
    "-Vprofile" ,"-Vprofile-details" ,"-Vprofile-sorted-by", "-Vrepl-max-print-characters", "-Vrepl-max-print-elements",
    "-Wimplausible-patterns",
    "-Xcheck-macros", "-Xignore-scala2-macros", "-Ximplicit-search-limit",
    "-Ximport-suggestion-timeout", "-Xmax-inlined-trees", "-Xmax-inlines",
    "-Xprint-diff", "-Xprint-diff-del", "-Xprint-inline", "-Xprint-suspension",
    "-Xrepl-disable-display", "-Xsemanticdb",
    "-Xtarget", "-Xunchecked-java-output-version",
    "-Xverify-signatures", "-Xwiki-syntax",
    "-Ycc-debug", "-Ycc-log", "-Ycc-new", "-Ycc-print-setup",
    "-Ycheck-all-patmat", "-Ycheck-constraint-deps", "-Ycheck-mods", "-Ycheck-reentrant",
    "-Ycompile-scala2-library", "-Ycook-comments", "-Ycook-docs",
    "-Ydebug-error", "-Ydebug-flags", "-Ydebug-macros", "-Ydebug-missing-refs", "-Ydebug-names", "-Ydebug-pos", "-Ydebug-trace", "-Ydebug-tree-with-id", "-Ydebug-unpickling",
    "-Ydetailed-stats", "-Ydrop-comments", "-Ydrop-docs", "-Ydump-sbt-inc",
    "-Yexplain-lowlevel", "-Yexplicit-nulls",
    "-Yforce-inline-while-typing", "-Yforce-sbt-phases", "-Yforce-sbt-phases.", "-Yfrom-tasty-ignore-list",
    "-Yinstrument", "-Yinstrument-defs",
    "-Ykind-projector", "-Ylegacy-lazy-vals",
    "-Yno-decode-stacktraces", "-Yno-deep-subtypes", "-Yno-double-bindings", "-Yno-enrich-error-messages", "-Yno-experimental",
    "-Yno-kind-polymorphism", "-Yno-patmat-opt",
    "-Youtput-only-tasty", "-Yplain-printer",
    "-Yprint-debug", "-Yprint-debug-owners", "-Yprint-level", "-Yprint-pos", "-Yprint-pos-syms", "-Yprint-syms", "-Yprint-tasty",
    "-Yread-docs", "-Yrecheck-test", "-Yrequire-targetName", "-Yretain-trees",
    "-Ysafe-init", "-Ysafe-init-global", "-Yscala2-unpickler", "-Ysemanticdb", "-Yshow-print-errors",
    "-Yshow-suppressed-errors", "-Yshow-tree-ids", "-Yshow-var-bounds", "-Ytest-pickler",
    // Different semantics / input type
    "-opt",
 )
  // format: on
  import sbt.librarymanagement.InclExclRule
  val excludeLibraryDependency =
    keyTransformCommand(
      "excludeLibraryDependency",
      Keys.allExcludeDependencies
    ) { (args, extracted) => (scope, currentExcludeDependencies: Seq[InclExclRule]) =>
      val scalaVersion = extracted.get(scope / Keys.scalaVersion)
      val newRules = args
        .map(_.replace("{scalaVersion}", scalaVersion))
        .map {
          _.split(":").zipWithIndex.foldLeft(InclExclRule()) {
            case (rule, (org, 0))      => rule.withOrganization(org)
            case (rule, (name, 1))     => rule.withName(name)
            case (rule, (artifact, 2)) => rule.withArtifact(artifact)
            case (_, (unexpected, idx)) =>
              sys.error(s"unexpected argument $unexpected at idx: $idx")
          }
        }
      currentExcludeDependencies ++ newRules.filterNot(
        currentExcludeDependencies.contains
      )
    }
  val removeScalacOptionsStartingWith =
    keyTransformCommand("removeScalacOptionsStartingWith", Keys.scalacOptions) {
      (args, _) => (_, currentScalacOptions: Seq[String]) =>
        currentScalacOptions.filterNot(opt => args.exists(opt.startsWith))
    }

  val commands = Seq(
    disableFatalWarnings,
    setCrossScalaVersions,
    clearCredentials,
    mapScalacOptions,
    excludeLibraryDependency,
    removeScalacOptionsStartingWith
  )

  type SettingMapping[T] = (Seq[String], Extracted) => (Scope, T) => T
  def keyTransformCommand[T](name: String, task: ScopedTaskable[T])(
      mapping: SettingMapping[T]
  ) =
    Command.args(name, "args") { case (state, args) =>
      println(s"Execute $name: ${args.mkString(" ")}")
      val extracted = sbt.Project.extract(state)
      import extracted._
      val withArgs = mapping(args, extracted)
      val r = SbtAdapterSupport.projectRelation(extracted)
      val allDefs = r._1s.toSeq
      val projectScopes =
        allDefs.filter(_.key == task.key).map(_.scope).distinct
      val globalScopes = Seq(Scope.Global)
      def reapply(scopes: Seq[Scope]): State = {
        val redefined = task match {
          case setting: SettingKey[T] =>
            scopes.map(scope => (scope / setting) ~= (v => withArgs(scope, v)))
          case task: TaskKey[T] =>
            scopes.map(scope => (scope / task) ~= (v => withArgs(scope, v)))
        }
        val session = extracted.session.appendRaw(redefined)
        BuiltinCommands.reapply(session, structure, state)
      }
      try reapply(globalScopes ++ projectScopes)
      catch {
        case ex: Throwable =>
          logOnce(
            s"Failed to reapply settings in $name: ${ex.getMessage}, retry without global scopes"
          )
          reapply(projectScopes)
      }
    }

  type ProjectBasedSettingMapping[T] =
    (Seq[String], Extracted) => (ProjectRef, T) => T
  def projectBasedKeyTransformCommand[T](name: String, task: ScopedTaskable[T])(
      mapping: ProjectBasedSettingMapping[T]
  ) =
    Command.args(name, "args") { case (state, args) =>
      println(s"Execute $name: ${args.mkString(" ")}")
      val extracted = sbt.Project.extract(state)
      val withArgs = mapping(args, extracted)
      val refs = extracted.structure.allProjectRefs
      state.appendWithSession(
        task match {
          case setting: SettingKey[T] =>
            refs.map(ref => (ref / setting) ~= (v => withArgs(ref, v)))
          case task: TaskKey[T] =>
            refs.map(ref => (ref / task) ~= (v => withArgs(ref, v)))
        }
      )
    }

  // Create mapping from org%artifact_name to project name
  val mkMappings = Def.task {
    val cState = state.value
    val s = sbt.Project.extract(cState).structure
    val refs = s.allProjectRefs
    refs.map { r =>
      val current: ModuleID = (r / projectID).get(s.data).get
      val sv = (r / scalaVersion).get(s.data).get
      val sbv = (r / scalaBinaryVersion).get(s.data).get
      val platform = SbtAdapterSupport.platformToAdd(r, current, s)
      val name = crossVersionedName(current, platform, sv, sbv)
      val mappingKey = s"${current.organization}%${stripScala3Suffix(name)}"
      mappingKey -> r
    }
  }

  override def globalSettings = Seq(
    sbt.Keys.commands ++= commands,
    resolvers ++= extraOpenCBMavenRepos,
    moduleMappings := { // Store settings in file to capture its original scala versions
      val moduleIds = mkMappings.value
      IO.write(
        file("community-build-mappings.txt"),
        moduleIds.map(v => v._1 + " " + v._2.project).mkString("\n")
      )
    },
    runBuild := {
      val scalaVersionArg :: configJson :: ids =
        spaceDelimited("<arg>").parsed.toList
      println(s"Build config: ${configJson}")
      val config = {
        val parsed = Parser
          .parseFromString(configJson)
          .flatMap(
            Converter.fromJson[ProjectBuildConfig](_)(CommunityBuildConfigFormats.ProjectBuildConfigFormat)
          )
        println(s"Parsed config: ${parsed}")
        parsed.getOrElse(ProjectBuildConfig())
      }

      var cState = state.value
      val forcedDependencyOverrides =
        Scala3CommunityBuild.Utils
          .parseLibraryDependencies(
            config.dependencyOverrides.map(_.coord),
            scalaVersionArg
          )
          .map {
            case LibraryDependency(org, artifact, version, scalaColons) =>
              scalaColons match {
                case 3 => org % artifact % version cross CrossVersion.full
                case 2 => org %% artifact % version
                case _ => org % artifact % version
              }
          }
      if (forcedDependencyOverrides.nonEmpty) {
        println(
          s"Applying dependencyOverrides: ${forcedDependencyOverrides.mkString(", ")}"
        )
        val extracted0 = sbt.Project.extract(cState)
        val refs = extracted0.structure.allProjectRefs
        cState = cState.appendWithSession(
          ((ThisBuild / dependencyOverrides) ++= forcedDependencyOverrides) +:
            refs.map(ref => (ref / dependencyOverrides) ++= forcedDependencyOverrides)
        )
      }

      val extracted = sbt.Project.extract(cState)
      val s = extracted.structure
      val refsByName = s.allProjectRefs.map(r => r.project -> r).toMap
      val scalaBinaryVersionUsed =
        CrossVersion.binaryScalaVersion(scalaVersionArg)
      val scalaBinaryVersionSuffix = "_" + scalaBinaryVersionUsed
      val scalaVersionSuffix = "_" + scalaVersionArg
      val rootDirName = file(".").getCanonicalFile().getName()

      // Ignore projects for which crossScalaVersion does not contain any binary version
      // of currently used Scala version. This is important in case of usage projectMatrix and
      // Scala.js / Scala Native, which can define multiple projects for different major Scala versions
      // but with common target, eg. foo2_13, foo3
      def projectSupportsScalaBinaryVersion(
          projectRef: ProjectRef
      ): Boolean = {
        val hasCrossVersionSet = extracted
          .get(projectRef / crossScalaVersions)
          .exists {
            // Do not make exact check to handle projects using 3.0.0-RC* versions
            CrossVersion
              .binaryScalaVersion(_)
              .startsWith(scalaBinaryVersionUsed)
          }
        // Workaround for scalatest/circe which does not set crossScalaVersions correctly
        def matchesName =
          scalaBinaryVersionUsed.startsWith("3") && projectRef.project.contains(
            "Dotty"
          )
        hasCrossVersionSet || matchesName
      }

      def selectProject(projects: Seq[(String, ProjectRef)]): ProjectRef = {
        require(projects.nonEmpty, "selectProject with empty projects argument")
        projects.map(_._2) match {
          case Seq(project) => project
          case projects =>
            projects
              .find(projectSupportsScalaBinaryVersion)
              .getOrElse {
                val selected = projects.head
                System.err.println(
                  s"None of projects in group ${projects.map(_.project)} uses current Scala binary version, using random: ${selected.project}"
                )
                selected
              }
        }
      }

      val originalModuleIds: Map[String, ProjectRef] = IO
        .readLines(file("community-build-mappings.txt"))
        .map(_.split(' '))
        .map(d => d(0) -> refsByName(d(1)))
        .groupBy(_._1)
        .mapValues(selectProject)
        .toMap
      val moduleIds: Map[String, ProjectRef] = mkMappings.value
        .groupBy(_._1)
        .mapValues(selectProject)
        .toMap

      def simplifiedModuleId(id: String) =
        // Drop first part of mapping (organization%)
        id.substring(id.indexOf('%') + 1)
      val simplifiedModuleIds = moduleIds.map { case (key, value) =>
        simplifiedModuleId(key) -> value
      }

      val idsToUse = ids match {
        case "*%*" :: _ =>
          originalModuleIds.keys.toSeq
            .filterNot { id => id.contains("_sjs") || id.contains("_native") }
        case ids => ids
      }
      val filteredIds = Scala3CommunityBuild.Utils
        .filterTargets(idsToUse, config.projects.exclude.map(_.r))

      println("Starting build...")
      // Find projects that matches maven
      val topLevelProjects = {
        var haveUsedRootModule = false
        val idsWithMissingMappings =
          scala.collection.mutable.ListBuffer.empty[String]
        val mappedProjects =
          for {
            id <- filteredIds
            testedSuffixes = Seq(
              "",
              scalaVersionSuffix,
              scalaBinaryVersionSuffix
            ) ++
              Option("Dotty").filter(_ => scalaBinaryVersionUsed.startsWith("3"))
            testedFullIds = testedSuffixes.map(id + _)
            candidates = for (fullId <- testedFullIds)
              yield Stream(
                refsByName.get(fullId),
                originalModuleIds.get(fullId),
                moduleIds.get(fullId),
                simplifiedModuleIds.get(simplifiedModuleId(fullId)),
                // Single, top level, unnamed project
                refsByName.headOption
                  .map(_._2)
                  .filter(_ => refsByName.size == 1)
              ).flatten
          } yield candidates.flatten.headOption
            .orElse {
              // Try use root project, it might not be explicitly declared or named
              refsByName
                .get(rootDirName)
                .collect {
                  case rootProject if !haveUsedRootModule =>
                    haveUsedRootModule = true
                    rootProject
                }
            }
            .orElse {
              System.err.println(s"""Module mapping missing:
                |  id: $id
                |  testedIds: $testedFullIds
                |  scalaVersionSuffix: $scalaVersionSuffix
                |  scalaBinaryVersionSuffix: $scalaBinaryVersionSuffix
                |  refsByName: ${refsByName.keySet}
                |  originalModuleIds: ${originalModuleIds.keySet}
                |  moduleIds: ${moduleIds.keySet}
                |""".stripMargin)
              idsWithMissingMappings += id
              None
            }

        if (idsWithMissingMappings.nonEmpty) {
          val msg =
            s"Failed to resolve mappings for ${idsWithMissingMappings.size}:${filteredIds.size} targets: ${idsWithMissingMappings.toSeq
              .mkString(", ")}"
          if (idsWithMissingMappings.size >= filteredIds.size) sys.error(msg)
          else System.err.println(msg)
        }
        mappedProjects.flatten.toSet
      }

      // dependsOn edges plus libraryDependencies that resolve to another module in this build
      // Without the latter, topological order and flatten only see dependsOn and can build a
      // consumer before its published producer (ResolveException -> retry).
      def mappingKey(dep: ModuleID, platform: Option[String], sv: String, sbv: String): String = {
        val name = crossVersionedName(dep, platform, sv, sbv)
        s"${dep.organization}%${stripScala3Suffix(name)}"
      }
      def resolveInBuildDep(
          ref: ProjectRef,
          dep: ModuleID,
          sv: String,
          sbv: String
      ): Option[ProjectRef] = {
        val key = mappingKey(dep, SbtAdapterSupport.platformToAdd(ref, dep, s), sv, sbv)
        moduleIds.get(key).orElse(originalModuleIds.get(key))
      }

      var coordinateEdgeCount = 0
      val projectDeps = s.allProjectPairs.map { case (rp, ref) =>
        val dependsOnDeps = rp.dependencies.map(_.project)
        val sv = (ref / scalaVersion).get(s.data).getOrElse(scalaVersionArg)
        val sbv =
          (ref / scalaBinaryVersion).get(s.data).getOrElse(scalaBinaryVersionUsed)
        val libraryDeps = (ref / libraryDependencies).get(s.data).toSeq.flatten
          .flatMap(dep => resolveInBuildDep(ref, dep, sv, sbv))
          .filterNot(_ == ref)
          .distinct
        val added = libraryDeps.filterNot(dependsOnDeps.contains)
        coordinateEdgeCount += added.size
        ref -> (dependsOnDeps ++ libraryDeps).distinct
      }.toMap
      if (coordinateEdgeCount > 0) {
        println(
          s"OpenCB::Added $coordinateEdgeCount build-order edge(s) from in-build libraryDependencies"
        )
      }

      @annotation.tailrec
      def flatten(
          soFar: Set[ProjectRef],
          toCheck: Set[ProjectRef]
      ): Set[ProjectRef] =
        toCheck match {
          case e if e.isEmpty => soFar
          case pDeps =>
            val deps = projectDeps(pDeps.head).filterNot(soFar.contains)
            flatten(soFar ++ deps, pDeps.tail ++ deps)
        }

      val allToBuild = flatten(topLevelProjects, topLevelProjects)
      println("Projects: " + allToBuild.map(_.project))

      val (buildOrder, hasCycle) = topologicalBuildOrder(allToBuild, projectDeps)
      def inBuildDeps(r: ProjectRef): Seq[ProjectRef] =
        projectDeps.getOrElse(r, Nil).filter(allToBuild.contains)

      def projectNameOf(r: ProjectRef): String = (r / moduleName).get(s.data).get
      def overrideSettingsFor(projectName: String): Option[ProjectOverrides] = {
        val overrides = config.projects.overrides
        overrides
          .get(projectName)
          .orElse {
            overrides.collectFirst {
              // No Regex.matches in Scala 2.12
              // Exclude cases when excluded name is a prefix of other projects
              case (key, value)
                  if key.r.findFirstIn(projectName).isDefined &&
                    !projectName.startsWith(key) =>
                value
            }
          }
      }
      def testingModeFor(projectName: String): TestingMode = testingModeForBuild(
        overrideSettingsFor(projectName).flatMap(_.tests).getOrElse(config.tests)
      )
      def crossScalaVersionsOf(r: ProjectRef) = projectCrossScalaVersions.getOrElse(r.project, Nil)
      def skippedModule(r: ProjectRef, idx: Int, failedDeps: Seq[ProjectRef]): ModuleBuildResults = {
        val projectName = projectNameOf(r)
        val failedNames = failedDeps.map(_.project).sorted.mkString(", ")
        println(
          s"Skipping build for $r ($projectName): dependency compile did not succeed ($failedNames)... [$idx/${buildOrder.size}]"
        )
        ModuleBuildResults.skippedDueToFailedDependencies(
          artifactName = projectName,
          compileSkipContext = Some(
            FailureContext.BuildError(
              List(
                s"Skipped because these community-build dependency module(s) did not compile successfully: $failedNames"
              )
            )
          ),
          crossScalaVersions = crossScalaVersionsOf(r)
        )
      }
      def logModuleStart(r: ProjectRef, idx: Int, scalacOptions: Seq[String]): Unit =
        println(
          s"Starting build for $r (${projectNameOf(r)})... [$idx/${buildOrder.size}]\n" +
            s"Compile scalacOptions: ${scalacOptions.mkString(", ")}"
        )

      val isMigrating = isMigratingBuild
      if (isMigrating) {
        println(
          "Migration rewrite build detected: skipping test execution, tolerating doc and publish failures"
        )
      }

      // Original strategy: each module and each of its steps is a separate task-engine run, one
      // module after another. Kept for migration rewrite builds: -rewrite patches sources in place
      // and projects can share source directories (e.g. sbt-projectmatrix JVM/JS/Native variants),
      // so compiling them concurrently could corrupt the rewritten files.
      def buildSequentially(): Seq[ModuleBuildResults] = {
        val compileOkByProject = mutable.Map.empty[ProjectRef, Boolean]
        buildOrder.zipWithIndex.map { case (r, idx) =>
          val evaluator = new SbtTaskEvaluator(r, cState)
          val projectName = projectNameOf(r)

          val failedInBuildDeps =
            inBuildDeps(r).filter(dep => compileOkByProject.get(dep).contains(false))
          if (failedInBuildDeps.nonEmpty) {
            compileOkByProject(r) = false
            skippedModule(r, idx, failedInBuildDeps)
          } else {
            import evaluator._
            val scalacOptions = eval(Compile / Keys.scalacOptions) match {
              case EvalResult.Value(settings, _) => settings
              case _                             => Nil
            }
            logModuleStart(r, idx, scalacOptions)
            val testingMode = testingModeFor(projectName)
            def mayRetry[T](task: TaskKey[T])(
                evaluate: TaskKey[T] => EvalResult[T]
            ): EvalResult[T] = evaluate(task) match {
              case EvalResult.Failure(reasons, _) if reasons.exists {
                    case ex: AssertionError =>
                      ex.getMessage.contains("overlapping patches")
                    case _ => false
                  } =>
                evaluate(task)
              case result => result
            }
            val compileResult = mayRetry(Compile / compile)(eval)

            // Note: the value of doc/skip (and publish/skip below) is used as the predicate as-is
            val shouldBuildDocs = eval(Compile / doc / skip) match {
              case EvalResult.Value(skip, _) => skip
              case _                         => false
            }
            val docsResult = mayRetry(Compile / doc) {
              evalWhen(shouldBuildDocs, compileResult)
            }

            val testsCompileResult = mayRetry(Test / compile) {
              evalWhen(testingMode != TestingMode.Disabled, compileResult)
            }
            // Introduced to fix publishing artifact locally in scala-debug-adapter
            lazy val testOptionsResult = eval(Test / testOptions)
            val testsExecuteResult =
              evalWhen(
                testingMode == TestingMode.Full,
                testsCompileResult,
                testOptionsResult
              )(
                Test / executeTests
              )

            val shouldPublish = eval(Compile / publish / skip) match {
              case EvalResult.Value(skip, _) => skip
              case _                         => false
            }
            val publishResult = PublishResult(
              evalWhen(shouldPublish, compileResult)(Compile / publishLocal)
            )

            val built = ModuleBuildResults(
              artifactName = projectName,
              compile = collectCompileResult(compileResult, scalacOptions),
              doc = DocsResult(docsResult),
              testsCompile = collectCompileResult(testsCompileResult, scalacOptions),
              testsExecute = testsExecuteResult match {
                // definedTests would compile tests even when testing is disabled, evaluate it only when needed
                case _: EvalResult.Value[_] =>
                  collectTestResults(
                    testsExecuteResult,
                    eval(Test / definedTests),
                    eval(Test / loadedTestFrameworks)
                  )
                case _ =>
                  collectTestResults(testsExecuteResult, EvalResult.skipped, EvalResult.skipped)
              },
              publish = publishResult,
              metadata = ModuleMetadata(crossScalaVersions = crossScalaVersionsOf(r))
            )
            compileOkByProject(r) = built.compile.status == Status.Ok
            built
          }
        }
      }

      // All modules are evaluated in a single task-engine run, so sbt schedules modules whose
      // dependencies are done concurrently (within its concurrentRestrictions) and every task,
      // e.g. an upstream compile or the doc used by packageDoc, is evaluated once.
      def buildInParallel(): Option[Seq[ModuleBuildResults]] = {
        val planner = new ParallelBuildPlanner(s)
        import planner._

        final class ModuleNode(val ref: ProjectRef, val idx: Int) {
          val projectName = projectNameOf(ref)
          val testingMode = testingModeFor(projectName)

          // Some(failed dependencies) when this module must be skipped
          lazy val start: Task[Seq[ProjectRef]] = {
            val deps = inBuildDeps(ref).map(dep => nodes(dep))
            sequence(deps.map(dep => dep.ready.map(ok => dep.ref -> ok)))
              .map(_.collect { case (dep, false) => dep })
          }
          lazy val compiled: Task[Option[(Seq[String], EvalResult[CompileAnalysis])]] =
            start.flatMap {
              case failedDeps if failedDeps.nonEmpty =>
                pure[Option[(Seq[String], EvalResult[CompileAnalysis])]](None)
              case _ =>
                step(ref / Compile / Keys.scalacOptions).flatMap { scalacOptionsResult =>
                  val scalacOptions = scalacOptionsResult match {
                    case EvalResult.Value(settings, _) => settings
                    case _                             => Nil
                  }
                  logModuleStart(ref, idx, scalacOptions)
                  step(ref / Compile / compile).map(result => Option(scalacOptions -> result))
                }
            }
          private def isOk(result: EvalResult[_]) = result.isInstanceOf[EvalResult.Value[_]]
          private def whenCompiled[T](enabled: => Task[Boolean])(
              task: => Task[EvalResult[T]]
          ): Task[EvalResult[T]] =
            compiled.flatMap { compiledResult =>
              if (!compiledResult.exists(c => isOk(c._2))) pure[EvalResult[T]](EvalResult.skipped)
              else enabled.flatMap(if (_) task else pure[EvalResult[T]](EvalResult.skipped))
            }
          private def booleanValue(t: Task[EvalResult[Boolean]]): Task[Boolean] =
            t.map {
              case EvalResult.Value(v, _) => v
              case _                      => false
            }

          lazy val docs: Task[EvalResult[File]] =
            whenCompiled(booleanValue(step(ref / Compile / doc / skip)))(
              step(ref / Compile / doc)
            )
          lazy val testsCompiled: Task[EvalResult[CompileAnalysis]] =
            whenCompiled(pure(testingMode != TestingMode.Disabled))(
              step(ref / Test / compile)
            )
          lazy val published: Task[EvalResult[Unit]] =
            whenCompiled(booleanValue(step(ref / Compile / publish / skip)))(
              step(ref / Compile / publishLocal)
            )
          // Dependents can start once this module is compiled and published locally
          lazy val ready: Task[Boolean] =
            compiled.flatMap(c => published.map(_ => c.exists(c => isOk(c._2))))

          private val notTested = ParallelBuildPlanner.Tested(EvalResult.skipped, EvalResult.skipped, EvalResult.skipped)
          // Test execution is chained after the previous module's tests, so at most one module
          // runs its tests at a time, as in sequential builds (tests may bind ports, use shared files...)
          def tested(previous: Task[Any]): Task[ParallelBuildPlanner.Tested] =
            previous.flatMap { _ =>
              testsCompiled.flatMap { testsCompileResult =>
                val shouldTest = testingMode == TestingMode.Full &&
                  testsCompileResult.isInstanceOf[EvalResult.Value[_]]
                if (!shouldTest) pure(notTested)
                else
                  step(ref / Test / testOptions).flatMap {
                    case _: EvalResult.Value[_] =>
                      step(ref / Test / executeTests).flatMap {
                        case executed: EvalResult.Value[_] =>
                          step(ref / Test / definedTests).flatMap { defined =>
                            step(ref / Test / loadedTestFrameworks).map { frameworks =>
                              ParallelBuildPlanner.Tested(executed, defined, frameworks)
                            }
                          }
                        case failed => pure(notTested.copy(execute = failed))
                      }
                    case _ => pure(notTested)
                  }
              }
            }

          def result(testedTask: Task[ParallelBuildPlanner.Tested]): Task[ModuleBuildResults] =
            start.flatMap {
              case failedDeps if failedDeps.nonEmpty =>
                pure(skippedModule(ref, idx, failedDeps))
              case _ =>
                compiled.flatMap { compiledResult =>
                  val (scalacOptions, compileResult) = compiledResult.get
                  docs.flatMap { docsResult =>
                    testsCompiled.flatMap { testsCompileResult =>
                      published.flatMap { publishResult =>
                        testedTask.map { tested =>
                          ModuleBuildResults(
                            artifactName = projectName,
                            compile = collectCompileResult(compileResult, scalacOptions),
                            doc = DocsResult(docsResult),
                            testsCompile = collectCompileResult(testsCompileResult, scalacOptions),
                            testsExecute = collectTestResults(
                              tested.execute,
                              tested.definedTests,
                              tested.frameworks
                            ),
                            publish = PublishResult(publishResult),
                            metadata = ModuleMetadata(crossScalaVersions = crossScalaVersionsOf(ref))
                          )
                        }
                      }
                    }
                  }
                }
            }
        }
        lazy val nodes: Map[ProjectRef, ModuleNode] =
          buildOrder.zipWithIndex.map { case (r, idx) => r -> new ModuleNode(r, idx) }.toMap

        val results = buildOrder
          .foldLeft((pure(()): Task[Any], List.empty[Task[ModuleBuildResults]])) {
            case ((previousTests, acc), r) =>
              val node = nodes(r)
              val testedTask = node.tested(previousTests)
              (testedTask, node.result(testedTask) :: acc)
          }
          ._2
          .reverse
        val collected = new java.util.concurrent.atomic.AtomicReference[Seq[ModuleBuildResults]]()
        val root = sequence(results).map(collected.set(_))
        println(s"OpenCB::Building ${buildOrder.size} modules in parallel")
        plannedBuild.set(root)
        val evalResult =
          try new SbtTaskEvaluator(buildOrder.head, cState).eval(runPlannedBuild)
          finally plannedBuild.set(null)
        evalResult match {
          case EvalResult.Value(_, _) if collected.get() != null => Some(collected.get())
          case other =>
            System.err.println(
              s"OpenCB::Parallel build failed unexpectedly, falling back to sequential build: ${other.toBuildError}"
            )
            None
        }
      }

      val parallelBuildDisabled = sys.props
        .get("communitybuild.parallel")
        .orElse(sys.env.get("OPENCB_SBT_PARALLEL"))
        .exists(v => v.equalsIgnoreCase("false") || v == "0")
      val useParallelBuild = buildOrder.nonEmpty && !hasCycle && !isMigrating && !parallelBuildDisabled
      if (!useParallelBuild && buildOrder.nonEmpty)
        println(
          s"OpenCB::Building modules sequentially (migrating=$isMigrating, cycle=$hasCycle, parallel disabled=$parallelBuildDisabled)"
        )
      val projectsBuildResults =
        (if (useParallelBuild) buildInParallel() else None)
          .getOrElse(buildSequentially())

      val buildSummary = BuildSummary(projectsBuildResults)
      println(s"""
        |************************
        |Build summary:
        |${buildSummary.toJson}
        |************************""".stripMargin)
      val communitySummaryFile = sys.env
        .get("CB_SUMMARY_FILE")
        .map(new java.io.File(_))
        .getOrElse(file("..") / "build-summary.txt")
      IO.write(communitySummaryFile, buildSummary.toJson)

      val failedModules = projectsBuildResults
        .filter(_.hasFailedStep)
        .map(_.artifactName)
      val hasFailedSteps = failedModules.nonEmpty
      val buildStatus =
        if (hasFailedSteps) "failure"
        else "success"
      val communityStatusFile = sys.env
        .get("CB_STATUS_FILE")
        .map(new java.io.File(_))
        .getOrElse(file("..") / "build-status.txt")
      IO.write(communityStatusFile, buildStatus)
      if (hasFailedSteps) throw new ProjectBuildFailureException(failedModules)
    },
    (runBuild / aggregate) := false,
    runPlannedBuild := Def.taskDyn {
      val planned = plannedBuild.get()
      if (planned == null) sys.error("runPlannedBuild can only be evaluated by runBuild")
      Def.valueStrict(planned)
    }.value,
    (runPlannedBuild / aggregate) := false
  )

  /** Project dependency order for the community-build subset: dependencies first when acyclic. */
  private def topologicalBuildOrder(
      nodes: Set[ProjectRef],
      deps: Map[ProjectRef, Seq[ProjectRef]]
  ): (List[ProjectRef], Boolean) = {
    def inBuildDeps(ref: ProjectRef): Seq[ProjectRef] =
      deps.getOrElse(ref, Nil).filter(nodes.contains)

    val inDegree = mutable.Map.empty[ProjectRef, Int]
    nodes.foreach { n =>
      inDegree(n) = inBuildDeps(n).size
    }
    val dependents = mutable.Map.empty[ProjectRef, mutable.ListBuffer[ProjectRef]]
    nodes.foreach { n =>
      inBuildDeps(n).foreach { d =>
        dependents.getOrElseUpdate(d, mutable.ListBuffer.empty) += n
      }
    }

    val queue = mutable.Queue(
      nodes.toSeq.filter(n => inDegree(n) == 0).sortBy(_.project): _*
    )
    val ordered = mutable.ListBuffer.empty[ProjectRef]
    while (queue.nonEmpty) {
      val n = queue.dequeue()
      ordered += n
      val becameReady =
        dependents.getOrElse(n, mutable.ListBuffer.empty).flatMap { v =>
          inDegree(v) -= 1
          if (inDegree(v) == 0) Some(v) else None
        }
      becameReady.sortBy(_.project).foreach(queue.enqueue(_))
    }

    if (ordered.size == nodes.size) (ordered.toList, false)
    else {
      val remaining = (nodes -- ordered.toSet).toSeq.sortBy(_.project)
      println(
        s"OpenCB::Project dependency graph has a cycle or missing edges among ${nodes.size} modules; " +
          s"${remaining.size} module(s) were not topologically ordered before dependents."
      )
      (ordered.toList ++ remaining, true)
    }
  }

  protected def collectTestResults(
      evalResult: EvalResult[?],
      definedTests: EvalResult[Seq[sbt.TestDefinition]],
      loadedTestFrameworks: EvalResult[
        Map[sbt.TestFramework, sbt.testing.Framework]
      ]
  ): TestsResult

  private def collectCompileResult(
      evalResult: EvalResult[CompileAnalysis],
      scalacOptions: Seq[String]
  ): CompileResult = {
    def countProblems(severity: Severity, problems: Iterable[Problem]) =
      problems.count(_.severity == severity)

    val sourceVersion = scalacOptions.collectFirst {
      case s if s.contains("-source:") => s.split(":").last
    }

    evalResult match {
      case EvalResult.Failure(reasons, tookTime) =>
        reasons
          .collectFirst { case ctx: CompileFailed => ctx }
          .foldLeft(
            CompileResult(
              Status.Failed,
              failureContext = evalResult.toBuildError,
              warnings = 0,
              errors = 0,
              tookMs = tookTime,
              sourceVersion = sourceVersion
            )
          ) { case (result, ctx) =>
            result.copy(
              warnings = countProblems(Severity.Warn, ctx.problems()),
              errors = countProblems(Severity.Error, ctx.problems())
            )
          }

      case EvalResult.Value(compileAnalysis, tookTime) =>
        case class CompileStats(warnings: Int, errors: Int)
        val stats = compileAnalysis
          .readSourceInfos()
          .getAllSourceInfos()
          .asScala
          .values
          .foldLeft(CompileStats(0, 0)) { case (CompileStats(accWarnings, accErrors), sourceInfo) =>
            def countAll(severity: Severity) =
              countProblems(severity, sourceInfo.getReportedProblems()) +
                countProblems(severity, sourceInfo.getUnreportedProblems())

            CompileStats(
              warnings = accWarnings + countAll(Severity.Warn),
              errors = accErrors + countAll(Severity.Error)
            )
          }
        CompileResult(
          Status.Ok,
          warnings = stats.warnings,
          errors = stats.errors,
          tookMs = tookTime,
          sourceVersion = sourceVersion
        )

      case EvalResult.Skipped =>
        CompileResult.skipped()
    }
  }
}

/** Builds the task graph of a parallel build from the tasks defined in the build structure. Tasks
  * obtained from the structure are the same instances sbt would use, so each is evaluated once
  * per task-engine run.
  */
class ParallelBuildPlanner(structure: sbt.internal.BuildStructure) {
  def pure[T](value: => T): Task[T] = sbt.std.TaskExtra.task(value)

  def sequence[T](tasks: Seq[Task[T]]): Task[Seq[T]] =
    sbt.std.TaskExtra.joinTasks(tasks.toList).join.map(_.toSeq)

  /** Evaluates the task; failures are captured in the result, they never fail the whole graph. */
  def step[T](key: TaskKey[T]): Task[EvalResult[T]] = {
    val scope = Scope.replaceThis(Scope.Global.copy(project = key.scope.project))(key.scope)
    SbtAdapterSupport.taskDefinition(structure, scope, key.key) match {
      case None =>
        val reason = TaskEvaluator.UnkownTaskException(key.toString())
        pure[EvalResult[T]](EvalResult.Failure(reason :: Nil, 0))
      case Some(definedTask) =>
        pure(System.currentTimeMillis()).flatMap { start =>
          definedTask.result.map { result =>
            val tookMs = (System.currentTimeMillis() - start).toInt
            result.toEither match {
              case Right(value)     => EvalResult.Value(value, tookMs)
              case Left(incomplete) => EvalResult.Failure(ParallelBuildPlanner.causes(incomplete), tookMs)
            }
          }
        }
    }
  }
}
object ParallelBuildPlanner {
  case class Tested(
      execute: EvalResult[Any],
      definedTests: EvalResult[Seq[sbt.TestDefinition]],
      frameworks: EvalResult[Map[sbt.TestFramework, sbt.testing.Framework]]
  )

  def causes(incomplete: Incomplete): List[Throwable] = {
    val Limit = 10
    @scala.annotation.tailrec
    def loop(incomplete: List[Incomplete], acc: List[Throwable]): List[Throwable] =
      incomplete match {
        case Nil                     => acc
        case _ if acc.length > Limit => acc
        case head :: tail =>
          loop(tail ::: head.causes.toList, acc ::: head.directCause.toList)
      }
    loop(incomplete :: Nil, Nil) match {
      case Nil    => incomplete :: Nil
      case causes => causes
    }
  }
}
