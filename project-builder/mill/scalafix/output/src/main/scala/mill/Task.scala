package mill

// The rule emits fully qualified `_root_.mill.Task`, stub it for the rewritten test sources
object Task {
  def apply[T](t: => T): fix.MillScalacOptionsObjectMember.mill.Task[T] = ???
}
