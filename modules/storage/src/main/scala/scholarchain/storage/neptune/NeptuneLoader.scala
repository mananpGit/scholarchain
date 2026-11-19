package scholarchain.storage.neptune

import scholarchain.core.config.NeptuneBulkLoadConfig
import scholarchain.core.validation.AwsNames
import scholarchain.storage.StorageError
import scholarchain.storage.aws.DocumentJson
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.neptunedata.model.GetLoaderJobStatusRequest

import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration

/** Loader mode (https://docs.aws.amazon.com/neptune/latest/userguide/load-api-reference-load.html). */
enum LoaderMode:
  case Auto, New, Resume

enum LoaderParallelism:
  case Low, Medium, High, Oversubscribe

/** A Neptune bulk-loader request for the openCypher CSV files of one preparation run.
  *
  * Built here; submitted by a human (`aws neptunedata start-loader-job ...`, see [[cliArgs]]) from
  * the bastion. No code path in this repository starts a load job.
  *
  * Idempotent re-run: node and relationship IDs are the core stable IDs and every edge carries a
  * user-provided `:ID`, so reloading the same files cannot create duplicates.
  *   - Same source, after a partial failure: `mode = AUTO` (default) resumes and skips files
  *     already loaded.
  *   - Same IDs, new values (a later data version under a new run prefix): `mode = NEW` with
  *     `updateSingleCardinalityProperties = TRUE` replaces the stored property values.
  *   - The loader never deletes. A property dropped from the new files keeps its old value; removing
  *     data is a human-run destructive operation (STORAGE-DESIGN.md, "Cleanup").
  */
final case class NeptuneLoaderRequest(
    source: String,
    iamRoleArn: String,
    region: String,
    mode: LoaderMode = LoaderMode.Auto,
    failOnError: Boolean = true,
    parallelism: LoaderParallelism = LoaderParallelism.Medium,
    updateSingleCardinalityProperties: Boolean = true,
    queueRequest: Boolean = true,
    userProvidedEdgeIds: Boolean = true
):
  val format: String = "opencypher"

  private def flag(b: Boolean) = if b then "TRUE" else "FALSE"

  /** The HTTP body of `POST https://<endpoint>:8182/loader`. */
  def toJson: ujson.Obj = ujson.Obj(
    "source" -> source,
    "format" -> format,
    "iamRoleArn" -> iamRoleArn,
    "region" -> region,
    "mode" -> mode.toString.toUpperCase,
    "failOnError" -> flag(failOnError),
    "parallelism" -> parallelism.toString.toUpperCase,
    "updateSingleCardinalityProperties" -> flag(updateSingleCardinalityProperties),
    "queueRequest" -> flag(queueRequest),
    "userProvidedEdgeIds" -> flag(userProvidedEdgeIds)
  )

  /** Arguments of `aws neptunedata start-loader-job --endpoint-url https://<endpoint>:<port>`. */
  def cliArgs: Seq[String] =
    Seq(
      "--source",
      source,
      "--format",
      format,
      "--iam-role-arn",
      iamRoleArn,
      "--s3-bucket-region",
      region,
      "--mode",
      mode.toString.toUpperCase,
      "--parallelism",
      parallelism.toString.toUpperCase
    ) ++
      Seq(
        if failOnError then "--fail-on-error" else "--no-fail-on-error",
        if updateSingleCardinalityProperties then "--update-single-cardinality-properties"
        else "--no-update-single-cardinality-properties",
        if queueRequest then "--queue-request" else "--no-queue-request",
        if userProvidedEdgeIds then "--user-provided-edge-ids" else "--no-user-provided-edge-ids"
      )

object NeptuneLoaderRequest:
  /** The request for files uploaded under `sourcePrefix` (an `s3://` prefix in the same region as
    * the cluster), with the bulk-load role from configuration.
    */
  def build(
      sourcePrefix: String,
      bulkLoad: NeptuneBulkLoadConfig,
      region: String
  ): Either[StorageError, NeptuneLoaderRequest] =
    if !AwsNames.isS3Uri(sourcePrefix) then
      Left(
        StorageError.InvalidRecord(
          "NeptuneLoaderRequest",
          List(s"source must be s3://<bucket>/<prefix>: $sourcePrefix")
        )
      )
    else if !AwsNames.isIamRoleArn(bulkLoad.roleArn) then
      Left(
        StorageError
          .InvalidRecord("NeptuneLoaderRequest", List("iamRoleArn is not an IAM role ARN"))
      )
    else if !sourcePrefix.startsWith(bulkLoad.loadSourceUri.stripSuffix("/") + "/") then
      Left(
        StorageError.InvalidRecord(
          "NeptuneLoaderRequest",
          List(s"source must be under storage.neptune.load-source-uri ${bulkLoad.loadSourceUri}")
        )
      )
    else Right(NeptuneLoaderRequest(sourcePrefix, bulkLoad.roleArn, region))

/** Status of a load job (`GET /loader/<loadId>`). */
final case class LoaderStatus(
    loadId: String,
    status: String,
    totalRecords: Long,
    totalTimeSpent: Long,
    insertErrors: Long,
    parsingErrors: Long,
    datatypeMismatchErrors: Long
):
  def terminal: Boolean = !LoaderStatus.Running(status)
  def succeeded: Boolean = status == "LOAD_COMPLETED"

object LoaderStatus:
  /** Non-terminal statuses; every other status (LOAD_COMPLETED, LOAD_FAILED, ...) is terminal. */
  val Running: Set[String] = Set("LOAD_NOT_STARTED", "LOAD_IN_PROGRESS", "LOAD_IN_QUEUE")

  def parse(loadId: String, payload: ujson.Value): Either[StorageError, LoaderStatus] =
    try
      val overall = payload("overallStatus")
      def num(k: String) = overall.obj.get(k).map(_.num.toLong).getOrElse(0L)
      Right(
        LoaderStatus(
          loadId,
          overall("status").str,
          num("totalRecords"),
          num("totalTimeSpent"),
          num("insertErrors"),
          num("parsingErrors"),
          num("datatypeMismatchErrors")
        )
      )
    catch
      case scala.util.control.NonFatal(e) =>
        Left(
          StorageError.ServiceFailure(
            "neptune:GetLoaderJobStatus",
            s"unexpected payload: ${e.getMessage}"
          )
        )

/** Port: reads the status of a bulk-load job (read-only; `neptune-db:GetLoaderJobStatus`). */
trait LoaderStatusPoller:
  def status(loadId: String): Either[StorageError, LoaderStatus]

  /** Polls until a terminal status, at most `maxPolls` times, waiting `interval` between polls. */
  def awaitTerminal(loadId: String, maxPolls: Int, interval: FiniteDuration)(using
      sleeper: Sleeper
  ): Either[StorageError, LoaderStatus] =
    @tailrec
    def loop(n: Int): Either[StorageError, LoaderStatus] =
      status(loadId) match
        case Left(e) => Left(e)
        case Right(s) if s.terminal => Right(s)
        case Right(s) if n >= maxPolls =>
          Left(StorageError.RetriesExhausted(s"neptune:await $loadId", n, s"still ${s.status}"))
        case Right(_) =>
          sleeper.sleep(interval)
          loop(n + 1)
    loop(1)

final class NeptuneLoaderStatusPoller(client: NeptunedataClient, retry: RetryPolicy)(using
    Sleeper,
    JitterSource
) extends LoaderStatusPoller:
  def status(loadId: String): Either[StorageError, LoaderStatus] =
    retry
      .run("neptune:GetLoaderJobStatus")(
        client.getLoaderJobStatus(GetLoaderJobStatusRequest.builder().loadId(loadId).build())
      )
      .flatMap(r => LoaderStatus.parse(loadId, DocumentJson.toJson(r.payload())))
