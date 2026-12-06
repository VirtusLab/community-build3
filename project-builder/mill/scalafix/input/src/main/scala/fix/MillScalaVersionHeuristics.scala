/*
rule = Scala3CommunityBuildMillAdapter
Scala3CommunityBuildMillAdapter.millBinaryVersion = "1.0"
Scala3CommunityBuildMillAdapter.targetScalaVersion = "3.1.2-RC2-bin-cb00abcdef123456789-COMMUNITY-BUILD"
 */
package fix

private val sharedScalaVersion: String = "3.8.3"
val scalaJsVersion = "1.20.1"

object MillScalaVersionHeuristics {
  object Scala {
    def version3: String = "3.7.4"
    def version3Mill2: String = "3.9.0"
    def version213: String = "2.13.16"
  }
  object Versions {
    def scala3Lts = "3.3.7"
    def scala3LTSVersion = "3.3.7"
    def scalaLtsVersion = "3.3.7"
    def scalaNativeVersion = "0.5.8"
    def scalatestVersion = "3.2.19"
    def scalaLegacyRunnerVersion = "3.7.4"
    def osLib = "0.11.8"
  }
}
