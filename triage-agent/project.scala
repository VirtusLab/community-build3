//> using scala 3.9
//> using jvm 25
//> using options -Werror -Wunused:all -deprecation
//> using resourceDir resources

// Triage domain and API contract shared with the dashboard
//> using file ../dashboard/core/Project.scala
//> using file ../dashboard/core/BuildResult.scala
//> using file ../dashboard/core/FailureAnalysis.scala
//> using file ../dashboard/core/Triage.scala
//> using file ../dashboard/core/Baseline.scala
//> using file ../dashboard/api/TriageEndpoints.scala

//> using dep com.softwaremill.sttp.tapir::tapir-sttp-client4:1.14.1
//> using dep com.softwaremill.sttp.tapir::tapir-json-circe:1.14.1
//> using dep com.lihaoyi::os-lib:0.11.10
//> using dep com.typesafe:config:1.4.10
//> using dep org.xerial:sqlite-jdbc:3.54.1.0
//> using dep com.outr::scribe:3.19.1

//> using test.dep org.scalameta::munit:1.3.6
