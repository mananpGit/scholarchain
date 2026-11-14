package scholarchain.tests.hadoop

import munit.{AfterEach, AnyFixture, BeforeEach, Fixture, FunSuite, Location, Tag, Test}
import scholarchain.hadoop.testsupport.LocalHadoop

import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future, Promise}
import scala.util.Try

/** AdversarialSuite keeps its scratch directory when a test fails and deletes it when all pass. The
  * failing tests here are built and run by hand, so none of them is reported as a failure.
  */
class ScratchKeepSuite extends FunSuite:

  /** A real AdversarialSuite, driven by hand: its transforms, one test body, then afterAll. */
  private class Probe extends AdversarialSuite:
    def populate(): Path =
      val d = fresh("job")
      Files.write(d.resolve("trace.txt"), "stack".getBytes)
      scratch

    def runOne(body: () => Future[Any], tags: Set[Tag] = Set.empty): Try[Any] =
      val t =
        munitTestTransforms.foldLeft(new Test("probe", body, tags, Location.empty))((t, f) => f(t))
      Try(Await.result(t.body(), 30.seconds))

  /** A probe whose one registered test never completes, under a short munit timeout. */
  private class TimeoutProbe extends Probe:
    override def munitTimeout: Duration = 200.millis
    test("hangs")(Promise[Unit]().future)

  private def probeTest = new Test("probe", () => Future.successful(()), Set.empty, Location.empty)
  private def boom: () => Future[Any] = () => Future.failed(AssertionError("deliberate"))
  private def ok: () => Future[Any] = () => Future.successful(())

  test("finishScratch deletes when no test failed and keeps when one did") {
    val gone = scholarchain.hadoop.testsupport.Fixtures.tempDir("scratch-keep-delete")
    Files.write(gone.resolve("f"), Array[Byte](1))
    assertEquals(AdversarialSuite.finishScratch(gone, anyFailed = false), None)
    assert(!Files.exists(gone), s"$gone should be deleted")

    val kept = scholarchain.hadoop.testsupport.Fixtures.tempDir("scratch-keep-keep")
    Files.write(kept.resolve("f"), Array[Byte](1))
    try
      assertEquals(AdversarialSuite.finishScratch(kept, anyFailed = true), Some(kept))
      assert(Files.exists(kept.resolve("f")), s"$kept should be kept with its files")
    finally LocalHadoop.deleteTree(kept)
  }

  test("a failing test keeps the suite's scratch and its files, and the outcome stays a failure") {
    val p = new Probe
    val dir = p.populate()
    try
      val r = p.runOne(boom)
      assert(r.isFailure, s"the failure must still be reported: $r")
      assert(p.anyTestFailed)
      p.afterAll()
      assert(Files.exists(dir.resolve("001-job").resolve("trace.txt")), s"$dir should be kept")
    finally LocalHadoop.deleteTree(dir)
  }

  test("an all-passing suite deletes its scratch as before") {
    val p = new Probe
    val dir = p.populate()
    try
      assert(p.runOne(ok).isSuccess)
      assert(p.runOne(ok).isSuccess)
      assert(!p.anyTestFailed)
      p.afterAll()
      assert(!Files.exists(dir), s"$dir should be deleted")
    finally LocalHadoop.deleteTree(dir)
  }

  test("an expected failure (.fail) that fails as expected counts as a pass") {
    val p = new Probe
    val dir = p.populate()
    try
      assert(p.runOne(boom, Set(munit.Fail)).isSuccess)
      assert(!p.anyTestFailed)
      p.afterAll()
      assert(!Files.exists(dir), s"$dir should be deleted")
    finally LocalHadoop.deleteTree(dir)
  }

  test("a beforeEach failure keeps the scratch, and the failure is rethrown") {
    val p = new Probe:
      override protected def beforeEachTest(context: BeforeEach): Unit =
        throw AssertionError("deliberate setup")
    val dir = p.populate()
    try
      val r = Try(p.beforeEach(new BeforeEach(probeTest)))
      assert(r.isFailure, s"the setup failure must still be raised: $r")
      assert(p.anyTestFailed)
      p.afterAll()
      assert(Files.exists(dir.resolve("001-job").resolve("trace.txt")), s"$dir should be kept")
    finally LocalHadoop.deleteTree(dir)
  }

  test("an afterEach failure after a passing body keeps the scratch") {
    val p = new Probe:
      override protected def afterEachTest(context: AfterEach): Unit =
        throw AssertionError("deliberate teardown")
    val dir = p.populate()
    try
      assert(p.runOne(ok).isSuccess)
      assert(!p.anyTestFailed)
      val r = Try(p.afterEach(new AfterEach(probeTest)))
      assert(r.isFailure, s"the teardown failure must still be raised: $r")
      assert(p.anyTestFailed)
      p.afterAll()
      assert(Files.exists(dir.resolve("001-job").resolve("trace.txt")), s"$dir should be kept")
    finally LocalHadoop.deleteTree(dir)
  }

  test("a suite fixture failing in beforeEach, thrown or as a failed Future, keeps the scratch") {
    val thrown = new Fixture[Unit]("thrown"):
      def apply(): Unit = ()
      override def beforeEach(context: BeforeEach): Unit = throw AssertionError("deliberate")
    val failedFuture = new AnyFixture[Unit]("future"):
      def apply(): Unit = ()
      override def beforeEach(context: BeforeEach): Any =
        Future.failed(AssertionError("deliberate async"))
    Seq[AnyFixture[Unit]](thrown, failedFuture).foreach { fixture =>
      val p = new Probe:
        override protected def suiteFixtures: Seq[AnyFixture[?]] = Seq(fixture)
      val dir = p.populate()
      try
        val ctx = new BeforeEach(probeTest)
        val r = Try(p.munitFixtures.foreach { f =>
          f.beforeEach(ctx) match
            case fut: Future[?] => Await.result(fut, 30.seconds)
            case _ => ()
        })
        assert(r.isFailure, s"${fixture.fixtureName}: the failure must still be raised: $r")
        assert(p.anyTestFailed, fixture.fixtureName)
        p.afterAll()
        assert(Files.exists(dir.resolve("001-job").resolve("trace.txt")), s"$dir should be kept")
      finally LocalHadoop.deleteTree(dir)
    }
  }

  test("a registered test that passes munitTimeout fails through the body and keeps the scratch") {
    val p = new TimeoutProbe
    val dir = p.populate()
    try
      val hangs = p.munitTests().find(_.name == "hangs").get
      val r = Try(Await.result(hangs.body(), 30.seconds))
      assert(
        r.failed.toOption.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]),
        s"munit's own timeout must fail the body: $r"
      )
      assert(p.anyTestFailed)
      p.afterAll()
      assert(Files.exists(dir.resolve("001-job").resolve("trace.txt")), s"$dir should be kept")
    finally LocalHadoop.deleteTree(dir)
  }

  test("a green run with passing hooks and fixtures still deletes the scratch") {
    val fixture = new Fixture[Unit]("passes"):
      def apply(): Unit = ()
    val p = new Probe:
      override protected def suiteFixtures: Seq[AnyFixture[?]] = Seq(fixture)
    val dir = p.populate()
    try
      p.beforeEach(new BeforeEach(probeTest))
      p.munitFixtures.foreach(_.beforeEach(new BeforeEach(probeTest)))
      assert(p.runOne(ok).isSuccess)
      p.munitFixtures.foreach(_.afterEach(new AfterEach(probeTest)))
      p.afterEach(new AfterEach(probeTest))
      assert(!p.anyTestFailed)
      p.afterAll()
      assert(!Files.exists(dir), s"$dir should be deleted")
    finally LocalHadoop.deleteTree(dir)
  }
