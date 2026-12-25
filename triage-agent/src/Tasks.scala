package triage

import io.circe.Codec

/** Structured results agents write to result.json, one per kind of task */
object Tasks:

  final case class ClassifyResult(
      category: String,
      failureKind: String,
      summary: String,
      failingModules: List[String],
      failingTests: List[String],
      compilerSuggestion: Option[String],
      reasoning: String
  ) derives Codec.AsObject

  val classifySchema: String =
    """{
      |  "category": "compiler-regression | stdlib-runtime-regression | test-infra | build-infra | migration-fixable | project-issue | unknown",
      |  "failureKind": "compile | test | doc-publish | build-infra",
      |  "summary": "One or two sentences: what fails and the most likely cause",
      |  "failingModules": ["module names"],
      |  "failingTests": ["fully qualified test suites / test names that failed"],
      |  "compilerSuggestion": "e.g. 'rewrite with -source 3.4-migration' when the compiler proposes an automatic fix, otherwise null",
      |  "reasoning": "Evidence from the logs supporting the classification"
      |}""".stripMargin

  final case class CompareLogsResult(same: Boolean, reasoning: String) derives Codec.AsObject

  val compareLogsSchema: String =
    """{
      |  "same": true,
      |  "reasoning": "Why both logs show (or do not show) the same underlying failure"
      |}""".stripMargin

  final case class TestTriageResult(verdict: String, reasoning: String, environmentCause: Option[String])
      derives Codec.AsObject

  val testTriageSchema: String =
    """{
      |  "verdict": "environment | regression | project",
      |  "reasoning": "Evidence: which tests fail, with which errors, on which compiler versions",
      |  "environmentCause": "network | docker | missing-binary | timeout | resources | locale | jdk | other, or null"
      |}""".stripMargin

  final case class ReproResult(command: String, files: List[String], expectedFailure: String, notes: String)
      derives Codec.AsObject

  val reproSchema: String =
    """{
      |  "command": "compile | run | test | script",
      |  "files": ["file names inside the repro directory (with `script`: repro.sh and the sources it uses)"],
      |  "expectedFailure": "The exact error / exception expected with the bad compiler version",
      |  "notes": "What was kept and why, anything surprising"
      |}""".stripMargin

  final case class DedupeResult(
      duplicateOf: Option[String],
      evidence: Option[String],
      related: List[String],
      reasoning: String
  ) derives Codec.AsObject

  val dedupeSchema: String =
    """{
      |  "duplicateOf": "URL of an OPEN issue that already covers this failure, or null",
      |  "evidence": "Verbatim quote (one or two sentences) from that issue's body or comments showing it covers this failure; required with duplicateOf",
      |  "related": ["URLs of related issues worth linking (including closed ones)"],
      |  "reasoning": "Why the issue is or is not a duplicate"
      |}""".stripMargin

  final case class ConfigFixResult(applied: Boolean, kind: String, summary: String, reasoning: String)
      derives Codec.AsObject

  val configFixSchema: String =
    """{
      |  "applied": true,
      |  "kind": "source-migration | test-exclusion | build-config",
      |  "summary": "One line describing the configuration change (used as the PR title)",
      |  "reasoning": "Why this is the narrowest correct change"
      |}""".stripMargin

  final case class DraftIssueResult(
      title: String,
      context: String,
      expectation: String,
      crash: Boolean,
      areaLabels: List[String]
  ) derives Codec.AsObject

  val draftIssueSchema: String =
    """{
      |  "title": "Symptom-first title, e.g. `NoSuchMethodError: Contexts$Context.settings()` regression in enumeratum `findValues` macro expansion",
      |  "context": "1-3 sentences after 'Based on the OpenCB failure in ...': what the reproducer stands in for and why it matters (may be empty)",
      |  "expectation": "What should happen instead, e.g. 'Should compile, as with 3.10.2-RC1-bin-20261030-5edef6d-NIGHTLY'",
      |  "crash": false,
      |  "areaLabels": ["area:typer"]
      |}""".stripMargin
