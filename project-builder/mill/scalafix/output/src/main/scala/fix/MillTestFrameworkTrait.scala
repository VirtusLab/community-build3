package fix

// Test framework traits are not JavaModules in Mill 1.x, mixing in a JavaModule would cause conflicting members
object MillTestFrameworkTrait {
  object mill {
    trait JavaModule
    trait ScalaModule
    object TestModule {
      trait ScalaTest
      trait Utest
    }
    trait ScalaTests
  }
  object MillCommunityBuild {
    trait CommunityBuildCoursierModule
    trait CommunityBuildScalaWorkerPathRefFix
  }
  import mill._
  trait FrameworkOnly extends TestModule.ScalaTest
  trait FrameworkOnly2 extends TestModule.Utest
  trait ModuleTests extends ScalaTests with TestModule.ScalaTest with MillCommunityBuild.CommunityBuildCoursierModule with MillCommunityBuild.CommunityBuildScalaWorkerPathRefFix
}
