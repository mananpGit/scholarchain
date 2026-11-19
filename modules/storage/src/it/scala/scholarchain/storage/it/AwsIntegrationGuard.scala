package scholarchain.storage.it

import com.typesafe.config.Config
import scholarchain.core.config.{AwsConfig, ConfigLoader}
import scholarchain.storage.aws.CredentialModules

import java.nio.file.{Files, Paths}
import scala.util.Try

/** The gate of every bounded AWS integration suite. The build passes
  * `-Dscholarchain.storage.it.enabled=true` only when `SCHOLARCHAIN_STORAGE_IT=1`; a suite started
  * any other way (an IDE, a plain `sbt test`) skips before it builds a client.
  *
  * Bounds (STORAGE-DESIGN.md, "Bounded AWS integration suite"): at most 10 items per store, every
  * key under a unique per-run tag, no table, index or bucket created or deleted, and only the exact
  * items created by the run deleted in `afterAll`.
  */
trait AwsIntegrationGuard:
  self: munit.FunSuite =>

  val ItProperty = "scholarchain.storage.it.enabled"
  val MaxItemsPerStore = 10

  /** Unique per run: every S3 key, DynamoDB key and vector entity of this run carries it. */
  lazy val runTag: String = "it-" + java.util.UUID.randomUUID().toString.take(8)

  /** Skips unless enabled; then fails at once, before any client is built, if the credential
    * chain may assume a role (AWS_PROFILE or web identity set) and the SDK `sts` module is missing
    * (see [[scholarchain.storage.aws.CredentialModules]]). Failing, not skipping: an enabled run
    * that cannot authenticate is a broken run, not an opted-out one.
    */
  def assumeEnabled(): Unit =
    assume(
      sys.props.get(ItProperty).contains("true"),
      s"$ItProperty is not true; set SCHOLARCHAIN_STORAGE_IT=1 to run"
    )
    CredentialModules
      .checkSts(sys.env, CredentialModules.classPresent)
      .fold(m => fail(s"storage integration suite: $m"), identity)

  /** The merged ScholarChain configuration (environment variables and the external config file). */
  lazy val config: Config =
    ConfigLoader
      .load(sys.env, p => Try(Files.readString(Paths.get(p))).toEither.left.map(_.getMessage))
      .fold(e => throw IllegalStateException(s"configuration: $e"), identity)

  lazy val aws: AwsConfig =
    AwsConfig.from(config).fold(e => throw IllegalStateException(e.toString), identity)
