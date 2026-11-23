package scholarchain.tests.aws

import munit.FunSuite

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters.*

/** LOCAL tests of the shared AWS gate ([[AwsGuardedSuite]]): the gate decision, that a closed
  * gate skips a test before its body runs, and that every It suite in `tests/` uses the guard.
  */
class AwsGateSuite extends FunSuite:

  /** A guarded suite with an injected environment and a body that counts its runs. */
  final class Probe(env: Map[String, String]) extends AwsGuardedSuite:
    val ran: AtomicInteger = AtomicInteger(0)
    override protected def awsGateEnv: collection.Map[String, String] = env
    test("probe") { ran.incrementAndGet(); () }

  private def runProbe(env: Map[String, String]): (Probe, Either[Throwable, Any]) =
    val p = Probe(env)
    val tests = p.munitTests()
    assertEquals(tests.size, 1, "the probe registers exactly one test")
    val r =
      try Right(Await.result(tests.head.body(), Duration(10, "s")))
      catch case e: Throwable => Left(e)
    (p, r)

  test("gate: only the exact value 1 opens it") {
    assert(AwsGate.enabled(Map(AwsGate.EnvVar -> "1")))
    Seq("", "0", "true", "yes", " 1", "1 ", "01", "１").foreach(v =>
      assert(!AwsGate.enabled(Map(AwsGate.EnvVar -> v)), s"value '$v' opened the gate")
    )
    assert(!AwsGate.enabled(Map.empty), "an unset variable opened the gate")
    assert(!AwsGate.enabled(Map("SCHOLARCHAIN_STORAGE_IT" -> "1")), "the storage gate opened it")
  }

  test("gate closed: the test is skipped (assumption) and its body never runs") {
    Seq(Map.empty[String, String], Map(AwsGate.EnvVar -> "0")).foreach { env =>
      val (p, r) = runProbe(env)
      assertEquals(p.ran.get, 0, s"the body ran with env $env")
      assert(
        r.left.exists(_.isInstanceOf[org.junit.AssumptionViolatedException]),
        s"expected a skip (AssumptionViolatedException), got $r"
      )
      assert(r.left.exists(_.getMessage.contains(AwsGate.EnvVar)), s"skip message: $r")
    }
  }

  test("gate open: the test body runs once") {
    val (p, r) = runProbe(Map(AwsGate.EnvVar -> "1"))
    assert(r.isRight, s"the open gate failed the test: $r")
    assertEquals(p.ran.get, 1)
  }

  /** `tests/src/it/scala`, whether the JVM runs from the repository root or from `tests/`. */
  private def itRoot: Path =
    Seq(Paths.get("tests/src/it/scala"), Paths.get("src/it/scala"))
      .find(p => Files.isDirectory(p.resolve("scholarchain/tests")))
      .getOrElse(fail(s"tests/src/it/scala not found from ${Paths.get("").toAbsolutePath}"))

  test("every suite under tests/src/it/scala extends AwsGuardedSuite") {
    val files = Files
      .walk(itRoot)
      .iterator()
      .asScala
      .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".scala"))
      .toList
    assert(files.nonEmpty, s"no It sources under $itRoot, so the check would be vacuous")
    val suiteDecl = raw"""(?s)\bclass\s+(\w+)[^{:]*?\bextends\s+([\w.]+)""".r
    val suites = files.flatMap(f =>
      suiteDecl.findAllMatchIn(Files.readString(f, UTF_8)).map(m => (f, m.group(1), m.group(2)))
    )
    assert(suites.nonEmpty, "no suite class found in the It sources")
    suites.foreach { (f, name, parent) =>
      assert(
        parent == "AwsGuardedSuite" || parent.endsWith(".AwsGuardedSuite"),
        s"$f: $name extends $parent, not AwsGuardedSuite (the shared AWS gate)"
      )
    }
  }
