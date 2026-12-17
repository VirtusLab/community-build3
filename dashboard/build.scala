//> using scala 3.9
//> using jvm 25
//> using options -Werror -Wunused:all -deprecation

// Web framework
//> using dep com.softwaremill.sttp.tapir::tapir-http4s-server:1.14.1
//> using dep com.softwaremill.sttp.tapir::tapir-json-circe:1.14.1
//> using dep com.softwaremill.sttp.tapir::tapir-swagger-ui-bundle:1.14.1
//> using dep org.http4s::http4s-ember-server:0.23.38
//> using dep org.http4s::http4s-ember-client:0.23.38
//> using dep org.http4s::http4s-dsl:0.23.38
//> using dep org.http4s::http4s-circe:0.23.38

// Elasticsearch client - http4s native backend
//> using dep nl.gn0s1s::elastic4s-client-http4s:9.5.1

// HTML templating
//> using dep com.lihaoyi::scalatags:0.13.1

// SQLite for user data - using Magnum for direct-style JDBC (works great with Loom)
//> using dep org.xerial:sqlite-jdbc:3.54.1.0
//> using dep com.augustnagro::magnum:2.0.0

// Authentication
//> using dep com.github.jwt-scala::jwt-circe:12.0.0

// Logging - scribe for Scala-native logging
//> using dep com.outr::scribe:3.19.1
//> using dep com.outr::scribe-cats:3.19.1
//> using dep com.outr::scribe-slf4j2:3.19.1

// Testing
//> using test.dep org.scalameta::munit:1.3.6
//> using test.dep org.scalameta::munit-scalacheck:1.3.1
