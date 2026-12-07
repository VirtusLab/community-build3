package fix

object MillScalacOptionsObjectMember {
  object MillCommunityBuild {
    trait CommunityBuildCoursierModule
    trait CommunityBuildScalaWorkerPathRefFix
    implicit class MillCommunityBuildScalacOptionsOps(asSeq: Seq[String]) {
      def mapScalacOptions(scalaVersion: String): Seq[String] = ???
      def mapScalacOptions(scalaVersion: mill.Task[String]): Seq[String] = ???
    }
  }
  import MillCommunityBuild._
  object mill {
    trait Task[T]
    object Task {
      def apply[T](t: => T): Task[T] = ???
      implicit def fromValue[T](t: T): Task[T] = ???
    }
    extension [T](task: Task[T]) {
      def apply(): Task[T] = task
    }
    trait ScalaModule {
      def scalaVersion: Task[String]
      def scalacOptions: Task[Seq[String]]
    }
  }
  import mill._
  object BuildConfig { val crossScalacOptions: Seq[String] = Seq("-deprecation") }
  object core extends ScalaModule with MillCommunityBuild.CommunityBuildCoursierModule with MillCommunityBuild.CommunityBuildScalaWorkerPathRefFix {
    override def scalaVersion = mill.Task("3.9.0-RC1")
    override def scalacOptions = _root_.mill.Task {
      BuildConfig.crossScalacOptions.mapScalacOptions(this.scalaVersion())
    }
  }
}
