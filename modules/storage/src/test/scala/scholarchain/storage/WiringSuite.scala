package scholarchain.storage

import scholarchain.core.config.{NeptuneConfig, OpenSearchConfig}
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.opensearch.OpenSearchWiring
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/** Client construction (no network), the OpenSearch switch, and the DuckDB isolation rule. */
class WiringSuite extends munit.FunSuite:
  private val fake = StaticCredentialsProvider.create(
    AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
  )
  private val settings = AwsClients.Settings("us-east-2", fake)

  test(
    "every SDK client builds with the URL-connection HTTP client and static fake credentials, without a call"
  ) {
    assert(AwsClients.httpClient(settings).isInstanceOf[UrlConnectionHttpClient])
    val clients = Seq(
      AwsClients.s3(settings),
      AwsClients.dynamoDb(settings),
      AwsClients.s3Vectors(settings),
      AwsClients.neptuneData(
        settings,
        NeptuneConfig("db.example.us-east-2.neptune.amazonaws.com", 8182, true, true, None)
      )
    )
    assertEquals(clients.map(_.serviceName()), Seq("s3", "dynamodb", "s3vectors", "neptune-db"))
    clients.foreach(_.close())
  }

  test("OpenSearch disabled: no adapter is wired; enabled: refused") {
    assertEquals(OpenSearchWiring.adapter(OpenSearchConfig(false, None)), Right(None))
    assert(
      OpenSearchWiring
        .adapter(OpenSearchConfig(true, Some("search.example")))
        .left
        .exists(_.isInstanceOf[StorageError.Unsupported])
    )
  }

  test("DuckDB stays in the loader-only package: no other main source references it") {
    val root = Paths.get("modules/storage/src/main/scala/scholarchain/storage")
    val base =
      if Files.isDirectory(root) then root else Paths.get("src/main/scala/scholarchain/storage")
    assert(
      Files.isDirectory(base),
      s"cannot find main sources from ${Paths.get("").toAbsolutePath}"
    )
    val offenders = Files
      .walk(base)
      .iterator
      .asScala
      .filter(p => p.toString.endsWith(".scala") && !base.relativize(p).startsWith("loader"))
      .filter { p =>
        val t = Files.readString(p)
        t.contains("org.duckdb") || t.contains("storage.loader") || t.contains(
          "import scholarchain.storage.loader"
        )
      }
      .map(base.relativize(_).toString)
      .toList
    assertEquals(offenders, Nil)
  }

  private def sources(rel: String): Seq[Path] =
    val p = Seq(Paths.get(s"modules/storage/$rel"), Paths.get(rel)).find(Files.isDirectory(_)).get
    Files.walk(p).iterator.asScala.filter(_.toString.endsWith(".scala")).toSeq

  test("no storage code deletes S3 objects (the integration role has no s3:DeleteObject)") {
    val offenders = (sources("src/main/scala") ++ sources("src/it/scala")).filter { p =>
      val t = Files.readString(p)
      t.contains("deleteObject") || t.contains("DeleteObjectRequest") || t.contains("deleteObjects")
    }
    assertEquals(offenders.map(_.getFileName.toString), Nil)
  }

  test("no main code writes durable records under the logs/ prefix (it expires after 90 days)") {
    val offenders = sources("src/main/scala").filter { p =>
      p.getFileName.toString != "S3Layout.scala" && Files.readString(p).contains("S3Area.Logs")
    }
    assertEquals(offenders.map(_.getFileName.toString), Nil)
  }
