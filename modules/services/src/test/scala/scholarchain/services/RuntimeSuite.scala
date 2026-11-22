package scholarchain.services

import munit.FunSuite
import scholarchain.core.config.{ConfigLoader, RequestPathConfig, ServicesConfig}
import scholarchain.core.model.TimeWindow
import scholarchain.rag.workflow.WorkflowSettings
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.runtime.*
import scholarchain.storage.Sha256
import scholarchain.storage.snapshot.*

import java.nio.file.{Files, Path}
import scala.concurrent.duration.DurationInt

/** Runtime composition rules that need no AWS: the timeout contract, configuration loading,
  * the unconfigured audit store, and the local snapshot loader (LOCAL/FIXTURE).
  */
class RuntimeSuite extends FunSuite:
  test("the request timeout must exceed the worst case of the workflow settings actually built") {
    val settings = WorkflowSettings.forRequestPath(RequestPathConfig.Default)
    assertEquals(settings.worstCaseMillis, 65000L)
    assert(TimeoutPolicy.mirrorAgrees(RequestPathConfig.Default, settings))
    val cfg = config()
    assertEquals(cfg.requestTimeout, 75.seconds)
    assertEquals(TimeoutPolicy.check(cfg, settings), Right(()))
    val at = TimeoutPolicy.check(cfg.copy(requestTimeout = 65.seconds), settings)
    assert(at.isLeft, "equal to the worst case is refused")
    assert(at.left.toOption.get.head.contains("65000 ms"))
    // A larger request-path budget raises the built worst case (4 x 20 s = 80 s) above 75 s.
    val wider =
      WorkflowSettings.forRequestPath(RequestPathConfig.Default.copy(totalBudget = 20.seconds))
    assertEquals(wider.worstCaseMillis, 80000L)
    assert(TimeoutPolicy.check(cfg, wider).isLeft)
    assert(TimeoutPolicy.check(cfg.copy(syncWindow = 80.seconds), settings).isLeft)
  }

  test("core refuses a request timeout at or below the workflow worst case at load time") {
    val refused = ServicesConfig.from(
      ok(
        ConfigLoader.load(
          Map(
            "SCHOLARCHAIN_SERVICES_API_KEY_SECRET_ID" -> "scholarchain/test-placeholder-api-key",
            "SCHOLARCHAIN_SERVICES_SNAPSHOT_MANIFEST_URI" -> "/fixture/snapshot-manifest.json",
            "SCHOLARCHAIN_SERVICES_QUERY_REQUEST_TIMEOUT" -> "60s"
          ),
          _ => Left("no file")
        )
      )
    )
    assert(refused.isLeft)
  }

  test("runtime configuration errors name keys, never values") {
    val pasted = "sk-test-PASTEDKEYVALUE-0123456789abcdefABCDEF"
    val c = ok(
      ConfigLoader.load(
        Map(
          "SCHOLARCHAIN_SERVICES_API_KEY_SECRET_ID" -> pasted,
          "SCHOLARCHAIN_SERVICES_SNAPSHOT_MANIFEST_URI" -> "relative/path.json"
        ),
        _ => Left("no file")
      )
    )
    val errors = RuntimeConfig.from(c).left.toOption.get
    assert(errors.nonEmpty)
    val text = errors.mkString("\n")
    assert(!text.contains(pasted), "a pasted key is never echoed")
    assert(!text.contains("relative/path.json"))
    assert(text.contains("services.api-key-secret-id"), text)
    assert(text.contains("aws.region"), text)
  }

  test("without a QueryAudit table every query is 503 AUDIT_UNAVAILABLE and readiness says so") {
    // The runtime's composition for an unset table: NotConfigured, and the unwired store.
    val (wiring, store) =
      scholarchain.services.app.AuditWiring.resolve(None, _ => sys.error("never built"))
    val runner = TestRunner(
      workflow(world(audit = Some(store.getOrElse(UnconfiguredQueryAudit))))
    )
    val a = app(Some(runner), audit = wiring)
    val r = a.handle(post(query("How many publications does Ada Graphwell have?")))
    assertEquals(r.status, 503)
    assertEquals(code(r), "AUDIT_UNAVAILABLE")
    assertEquals(runner.calls.get, 0)
    // Review m-9: the readiness half of the test's name.
    val ready = a.handle(get("/readyz", headers = Nil))
    assertEquals(ready.status, 503)
    assertEquals(ready.obj("status").str, "not-ready")
    val audit = ready.obj("checks").arr.find(_("name").str == "query-audit").get
    assertEquals(audit("ok").bool, false)
    assert(audit("detail").str.contains("no QueryAudit table is configured"))
    // The unwired store itself still refuses every write (defence in depth).
    assert(UnconfiguredQueryAudit.put(scholarchain.storage.ports.Item.withHash(Map.empty)).isLeft)
    a.shutdown()
  }

  private def writeSnapshot(dir: Path, partKey: (String, String) => String): Path =
    val prefix = "semantic-context/collaboration-snapshot/run-0123456789abcdef0123456789abcdef/"
    def part(kind: SnapshotKind, lines: Seq[ujson.Obj]) =
      val bytes = CollaborationSnapshot.renderPart(lines)
      val key = partKey(prefix, kind.wire)
      val local = dir.resolve(key.stripPrefix(prefix)).normalize()
      Files.createDirectories(local.getParent)
      Files.write(local, bytes)
      SnapshotPart(kind, key, lines.size, bytes.length.toLong, Sha256.ofBytes(bytes))
    val entries = people.map(entry)
    val metrics = people.map(metric(_))
    val parts = Seq(
      part(SnapshotKind.Directory, entries.map(CollaborationSnapshot.directoryJson)),
      part(SnapshotKind.Community, Nil),
      part(SnapshotKind.Metric, metrics.map(CollaborationSnapshot.metricJson))
    )
    val m = SnapshotManifest(
      CollaborationSnapshot.SchemaVersion,
      "run:0123456789abcdef0123456789abcdef",
      "storage-collaboration-snapshot",
      "0123456789abcdef0123456789abcdef01234567",
      "dblp",
      "run:9ac1c8748a9a7f5b07947130ed10c699",
      "sha256:" + "0" * 64,
      Nil,
      SnapshotSlice("test", entries.size, "sha256:" + "1" * 64),
      Seq(TimeWindow(1000, 2027)),
      parts,
      Map(
        SnapshotKind.Directory.wire -> entries.size,
        SnapshotKind.Community.wire -> 0,
        SnapshotKind.Metric.wire -> metrics.size
      ),
      0,
      None
    )
    val file = dir.resolve(SnapshotManifest.FileName)
    Files.write(file, m.render)
    file

  test("a local snapshot run directory loads through storage's validating loader") {
    val dir = Files.createTempDirectory("services-snapshot")
    val file = writeSnapshot(dir, (p, k) => s"$p$k/part-00000.jsonl")
    val s = ok(SnapshotLoader.fromLocal(file.toString))
    assertEquals(s.directoryCount, people.size)
    assertEquals(s.metricCount, people.size)
    assertEquals(ok(s.exact("Ada Graphwell", 5)).map(_.researcherId), Seq(res("ada")))
    // A changed part fails the SHA-256 check: nothing partial is served.
    Files.write(dir.resolve(s"${SnapshotKind.Metric.wire}/part-00000.jsonl"), "{}\n".getBytes)
    assert(SnapshotLoader.fromLocal(file.toString).isLeft)
    assert(SnapshotLoader.fromLocal(dir.resolve("missing.json").toString).isLeft)
  }

  test("a local snapshot whose part keys escape the run directory is refused") {
    val dir = Files.createTempDirectory("services-snapshot-bad")
    val sub = Files.createDirectories(dir.resolve("run"))
    val escaping = SnapshotKind.Metric.wire
    val file = writeSnapshot(
      sub,
      (p, k) => if k == escaping then s"${p}x/../$k.jsonl" else s"$p$k.jsonl"
    )
    assert(SnapshotLoader.fromLocal(file.toString).isLeft)
    // The same files under plain keys load, so the refusal above is the escaping key's.
    val okDir = Files.createTempDirectory("services-snapshot-flat")
    assert(SnapshotLoader.fromLocal(writeSnapshot(okDir, (p, k) => s"$p$k.jsonl").toString).isRight)
  }

  test("commonDirectory is the longest common prefix ending in a slash") {
    assertEquals(SnapshotLoader.commonDirectory(Seq("a/b/c/x", "a/b/d/y")), "a/b/")
    assertEquals(SnapshotLoader.commonDirectory(Seq("a/b/c.json")), "a/b/")
    assertEquals(SnapshotLoader.commonDirectory(Nil), "")
  }
