package scholarchain.storage.runtime

import com.typesafe.config.{Config, ConfigFactory}
import scholarchain.core.config.*
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.ports.VectorRecord
import scholarchain.storage.testkit.{CannedS3VectorsHttp, FixtureIds, Records}
import scholarchain.storage.{StorageError, orThrow}
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}

import java.net.URI
import java.time.Instant
import java.nio.file.{Files, Paths}

/** The runtime port factory: construction from configuration with no network call, refusal of an
  * incomplete configuration, idempotent close, the bounded vector count through the real SDK
  * client (canned HTTP), and isolation from the loader package.
  */
class StoragePortsSuite extends munit.FunSuite:
  private val Complete: Config = ConfigFactory
    .parseString(
      """scholarchain {
        |  aws { account-id = "123456789012", region = "us-east-2" }
        |  storage {
        |    s3.bucket = "example-runtime-bucket"
        |    dynamodb.tables {
        |      run-ledger = "example-run-ledger"
        |      entity-link-cache = "example-entity-link-cache"
        |      query-session = "example-query-session"
        |      evidence-bundle = "example-evidence-bundle"
        |      artifact-registry = "example-artifact-registry"
        |      researcher-metric-cache = "example-researcher-metric-cache"
        |    }
        |    s3-vectors.bucket = "example-vectors"
        |  }
        |}""".stripMargin
    )
    .withFallback(ConfigLoader.referenceConfig())
    .resolve()

  private val now = () => Instant.parse("2026-11-19T10:00:00Z")

  test("fromConfig builds every port from configuration, without a network call") {
    val p = StoragePorts.fromConfig(Complete, env = Map.empty, now = now).orThrow
    try
      assertEquals(p.objects.bucket, "example-runtime-bucket")
      assertEquals(p.vectorsConfig.bucket, "example-vectors")
      assertEquals(
        p.vectorsConfig.indexFor(scholarchain.core.model.VectorDocumentType.PaperAbstract),
        "paper-abstract-v1"
      )
      assertEquals(
        p.layout.prefix(scholarchain.storage.s3.S3Area.SemanticContext),
        "semantic-context"
      )
      assert(!p.isClosed)
    finally p.close()
    assert(p.isClosed)
    p.close() // a second close does nothing
    assert(
      p.countVectors("paper-abstract-v1").left.exists(_.isInstanceOf[StorageError.Unsupported])
    )
  }

  test("an incomplete configuration is refused with every unresolved key, before any client") {
    val r = StoragePorts.fromConfig(ConfigLoader.referenceConfig().resolve(), env = Map.empty)
    val reasons =
      r.left.toOption.collect { case StorageError.InvalidRecord(_, rs) => rs }.getOrElse(Nil)
    assert(r.isLeft)
    Seq(
      "scholarchain.aws.region",
      "scholarchain.storage.s3.bucket",
      "scholarchain.storage.s3-vectors.bucket",
      "scholarchain.storage.dynamodb.tables.run-ledger"
    )
      .foreach(k => assert(reasons.exists(_.contains(k)), s"$k not in $reasons"))
    val badBucket = ConfigFactory
      .parseString("""scholarchain.storage.s3-vectors.bucket = "Not_A_Bucket"""")
      .withFallback(Complete)
      .resolve()
    assert(StoragePorts.fromConfig(badBucket, env = Map.empty).isLeft)
  }

  test("fromScholarChain uses only the storage and AWS sections of a validated configuration") {
    val aws = AwsConfig.from(Complete).toOption.get
    val s3 = S3Config.from(Complete).toOption.get
    val t = DynamoDbTables.from(Complete).toOption.get
    val v = S3VectorsConfig.from(Complete).toOption.get
    val p = StoragePorts.fromParts(aws, s3, t, v, env = Map.empty, now = now).orThrow
    p.close()
    assert(p.isClosed)
  }

  test("close attempts every client and rethrows the first failure") {
    val closed = scala.collection.mutable.ArrayBuffer.empty[String]
    def c(name: String, fail: Boolean): AutoCloseable = () =>
      closed += name
      if fail then throw IllegalStateException(name)
    val env = scholarchain.storage.testkit.IngestEnv()
    val p = StoragePorts(
      env.objects,
      env.vectors,
      env.stores,
      env.recorder,
      env.layout,
      env.vectorsConfig,
      None,
      Seq(c("a", true), c("b", false), c("c", true))
    )
    val e = intercept[IllegalStateException](p.close())
    assertEquals(e.getMessage, "a")
    assertEquals(e.getSuppressed.map(_.getMessage).toSeq, Seq("c"))
    assertEquals(closed.toSeq, Seq("a", "b", "c"))
    p.close()
    assertEquals(closed.size, 3)
  }

  test(
    "ports over the real SDK clients: vectors written, then counted by bounded ListVectors pages"
  ) {
    val http = CannedS3VectorsHttp()
    http.listPageCap = 2
    val settings = AwsClients.Settings(
      "us-east-2",
      StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
      ),
      endpointOverride = Some(URI.create("https://storage.test.invalid"))
    )
    val s3 = S3Config.from(Complete).toOption.get
    val t = DynamoDbTables.from(Complete).toOption.get
    val v = S3VectorsConfig.from(Complete).toOption.get
    val p = StoragePorts.fromClients(
      AwsClients.s3(settings),
      AwsClients.dynamoDb(settings),
      http.client(),
      s3,
      t,
      v,
      now
    )
    try
      val recs = (1 to 5).map { i =>
        val r = FixtureIds.res(s"count$i")
        val m = Records.vectorMetadata(
          r,
          "sha256:" + "a" * 64,
          "s3://example-runtime-bucket/semantic-context/x.txt"
        )
        VectorRecord(m.vectorKey("researcher-profile-v1").toOption.get, Records.fakeVector(i), m)
      }
      p.vectors.put("researcher-profile-v1", recs).orThrow
      val all = p.countVectors("researcher-profile-v1").orThrow
      assertEquals((all.counted, all.pages, all.complete), (5L, 3, true))
      val bounded = p.countVectors("researcher-profile-v1", maxPages = 2).orThrow
      assertEquals((bounded.counted, bounded.pages, bounded.complete), (4L, 2, false))
      val lists = http.calls.filter(_._1 == "/ListVectors").map(_._2)
      assert(
        lists.forall(b =>
          !b.obj.get("returnData").exists(_.bool) && !b.obj.get("returnMetadata").exists(_.bool)
        )
      )
      assert(lists.forall(_("maxResults").num == 1000))
      assert(p.countVectors("not-configured-v1").isLeft)
      assert(p.countVectors("researcher-profile-v1", maxPages = 0).isLeft)
    finally p.close()
  }

  test("the runtime package references no loader class and no DuckDB") {
    val base = Seq(
      Paths.get("modules/storage/src/main/scala/scholarchain/storage/runtime"),
      Paths.get("src/main/scala/scholarchain/storage/runtime")
    ).find(Files.isDirectory(_)).get
    val text = Files.list(base).iterator.asScalaSeq.map(Files.readString).mkString
    assert(!text.contains("storage.loader") && !text.contains("org.duckdb"))
  }

  extension [A](it: java.util.Iterator[A])
    private def asScalaSeq: Seq[A] =
      import scala.jdk.CollectionConverters.*
      it.asScala.toSeq
