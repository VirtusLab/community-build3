---
name: opencb-triage-classify
description: Classify why a project fails in the Scala 3 Open Community Build (compiler regression, stdlib runtime regression, test infrastructure, build infrastructure, migration-fixable, project issue) from CI build logs. Use when the triage worker asks for a classification of a failing community-build project.
---

# OpenCB failure classification

Read the CI log first; the build tool output is long, the relevant part is usually the first `[error]` block of each failing module and the final summary.

## Failure kind

- `compile` - `compile` or `Test/compile` failed (`[error]` lines with `.scala:<line>:<col>`, compiler crash reports, `java.lang.AssertionError` / `dotty.tools` stack frames).
- `test` - compilation passed, tests failed (`Failed tests:`, `*** FAILED ***`, `==> X`, `Tests: succeeded N, failed M`).
- `doc-publish` - only scaladoc or publishing failed.
- `build-infra` - the build did not start or got killed: dependency resolution, timeouts, OOM, git clone, sbt/mill launcher problems.

## Category

- `compiler-regression` - new compiler errors, crashes (`An unhandled exception was thrown in the compiler`, `assertion failed`, `MatchError` inside `dotty.tools`), wrong code generation (`AbstractMethodError`, `NoSuchMethodError`, `VerifyError`, `ClassCastException` in generated code), macro expansion failures caused by the compiler.
- `stdlib-runtime-regression` - tests fail because behaviour of the Scala standard library or runtime changed (collections, string formatting, `scala.runtime`).
- `test-infra` - tests need something the build environment does not have: network access, Docker / testcontainers, databases, browsers, native binaries, specific locale / timezone, more memory or time, ports.
- `build-infra` - not a compiler problem: unresolvable dependencies, plugin incompatible with the build tool version, clone or download failures, timeouts of the whole build.
- `migration-fixable` - the compiler reports source incompatibilities with an automatic fix (`This construct can be rewritten automatically under -rewrite -source 3.4-migration`, `-source:future` deprecations turned errors).
- `build-infra` also covers environment mismatches the community build can fix in its configuration: missing JDK
  APIs or class file versions (the project needs JDK 21 / 25, e.g. `java.lang.foreign`), build tool versions.
- `project-issue` - the project is broken on its own (fails the same way with older compilers, references removed upstream artifacts).
- `unknown` - none of the above fits with confidence.

## Hints

- New warnings that become errors through `-Werror` / `-Xfatal-warnings` are compiler changes, but often `migration-fixable` when the message offers a rewrite.
- A failure only in one test that talks to `localhost`, `docker`, `s3`, `kafka`, `postgres`, `redis` or similar is almost always `test-infra`.
- Look at `.github/workflows/buildConfig.json` for the project's configured targets, JDK and existing overrides, and `coordinator/configs/projects-config.conf` for known workarounds.
- Put the exact compiler suggestion (flag and source version) into `compilerSuggestion` - the config-fix stage relies on it.
