---
name: opencb-config-fix
description: Fix a failing Scala 3 Open Community Build project through its build configuration - source migration rewrites, test exclusions, build tool options - by editing only coordinator/configs. Use when the triage worker asks for a configuration change that makes a project build with a new compiler.
---

# OpenCB configuration fix

The worker runs you inside a git worktree of `VirtusLab/community-build3` on a fresh branch. Edit **only** the paths
the task allows - `coordinator/configs/`, and for build infrastructure problems also the build tooling. Never edit `.github/workflows/buildConfig.json` - CI regenerates it from the configs with the
coordinator. Do not commit; the worker verifies (local build, then CI) and commits.

## Where things live

- `coordinator/configs/projects-config.conf` - HOCON, one block per project keyed by `<org>_<repo>`:
  - `tests = compile-only` / `tests = disabled` - stop running / compiling tests (last resort).
  - `sbt.commands = ["""set <module>/Test/unmanagedSources/excludeFilter ~= { _ || "FooSpec.scala" }"""]` - exclude specific test files (preferred for infrastructure-dependent tests).
  - `sbt.commands = ["""set <module>/Test/executeTests := Tests.Output(TestResult.Passed, Map(), Iterable())"""]` - skip tests of one module.
  - `sbt.options`, `mill.options`, `java.version`, `projects.exclude` (artifacts not to build), `source-patches` (regex patches of sources, `<SCALA_VERSION>` placeholder).
- `coordinator/configs/require/source-migration-rewrite/<sourceVersion>[+<scalaVersion>]` - project list; before the
  build the sources are rewritten with `-rewrite -source <sourceVersion>-migration`. The rewrite runs with
  `<scalaVersion>` when given (e.g. `3.4+3.8.4`), otherwise with the tested compiler - except source versions 3.0-3.7,
  which are migrated with 3.7.4 because the 3.8 standard library breaks compilation at any older `-source`
  (see `project-builder/build-revision.sh`). A project can be listed in several files; migrations run in version order.
- `coordinator/configs/require/source-version/<version>` - project list built with `-source <version>`.
- `coordinator/configs/require/tests/compile-only` - project list whose tests are only compiled.

Keep files sorted and follow the formatting of neighbouring entries.

## Choosing the change

1. `migration-fixable`: add the project to the matching `require/source-migration-rewrite/<version>` list (use the
   source version from the compiler message). Use an existing `<version>+<scalaVersion>` file when the rewrite needs a
   specific compiler, e.g. code that only the newer compiler rejects.
2. `test-infra`: exclude only the failing test files of the affected modules via `sbt.commands` (or the mill / scala-cli
   equivalent); fall back to `tests = compile-only` only when exclusion is impossible, and to `tests = disabled` only when
   test sources do not compile for reasons outside the compiler.
3. JDK level: projects run on JDK 17 by default; builder images exist for 17, 21 and 25. Set
   `<org>_<repo> { java.version = 25 }` (or 21) in `projects-config.conf` when the project needs newer JDK APIs
   (`java.lang.foreign`, `ScopedValue`, virtual threads), fails with `UnsupportedClassVersionError` / "class file has
   wrong version", or its build requires a newer JDK. Use the lowest version that works.
4. `build-infra`: adjust options (`java.version`, `sbt.options`, `projects.exclude`) minimally. When the problem is
   in the build tooling itself (e.g. a new sbt / Mill / scala-cli version, a launcher change, a corner case of a
   project layout), you may also change `project-builder/**`, `coordinator/**` or `scripts/**`. Such changes affect
   every project: keep them minimal, generic and backwards compatible. They are verified in CI and reviewed before
   merging.
5. Transient errors (HTTP 5xx from Maven Central or Sonatype, timeouts) need no change: report `applied: false`, a
   rerun fixes them.

Verify locally when possible: `SKIP_BUILD_SETUP=0 OFFLINE_SCALADEX=1 scripts/run-in-container.sh <org>/<repo> <scala-version>`
(regenerates the project's configuration and builds it in the CI container). Report the change in one line in `summary`.
