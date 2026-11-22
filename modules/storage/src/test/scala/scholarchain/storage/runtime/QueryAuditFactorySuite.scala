package scholarchain.storage.runtime

import scholarchain.core.config.AwsConfig
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.collab.CollabFixtures.auditItem
import scholarchain.storage.dynamodb.{KvQueryAuditStore, TableSchemas}
import scholarchain.storage.ports.WriteOutcome
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.RequestPathFixtures.*
import scholarchain.storage.testkit.{HangingDynamoDb, StubDynamoDb}
import scholarchain.storage.{StorageError, orThrow}
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.services.dynamodb.DynamoDbClient

/** Phase 10 fix round 2: `RequestPathReads.queryAudit`, the audit-only factory services uses for
  * `storage.dynamodb.tables.query-audit`. Stub and hanging clients only; no request leaves the
  * process.
  */
class QueryAuditFactorySuite extends munit.FunSuite:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  private val aws = AwsConfig("123456789012", "us-east-2")
  private val settings = AwsClients.Settings(
    "us-east-2",
    StaticCredentialsProvider.create(
      AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
    )
  )

  test("the factory's store is create-once on the configured table; close closes the client") {
    val stub = StubDynamoDb(Map("t-audit" -> TableSchemas.QueryAudit))
    val p = RequestPathReads.queryAuditFromClient(stub, "t-audit", RetryPolicy.requestPath(Custom))
    assert(p.port.isInstanceOf[KvQueryAuditStore])
    assertEquals(p.retry, RetryPolicy.requestPath(Custom))
    assertEquals(p.port.put(auditItem()), Right(WriteOutcome.Created))
    // An identical replay is idempotent; different content under the same requestId is refused.
    assertEquals(p.port.put(auditItem()), Right(WriteOutcome.Unchanged))
    p.port.put(auditItem(outcome = "abstained")) match
      case Left(StorageError.Conflict("QueryAudit", key, _)) => assert(key.contains("req-0001"))
      case other => fail(s"expected a QueryAudit Conflict, got $other")
    // The refused conditional create is not retried: one PutItem per put, all on "t-audit".
    assertEquals(stub.puts.map(_.tableName()), Vector("t-audit", "t-audit", "t-audit"))
    assertEquals(stub.puts.head.conditionExpression(), "attribute_not_exists(#pk) OR #h = :h")
    assert(!p.isClosed)
    p.close()
    p.close()
    assert(p.isClosed)
    assertEquals(stub.closed, 1)
  }

  test("an audit put is bounded by max-attempts and total-budget when every call times out") {
    for rp <- Seq(Default, Custom) do
      val hanging = HangingDynamoDb(rp.callTimeout)
      given Sleeper = d => hanging.advance(d)
      given JitterSource = JitterSource.fixed(0.999)
      val p = RequestPathReads.queryAuditFromClient(
        hanging,
        "t-audit",
        RetryPolicy.requestPath(rp).withClock(hanging.clock)
      )
      val r = p.port.put(auditItem())
      assert(r.left.exists(_.isInstanceOf[StorageError.RetriesExhausted]), r.toString)
      assert(hanging.calls <= rp.maxAttempts, s"${hanging.calls} calls")
      assert(hanging.elapsed <= rp.totalBudget, s"${hanging.elapsed}")
      p.close()
      assertEquals(hanging.closed, 1)
  }

  test("built with settings: request-path client timeouts and policy, released by close") {
    val p = RequestPathReads.queryAuditWithSettings(settings, "example-query-audit", Custom).orThrow
    val o = p.client.serviceClientConfiguration().overrideConfiguration()
    assertEquals((o.apiCallAttemptTimeout(), o.apiCallTimeout()), sdkTimeouts(Custom))
    assertEquals(p.retry, RetryPolicy.requestPath(Custom))
    p.close()
    assert(p.isClosed)
  }

  test("public factory: builds from configuration values without a network call") {
    val p: RequestPathPort[scholarchain.storage.ports.collab.QueryAuditStore] =
      RequestPathReads.queryAudit(aws, "example-query-audit", Custom, Map.empty).orThrow
    val o = p.client.asInstanceOf[DynamoDbClient].serviceClientConfiguration()
    assertEquals(o.region().id(), "us-east-2")
    assertEquals(
      (
        o.overrideConfiguration().apiCallAttemptTimeout(),
        o.overrideConfiguration().apiCallTimeout()
      ),
      sdkTimeouts(Custom)
    )
    p.close()
    assert(p.isClosed)
  }

  test("public factory: an invalid table name is a typed error that does not echo the value") {
    for bad <- Seq("x y", "zq", "", null, "a" * 256, "table/with/slash") do
      RequestPathReads.queryAudit(aws, bad, Custom, Map.empty) match
        case Left(StorageError.InvalidRecord("QueryAudit table", reasons)) =>
          assert(bad == null || bad.isEmpty || reasons.forall(!_.contains(bad)), reasons.toString)
        case other => fail(s"$bad -> $other")
    val viaSettings = RequestPathReads.queryAuditWithSettings(settings, "x y", Custom)
    assert(
      viaSettings.left.exists(_.isInstanceOf[StorageError.InvalidRecord]),
      viaSettings.toString
    )
  }

  test("public factory: an invalid AWS region is a typed error, before any client is built") {
    for region <- Seq("", "not a region", "US-EAST-2", "us-east", null) do
      val r = RequestPathReads.queryAudit(
        AwsConfig("123456789012", region),
        "example-query-audit",
        Custom,
        Map.empty
      )
      assert(
        r.left.exists {
          case StorageError.InvalidRecord("AwsConfig", _) => true
          case _ => false
        },
        s"$region -> $r"
      )
    val nullAws = RequestPathReads.queryAudit(null, "example-query-audit", Custom, Map.empty)
    assert(nullAws.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), nullAws.toString)
  }
