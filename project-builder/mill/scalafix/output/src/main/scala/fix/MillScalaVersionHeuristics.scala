package fix

private val sharedScalaVersion: String = "3.1.2-RC2-bin-cb00abcdef123456789-COMMUNITY-BUILD"
val scalaJsVersion = "1.20.1"

object MillScalaVersionHeuristics {
  object Scala {
    def version3: String = "3.1.2-RC2-bin-cb00abcdef123456789-COMMUNITY-BUILD"
    def version3Mill2: String = "3.1.2-RC2-bin-cb00abcdef123456789-COMMUNITY-BUILD"
    def version213: String = "2.13.16"
  }
  object Versions {
    def scala3Lts = "3.1.2-RC2-bin-cb00abcdef123456789-COMMUNITY-BUILD"
    def scala3LTSVersion = "3.1.2-RC2-bin-cb00abcdef123456789-COMMUNITY-BUILD"
    def scalaLtsVersion = "3.1.2-RC2-bin-cb00abcdef123456789-COMMUNITY-BUILD"
    def scalaNativeVersion = "0.5.8"
    def scalatestVersion = "3.2.19"
    def scalaLegacyRunnerVersion = "3.7.4"
    def osLib = "0.11.8"
  }
}
