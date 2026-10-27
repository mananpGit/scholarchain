package scholarchain.core

import upickle.default.{ReadWriter, read, write}

/** Build wiring proof only: MUnit runs and uPickle round-trips JSON in the core Test scope.
  * Uses a test-local type; it is not a domain record.
  */
class BuildSmokeSuite extends munit.FunSuite:

  private final case class Probe(name: String, tags: Seq[String], counts: Map[String, Int])
      derives ReadWriter

  test("uPickle round-trips a test-local case class through JSON") {
    val probe = Probe("smoke", Seq("a", "b"), Map("x" -> 1, "y" -> 2))
    val json = write(probe)
    assertEquals(read[Probe](json), probe)
  }
