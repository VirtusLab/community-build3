---
name: opencb-test-triage
description: Decide whether failing tests of a Scala 3 Open Community Build project come from the environment (missing infrastructure, to be excluded), a real runtime regression in the compiler or standard library, or the project itself. Use when the triage worker hands over local test logs for the target and base compiler.
---

# OpenCB test failure triage

You get the local build log with the new (target) compiler and with the baseline compiler, both built in the same container, plus read-only project sources.

## Verdicts

- `environment` - the test needs infrastructure the community build does not provide or is inherently timing dependent:
  network / DNS, Docker or testcontainers, databases and message brokers, browsers / JS runtimes, native libraries,
  file system permissions, locale or timezone, available CPUs / memory, fixed ports, wall-clock timeouts.
  Typical signs: `Connection refused`, `UnknownHostException`, `Could not find a valid Docker environment`,
  `TimeoutException`, `Address already in use`, failure with **both** compilers.
- `regression` - the test passes with the base compiler and fails with the target compiler, and the failure is about
  program behaviour: wrong results, different exceptions, `ClassCastException` / `AbstractMethodError` /
  `NoSuchMethodError` / `VerifyError`, changed `toString` / formatting / collection semantics, initialization order.
- `project` - the test is broken regardless of the environment and compiler (fails with both compilers for reasons
  inside the project: hard-coded dates, removed external resources, random seeds).

## Method

1. List the failing tests in each log; compare which fail only with the target compiler.
2. For each target-only failure open the test source and the code under test; decide whether the assertion depends on
   compiler / stdlib behaviour or on the environment.
3. When in doubt between `environment` and `regression`, prefer `regression` only if you can name the language or
   library construct whose behaviour changed.
4. Report the evidence (test names, error lines) in `reasoning`; the config-fix stage uses it to exclude only the failing tests.
